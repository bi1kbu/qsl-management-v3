package com.bi1kbu.qsl.callsign;

import static run.halo.app.extension.index.query.Queries.contains;
import static run.halo.app.extension.index.query.Queries.equal;
import static run.halo.app.extension.index.query.Queries.in;

import com.bi1kbu.qsl.api.InputText;
import com.bi1kbu.qsl.api.RequestIdentity;
import com.bi1kbu.qsl.audit.AuditEvent;
import com.bi1kbu.qsl.audit.AuditWriter;
import com.bi1kbu.qsl.qso.AdifValues;
import com.bi1kbu.qsl.security.AccessControl.Actor;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;
import org.springframework.data.domain.Sort;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Mono;
import run.halo.app.extension.ListOptions;
import run.halo.app.extension.PageRequestImpl;
import run.halo.app.extension.ReactiveExtensionClient;
import tools.jackson.databind.json.JsonMapper;

@Component
public class ActivityService {
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private final ReactiveExtensionClient client;
    private final CallsignService callsigns;
    private final CallsignOperations operations;
    private final AuditWriter audit;

    public ActivityService(ReactiveExtensionClient client, CallsignService callsigns,
                           CallsignOperations operations, AuditWriter audit) {
        this.client = client;
        this.callsigns = callsigns;
        this.operations = operations;
        this.audit = audit;
    }

    public Mono<ActivityModels.Page> list(Actor actor, String callsignId, String query,
                                          boolean deleted, int page, int size) {
        return operations.run(() -> callsigns.requireAccessible(actor, callsignId).flatMap(instance -> {
            if (page < 1 || size < 1 || size > 100) {
                throw InputText.invalid("页码须大于0，每页条数须为1–100");
            }
            var options = ListOptions.builder().andQuery(equal("spec.callsignId", callsignId))
                .andQuery(equal("deleted", Boolean.toString(deleted)));
            String text = InputText.optional(query, "查询内容", 500);
            if (text != null) { options.andQuery(contains("search", text.toLowerCase(Locale.ROOT))); }
            return client.listBy(Activity.class, options.build(), PageRequestImpl.of(page, size,
                    Sort.by(Sort.Order.desc("metadata.creationTimestamp"), Sort.Order.asc("metadata.name"))))
                .map(result -> new ActivityModels.Page(result.getItems().stream()
                    .map(ActivityModels.View::from).toList(), page, size, result.getTotal()));
        }));
    }

    public Mono<ActivityModels.View> get(Actor actor, String callsignId, String id) {
        return operations.run(() -> callsigns.requireAccessible(actor, callsignId)
            .then(Mono.defer(() -> fetch(callsignId, id))).map(ActivityModels.View::from));
    }

    /** Reads tags for records already authorized in this callsign instance. Includes archived activities. */
    public Mono<Map<String, List<String>>> tagsForActivities(String callsignId, Set<String> ids) {
        if (ids.isEmpty()) { return Mono.just(Map.of()); }
        return readTags(ListOptions.builder().andQuery(equal("spec.callsignId", callsignId))
            .andQuery(in("metadata.name", ids)).build());
    }

    /** Includes archived activities whose labels still apply to historical logs in this instance. */
    public Mono<Map<String, List<String>>> tagsForInstance(String callsignId) {
        return readTags(ListOptions.builder().andQuery(equal("spec.callsignId", callsignId)).build());
    }

    private Mono<Map<String, List<String>>> readTags(ListOptions options) {
        return operations.run(() -> client.listAll(Activity.class, options, Sort.unsorted())
            .filter(value -> !value.tags().isEmpty())
            .collectMap(value -> value.getMetadata().getName(), Activity::tags));
    }

    public Mono<ActivityModels.View> create(Actor actor, String callsignId, ActivityModels.Input input) {
        return operations.run(() -> callsigns.requireOperation(actor, callsignId, PermissionNode.P02)
            .flatMap(instance -> {
                var data = data(input, null);
                String id = RequestIdentity.name("activity", callsignId + ":" + actor.username(), input.requestId());
                Mono<Void> access = data.mode() == Activity.Mode.CONTEST || data.regularPreset() != null
                    ? requirePresetManager(actor, callsignId) : Mono.empty();
                return access.then(Mono.defer(() -> client.fetch(Activity.class, id).flatMap(value -> {
                    if (!value.getSpec().callsignId().equals(callsignId)
                        || !value.getSpec().createdBy().equals(actor.username())
                        || !data.digest().equals(value.getCreationDigest())) {
                        return Mono.error(conflict("请求编号已用于其他活动内容，请重新发起"));
                    }
                    // An old create only resumes its own audit, never a later edit's pending work.
                    return value.getPendingAudit() != null && "CREATE".equals(value.getPendingAudit().action())
                        ? finishAudit(value) : Mono.just(value);
                }).switchIfEmpty(Mono.defer(() -> {
                    Instant now = Instant.now();
                    var value = new Activity();
                    value.setMetadata(RequestIdentity.metadata(id));
                    value.setSpec(new Activity.Spec(callsignId, data.name(), false,
                        actor.username(), now, actor.username(), now));
                    value.setDetails(data.details(false));
                    value.setCreationDigest(data.digest());
                    return save(value, null, actor, now, "CREATE", "create");
                })))).map(ActivityModels.View::from);
            }));
    }

    public Mono<ActivityModels.View> edit(Actor actor, String callsignId, String id, ActivityModels.Input input) {
        return operations.run(() -> callsigns.requireOperation(actor, callsignId, PermissionNode.P02)
            .then(Mono.defer(() -> fetch(callsignId, id))).flatMap(value -> {
                editable(value, input.version());
                if (value.details().deleted()) { throw conflict("活动已软删除，请先人工恢复后再编辑"); }
                var before = Data.from(value);
                var data = data(input, before);
                if (data.equals(before)) { return Mono.just(value); }
                Mono<Void> access = !Objects.equals(before.contestPreset(), data.contestPreset())
                    || !Objects.equals(before.regularPreset(), data.regularPreset())
                    ? requirePresetManager(actor, callsignId) : Mono.empty();
                return access.then(Mono.defer(() -> {
                    Instant now = Instant.now();
                    var s = value.getSpec();
                    value.setSpec(new Activity.Spec(s.callsignId(), data.name(), s.defaultActivity(),
                        s.createdBy(), s.createdAt(), actor.username(), now));
                    value.setDetails(data.details(false));
                    return save(value, before, actor, now, "MANUAL_UPDATE", "edit:" + UUID.randomUUID());
                }));
            }).map(ActivityModels.View::from));
    }

    public Mono<ActivityModels.View> state(Actor actor, String callsignId, String id, ActivityModels.State input) {
        return operations.run(() -> callsigns.requireManagement(actor, callsignId, PermissionNode.P02)
            .then(Mono.defer(() -> fetch(callsignId, id))).flatMap(value -> {
                editable(value, input.version());
                if (value.getSpec().defaultActivity() && input.deleted()) {
                    throw conflict("默认活动不能软删除");
                }
                if (value.details().deleted() == input.deleted()) { return Mono.just(value); }
                Instant now = Instant.now();
                var s = value.getSpec();
                value.setSpec(new Activity.Spec(s.callsignId(), s.name(), s.defaultActivity(),
                    s.createdBy(), s.createdAt(), actor.username(), now));
                var details = value.details();
                value.setDetails(new Activity.Details(details.description(), details.startsAt(), details.endsAt(),
                    details.callsignSuffix(), details.template(), input.deleted(),
                    value.getDetails() == null ? null : value.getDetails().candidates(), details.defaults(),
                    details.mode(), details.regularDefaults(), details.contestPreset(), details.regularPreset(),
                    details.tags()));
                value.setPendingAudit(event(value, actor, now, input.deleted() ? "SOFT_DELETE" : "RESTORE",
                    "state:" + UUID.randomUUID(), List.of(new AuditEvent.Change("deleted",
                        Boolean.toString(!input.deleted()), Boolean.toString(input.deleted())))));
                return operations.write(client.update(value)).flatMap(this::finishAudit);
            }).map(ActivityModels.View::from));
    }

    public Mono<ActivityModels.View> retryAudit(Actor actor, String callsignId, String id) {
        return operations.run(() -> callsigns.requireAuditRecovery(actor, callsignId, PermissionNode.P02)
            .then(Mono.defer(() -> fetch(callsignId, id))).flatMap(this::finishAudit).map(ActivityModels.View::from));
    }

    /** Holds the instance queue through QSO creation so deletion cannot race the selection check. */
    public <T> Mono<T> useForQso(Actor actor, String callsignId, String activityId,
                                Function<Activity, Mono<T>> create) {
        return operations.run(() -> callsigns.requireOperation(actor, callsignId, PermissionNode.P02)
            .flatMap(instance -> {
                String id = InputText.optional(activityId, "活动ID", 100);
                return fetch(callsignId, id == null ? instance.getSpec().defaultActivityId() : id)
                    .flatMap(value -> {
                        if (value.details().deleted()) { return Mono.error(conflict("所选活动已软删除，请重新选择")); }
                        if (value.getPendingAudit() != null) {
                            return Mono.error(conflict("所选活动尚有审计待补记，请先补记后再使用"));
                        }
                        return create.apply(value);
                    });
            }));
    }

    private Mono<Activity> fetch(String callsignId, String id) {
        return client.fetch(Activity.class, id).filter(value -> value.getSpec().callsignId().equals(callsignId))
            .switchIfEmpty(Mono.error(new ResponseStatusException(HttpStatus.NOT_FOUND, "本实例中不存在此活动")));
    }

    private Mono<Activity> save(Activity value, Data before, Actor actor, Instant now, String action, String command) {
        value.setPendingAudit(event(value, actor, now, action, command, changes(before, Data.from(value))));
        return operations.write(before == null ? client.create(value) : client.update(value)).flatMap(this::finishAudit);
    }

    private Mono<Activity> finishAudit(Activity value) {
        if (value.getPendingAudit() == null) { return Mono.just(value); }
        return audit.append(value.getPendingAudit()).then(Mono.defer(() -> {
            value.setPendingAudit(null);
            return operations.write(client.update(value));
        })).onErrorMap(error -> new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,
            "活动已保存，审计追加或确认失败；请查询当前活动并补记，勿重复新建", error));
    }

    private static AuditEvent event(Activity value, Actor actor, Instant now, String action,
                                    String command, List<AuditEvent.Change> changes) {
        String id = value.getMetadata().getName();
        return new AuditEvent(id + ":" + command, now, actor.username(), value.getSpec().callsignId(),
            "Activity", id, action, changes);
    }

    private static void editable(Activity value, Long version) {
        if (version == null || version < 0) { throw InputText.invalid("须提供当前活动版本"); }
        if (value.getPendingAudit() != null) { throw conflict("活动尚有审计待补记，请先补记"); }
        if (!version.equals(value.getMetadata().getVersion())) { throw conflict("活动已修改，请重新读取后操作"); }
    }

    public static String search(Activity value) {
        return (value.getSpec().name() + " " + Objects.requireNonNullElse(value.details().description(), ""))
            .toLowerCase(Locale.ROOT);
    }

    Mono<Void> requirePresetManager(Actor actor, String callsignId) {
        if (!actor.superuser() && !actor.callsignAdmin()) {
            return Mono.error(new ResponseStatusException(HttpStatus.FORBIDDEN,
                "只有呼号所有者或有权管理此实例的呼号管理员可配置活动字段预设"));
        }
        return callsigns.requireManagement(actor, callsignId, PermissionNode.P02).then();
    }

    private static Data data(ActivityModels.Input input, Data before) {
        String name = InputText.required(input.name(), "活动名称", 200);
        String description = InputText.optional(input.description(), "活动说明", 2000);
        if (input.startsAt() != null && input.endsAt() != null && input.endsAt().isBefore(input.startsAt())) {
            throw InputText.invalid("活动结束时间不能早于开始时间");
        }
        String suffix = InputText.optional(input.callsignSuffix(), "活动呼号后缀", 63);
        if (suffix != null) {
            if (!suffix.matches("/?[A-Za-z0-9]+(/[A-Za-z0-9]+)*")) {
                throw InputText.invalid("后缀须为ASCII字母、数字及分隔斜杠，不能含空段");
            }
            suffix = suffix.toUpperCase(Locale.ROOT);
            if (!suffix.startsWith("/")) { suffix = "/" + suffix; }
        }
        var legacy = input.template();
        var submittedCandidates = input.candidates();
        if (hasLegacyValues(legacy) && submittedCandidates != null) {
            throw InputText.invalid("template与candidates不能同时提交，请只使用一种活动候选格式");
        }
        var candidates = submittedCandidates != null
            ? validateCandidates(submittedCandidates)
            : validateLegacyTemplate(legacy);
        Activity.Mode mode = input.mode() != null ? input.mode() : before == null ? Activity.Mode.REGULAR : before.mode();
        if (before != null && mode != before.mode()) throw InputText.invalid("活动类型在创建后固定");
        var regular = input.regularDefaults() == null ? before == null ? null : before.regularDefaults()
            : validateRegularDefaults(input.regularDefaults());
        var contest = input.contestPreset() == null ? before == null ? null : before.contestPreset()
            : ContestPreset.validated(input.contestPreset());
        var regularPreset = input.regularPreset() == null ? before == null ? null : before.regularPreset()
            : ContestPreset.validatedRegularPreset(input.regularPreset());
        if (mode == Activity.Mode.CONTEST && (contest == null || regular != null || regularPreset != null)) {
            throw InputText.invalid("竞赛活动需要竞赛预设，常规默认值和字段预设仅供常规活动使用");
        }
        if (mode == Activity.Mode.REGULAR && contest != null) throw InputText.invalid("竞赛预设仅供竞赛活动使用");
        var tags = input.tags() == null && before != null ? before.tags()
            : candidateList(input.tags(), "自定义标签", 50, ActivityService::singleLineTag);
        return new Data(name, description, input.startsAt(), input.endsAt(), suffix, candidates,
            validateDefaults(input.defaults(), candidates), mode, regular, contest, regularPreset, tags);
    }

    private static String singleLineTag(String value) {
        if (value.codePoints().anyMatch(c -> Character.isISOControl(c) || c == 0x2028 || c == 0x2029)) {
            throw InputText.invalid("自定义标签须为单行文字");
        }
        return value;
    }

    private static Activity.RegularDefaults validateRegularDefaults(Activity.RegularDefaults input) {
        String call = uppercase(InputText.optional(input.call(), "默认对方呼号", 64));
        if (call != null && !call.matches("[A-Z0-9]+(/[A-Z0-9]+)*")) throw InputText.invalid("默认对方呼号格式无效");
        String freq = InputText.optional(input.freq(), "默认频率（MHz）", 32);
        if (freq != null) {
            if (!freq.matches("[0-9]+(\\.[0-9]+)?") || new BigDecimal(freq).signum() <= 0) {
                throw InputText.invalid("默认频率须为正十进制数（MHz）");
            }
            freq = new BigDecimal(freq).stripTrailingZeros().toPlainString();
        }
        String band = InputText.optional(input.band(), "默认波段", 12);
        if (band != null) band = band.toLowerCase(Locale.ROOT);
        if (band != null && !AdifValues.isBand(band)) throw InputText.invalid("默认波段须为 ADIF 正式值");
        String mode = uppercase(InputText.optional(input.mode(), "默认通联模式", 32));
        if (mode != null && !AdifValues.isMode(mode)) throw InputText.invalid("默认通联模式须为 ADIF 正式值");
        if (call == null && freq == null && band == null && mode == null) return null;
        return new Activity.RegularDefaults(call, freq, band, mode);
    }

    private static String uppercase(String value) { return value == null ? null : value.toUpperCase(Locale.ROOT); }

    private static Activity.Defaults validateDefaults(Activity.Defaults input, Activity.Candidates candidates) {
        if (input == null) { return Activity.Defaults.empty(); }
        return new Activity.Defaults(defaultValue(input.rigs(), candidates.rigs(), "默认设备", 500, Function.identity()),
            defaultValue(input.antennas(), candidates.antennas(), "默认天线", 500, Function.identity()),
            defaultValue(input.feedlines(), candidates.feedlines(), "默认馈线", 500, Function.identity()),
            defaultValue(input.powers(), candidates.powers(), "默认功率", 32, ActivityService::normalizePower),
            defaultValue(input.cities(), candidates.cities(), "默认城市", 500, Function.identity()),
            defaultValue(input.gridsquares(), candidates.gridsquares(), "默认网格", 8,
                value -> InputText.grid(value, "默认网格").toUpperCase(Locale.ROOT)));
    }

    private static String defaultValue(String input, List<String> candidates, String label, int max,
                                      Function<String, String> normalize) {
        String value = InputText.optional(input, label, max);
        if (value == null) { return null; }
        value = normalize.apply(value);
        if (!candidates.contains(value)) { throw InputText.invalid(label + "须为当前分类候选之一"); }
        // A sole candidate already determines its default; only explicit choices need storage.
        return candidates.size() == 1 ? null : value;
    }

    private static boolean hasLegacyValues(Activity.Template template) {
        return template != null && java.util.Arrays.asList(template.myRig(), template.myAntenna(), template.myFeedline(),
            template.txPwr(), template.myCity(), template.myGridsquare()).stream().anyMatch(value ->
                value != null && !value.isBlank());
    }

    private static Activity.Candidates validateLegacyTemplate(Activity.Template legacy) {
        if (legacy == null) { return Activity.Candidates.empty(); }
        var values = new Activity.Candidates(singleOptional(legacy.myRig(), "模板设备", 500),
            singleOptional(legacy.myAntenna(), "模板天线", 500),
            singleOptional(legacy.myFeedline(), "模板馈线", 500),
            singlePower(legacy.txPwr()), singleOptional(legacy.myCity(), "模板地点", 500),
            singleGrid(legacy.myGridsquare()));
        return values;
    }

    private static List<String> singleOptional(String value, String label, int max) {
        String normalized = InputText.optional(value, label, max);
        return normalized == null ? List.of() : List.of(normalized);
    }

    private static List<String> singlePower(String value) {
        String normalized = normalizePower(InputText.optional(value, "模板发射功率（W）", 32));
        return normalized == null ? List.of() : List.of(normalized);
    }

    private static List<String> singleGrid(String value) {
        String normalized = InputText.grid(value, "模板网格");
        return normalized == null ? List.of() : List.of(normalized);
    }

    private static Activity.Candidates validateCandidates(Activity.Candidates input) {
        return new Activity.Candidates(candidateList(input.rigs(), "候选设备", 500, Function.identity()),
            candidateList(input.antennas(), "候选天线", 500, Function.identity()),
            candidateList(input.feedlines(), "候选馈线", 500, Function.identity()),
            candidateList(input.powers(), "候选发射功率（W）", 32, ActivityService::normalizePower),
            candidateList(input.cities(), "候选地点", 500, Function.identity()),
            candidateList(input.gridsquares(), "候选网格", 8, value ->
                InputText.grid(value, "候选网格").toUpperCase(Locale.ROOT)));
    }

    private static List<String> candidateList(List<String> values, String label, int maxLength,
                                              Function<String, String> normalize) {
        if (values == null || values.isEmpty()) { return List.of(); }
        if (values.size() > 50) { throw InputText.invalid(label + "最多允许50项"); }
        var result = new ArrayList<String>(values.size());
        var unique = new java.util.HashSet<String>();
        for (String value : values) {
            if (value == null || value.isBlank()) { throw InputText.invalid(label + "不能包含空白项"); }
            String normalized = normalize.apply(InputText.required(value, label, maxLength));
            if (!unique.add(normalized)) { throw InputText.invalid(label + "不能包含重复值：" + normalized); }
            result.add(normalized);
        }
        return List.copyOf(result);
    }

    private static String normalizePower(String value) {
        if (value == null) { return null; }
        if (!value.matches("[0-9]+(\\.[0-9]+)?")) { throw InputText.invalid("模板发射功率须为非负W十进制数"); }
        return new BigDecimal(value).stripTrailingZeros().toPlainString();
    }

    private static List<AuditEvent.Change> changes(Data before, Data after) {
        var changes = new ArrayList<AuditEvent.Change>();
        String[] names = {"name", "description", "startsAt", "endsAt", "callsignSuffix"};
        var old = before == null ? new String[names.length] : before.values();
        var next = after.values();
        for (int i = 0; i < names.length; i++) {
            if (!Objects.equals(old[i], next[i])) { changes.add(new AuditEvent.Change(names[i], old[i], next[i])); }
        }
        changes.addAll(candidateChanges(before == null ? Activity.Candidates.empty() : before.candidates(), after.candidates()));
        var oldDefaults = before == null ? Activity.Defaults.empty() : before.defaults();
        String[] defaultNames = {"rigs", "antennas", "feedlines", "powers", "cities", "gridsquares"};
        String[] oldValues = defaultValues(oldDefaults);
        String[] newValues = defaultValues(after.defaults());
        for (int i = 0; i < defaultNames.length; i++) {
            if (!Objects.equals(oldValues[i], newValues[i])) {
                changes.add(new AuditEvent.Change("defaults." + defaultNames[i], oldValues[i], newValues[i]));
            }
        }
        if (before == null && after.mode() == Activity.Mode.CONTEST) {
            changes.add(new AuditEvent.Change("mode", null, after.mode().name()));
        }
        addJsonChange(changes, "regularDefaults", before == null ? null : before.regularDefaults(), after.regularDefaults());
        addJsonChange(changes, "contestPreset", before == null ? null : before.contestPreset(), after.contestPreset());
        addJsonChange(changes, "regularPreset", before == null ? null : before.regularPreset(), after.regularPreset());
        addJsonChange(changes, "tags", before == null ? List.of() : before.tags(), after.tags());
        return changes;
    }

    private static void addJsonChange(List<AuditEvent.Change> changes, String name, Object before, Object after) {
        if (!Objects.equals(before, after)) changes.add(new AuditEvent.Change(name, json(before), json(after)));
    }

    private static String json(Object value) { return value == null ? null : JSON.writeValueAsString(value); }

    private static String[] defaultValues(Activity.Defaults defaults) {
        return new String[] {defaults.rigs(), defaults.antennas(), defaults.feedlines(), defaults.powers(),
            defaults.cities(), defaults.gridsquares()};
    }

    private static List<AuditEvent.Change> candidateChanges(Activity.Candidates before, Activity.Candidates after) {
        var result = new ArrayList<AuditEvent.Change>();
        String[] names = {"rigs", "antennas", "feedlines", "powers", "cities", "gridsquares"};
        List<List<String>> old = List.of(before.rigs(), before.antennas(), before.feedlines(), before.powers(),
            before.cities(), before.gridsquares());
        List<List<String>> next = List.of(after.rigs(), after.antennas(), after.feedlines(), after.powers(),
            after.cities(), after.gridsquares());
        for (int category = 0; category < names.length; category++) {
            int count = Math.max(old.get(category).size(), next.get(category).size());
            for (int index = 0; index < count; index++) {
                String previous = index < old.get(category).size() ? old.get(category).get(index) : null;
                String current = index < next.get(category).size() ? next.get(category).get(index) : null;
                if (!Objects.equals(previous, current)) {
                    result.add(new AuditEvent.Change("candidates." + names[category] + "[" + index + "]",
                        previous, current));
                }
            }
        }
        return result;
    }

    private record Data(String name, String description, Instant startsAt, Instant endsAt,
                        String callsignSuffix, Activity.Candidates candidates, Activity.Defaults defaults,
                        Activity.Mode mode, Activity.RegularDefaults regularDefaults, ContestPreset contestPreset,
                        ContestPreset regularPreset, List<String> tags) {
        static Data from(Activity value) {
            var d = value.details();
            return new Data(value.getSpec().name(), d.description(), d.startsAt(), d.endsAt(), d.callsignSuffix(),
                d.candidates() == null ? Activity.Candidates.fromTemplate(d.template()) : d.candidates(),
                d.defaults() == null ? Activity.Defaults.empty() : d.defaults(), value.effectiveMode(),
                d.regularDefaults(), d.contestPreset(), d.regularPreset(), value.tags());
        }
        Activity.Details details(boolean deleted) {
            return new Activity.Details(description, startsAt, endsAt, callsignSuffix, null, deleted, candidates, defaults,
                mode == Activity.Mode.REGULAR ? null : mode, regularDefaults, contestPreset, regularPreset, tags);
        }
        String[] values() {
            return new String[] {name, description, Objects.toString(startsAt, null), Objects.toString(endsAt, null),
                callsignSuffix, first(candidates.rigs()), first(candidates.antennas()), first(candidates.feedlines()),
                first(candidates.powers()), first(candidates.cities()), first(candidates.gridsquares())};
        }
        String digest() {
            String base = digestWithoutTags();
            return tags.isEmpty() ? base : RequestIdentity.digest("activity-tags-v1", base, json(tags));
        }
        private String digestWithoutTags() {
            String original = currentLegacyDigest();
            if (regularPreset != null) {
                return RequestIdentity.digest("activity-regular-preset-v1", original, json(regularDefaults),
                    json(regularPreset));
            }
            if (mode == Activity.Mode.REGULAR && regularDefaults == null) return original;
            return RequestIdentity.digest("activity-entry-mode-v1", original, mode.name(),
                json(regularDefaults), json(contestPreset));
        }
        private String currentLegacyDigest() {
            if (!defaults.equals(Activity.Defaults.empty())) {
                var parts = new ArrayList<>(java.util.Arrays.asList(values()));
                parts.add("activity-defaults-v1");
                addDigestValues(parts, "rigs", candidates.rigs());
                addDigestValues(parts, "antennas", candidates.antennas());
                addDigestValues(parts, "feedlines", candidates.feedlines());
                addDigestValues(parts, "powers", candidates.powers());
                addDigestValues(parts, "cities", candidates.cities());
                addDigestValues(parts, "gridsquares", candidates.gridsquares());
                parts.addAll(java.util.Arrays.asList(defaultValues(defaults)));
                return RequestIdentity.digest(parts.toArray(String[]::new));
            }
            if (List.of(candidates.rigs(), candidates.antennas(), candidates.feedlines(), candidates.powers(),
                candidates.cities(), candidates.gridsquares()).stream().allMatch(values -> values.size() <= 1)) {
                return RequestIdentity.digest(values());
            }
            var parts = new ArrayList<>(java.util.Arrays.asList(values()));
            parts.add("candidates-v1");
            addDigestValues(parts, "rigs", candidates.rigs());
            addDigestValues(parts, "antennas", candidates.antennas());
            addDigestValues(parts, "feedlines", candidates.feedlines());
            addDigestValues(parts, "powers", candidates.powers());
            addDigestValues(parts, "cities", candidates.cities());
            addDigestValues(parts, "gridsquares", candidates.gridsquares());
            return RequestIdentity.digest(parts.toArray(String[]::new));
        }
        private static String first(List<String> values) { return values.isEmpty() ? null : values.getFirst(); }
        private static void addDigestValues(List<String> parts, String name, List<String> values) {
            parts.add(name);
            parts.add(Integer.toString(values.size()));
            parts.addAll(values);
        }
    }

    private static ResponseStatusException conflict(String message) {
        return new ResponseStatusException(HttpStatus.CONFLICT, message);
    }
}
