package com.bi1kbu.qsl.reference;

import static com.bi1kbu.qsl.reference.M2ReferenceProbeSupport.failing;
import static run.halo.app.extension.index.query.Queries.equal;

import com.bi1kbu.qsl.api.ApiModels;
import com.bi1kbu.qsl.api.InputText;
import com.bi1kbu.qsl.api.RequestIdentity;
import com.bi1kbu.qsl.audit.AuditEvent;
import com.bi1kbu.qsl.audit.AuditProbeSupport;
import com.bi1kbu.qsl.audit.AuditWriter;
import com.bi1kbu.qsl.audit.DailyAudit;
import com.bi1kbu.qsl.callsign.CallsignService;
import com.bi1kbu.qsl.qso.Qso;
import com.bi1kbu.qsl.reference.EquipmentModel.Category;
import com.bi1kbu.qsl.reference.EquipmentModel.Review;
import com.bi1kbu.qsl.reference.M2ReferenceProbeSupport.Harness;
import com.bi1kbu.qsl.reference.M2ReferenceProbeSupport.Injection;
import com.bi1kbu.qsl.reference.ReferenceModels.ModelInput;
import com.bi1kbu.qsl.reference.SharedProfile.Field;
import com.bi1kbu.qsl.security.AccessControl;
import com.bi1kbu.qsl.security.AccessControl.Actor;
import java.lang.management.ManagementFactory;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Supplier;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.dao.OptimisticLockingFailureException;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.reactive.function.server.RouterFunction;
import org.springframework.web.reactive.function.server.RouterFunctions;
import org.springframework.web.reactive.function.server.ServerRequest;
import org.springframework.web.reactive.function.server.ServerResponse;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Mono;
import reactor.core.publisher.Signal;
import reactor.core.scheduler.Schedulers;
import run.halo.app.core.extension.endpoint.CustomEndpoint;
import run.halo.app.extension.AbstractExtension;
import run.halo.app.extension.GroupVersion;
import run.halo.app.extension.ListOptions;
import run.halo.app.extension.ReactiveExtensionClient;

/** Real shared indexes, QSO contributions and failure checks; only in the opt-in halo-test JAR. */
@Component
public class M2ReferenceProbeEndpoint implements CustomEndpoint {
    private static final Duration WAIT = Duration.ofSeconds(45);
    private static final long JVM_START = ManagementFactory.getRuntimeMXBean().getStartTime();
    private final ReactiveExtensionClient client;
    private final AccessControl access;
    private final CallsignService callsigns;
    private final AtomicBoolean running = new AtomicBoolean();
    private volatile Report lastReport;

    public M2ReferenceProbeEndpoint(ReactiveExtensionClient client, AccessControl access, CallsignService callsigns) {
        this.client = client;
        this.access = access;
        this.callsigns = callsigns;
    }

    @Override
    public GroupVersion groupVersion() {
        return new GroupVersion("console.api.qslreferenceprobe.halo.run", "v1alpha1");
    }

    @Override
    public RouterFunction<ServerResponse> endpoint() {
        return RouterFunctions.route()
            .POST("/verify", request -> administrator().flatMap(actor -> guarded(() -> verify(actor,
                parameter(request, "owner"), parameter(request, "operator"), parameter(request, "viewer")))))
            .GET("/result", request -> administrator().flatMap(actor -> lastReport == null
                ? Mono.error(new ResponseStatusException(HttpStatus.NOT_FOUND, "本进程尚无共享资料探针结果"))
                : json(lastReport)))
            .POST("/restart-fixture", request -> administrator().flatMap(actor -> guarded(() ->
                restartFixture(owner(parameter(request, "owner"))))))
            .GET("/restart-status/{callsignId}/{qsoId}", request -> administrator().flatMap(actor ->
                Mono.fromCallable(() -> restartStatus(request.pathVariable("callsignId"), request.pathVariable("qsoId")))
                    .subscribeOn(Schedulers.boundedElastic()).flatMap(M2ReferenceProbeEndpoint::json)))
            .POST("/restart-resume", request -> administrator().flatMap(actor ->
                request.bodyToMono(RestartInput.class).flatMap(input -> guarded(() -> resumeAfterRestart(actor, input)))))
            .build();
    }

    private Mono<ServerResponse> guarded(Supplier<?> action) {
        if (!running.compareAndSet(false, true)) {
            return Mono.error(new ResponseStatusException(HttpStatus.CONFLICT, "共享资料探针正在运行"));
        }
        return Mono.fromCallable(action::get).subscribeOn(Schedulers.boundedElastic())
            .doFinally(signal -> running.set(false)).cache().flatMap(M2ReferenceProbeEndpoint::json)
            .onErrorResume(ProbeFailure.class, error -> ServerResponse.status(HttpStatus.INTERNAL_SERVER_ERROR)
                .contentType(MediaType.APPLICATION_JSON).header("Cache-Control", "no-store").bodyValue(error.report));
    }

    private Mono<Actor> administrator() {
        return access.currentActor().flatMap(actor -> actor.superuser() ? Mono.just(actor)
            : Mono.error(new ResponseStatusException(HttpStatus.FORBIDDEN, "共享资料平台探针仅允许超管")));
    }

    private Report verify(Actor administrator, String ownerName, String operatorName, String viewerName) {
        Instant started = Instant.now();
        var checks = new ArrayList<Check>();
        var owner = owner(ownerName);
        var operator = await(access.actorFor(operatorName));
        var viewer = await(access.actorFor(viewerName));
        check(checks, started, "current-native-role-fixtures", () -> {
            ensure(operator.operator() && !operator.callsignAdmin() && !operator.superuser(), "须提供真实纯操作员账号");
            ensure(!viewer.operator(), "须提供真实非操作员账号");
            // A missing username is not evidence that a real viewer account was denied.
            await(client.get(run.halo.app.core.extension.User.class, viewerName));
            return Map.of("owner", ownerName, "operator", operatorName, "viewer", viewerName,
                "rolesResolvedFromHalo", true, "jvmStart", JVM_START);
        });
        check(checks, started, "platform-multivalue-model-index-and-category", () -> modelIndexes(owner));
        check(checks, started, "platform-proposal-key-unique", () -> proposalIndex(owner));
        check(checks, started, "platform-profile-subject-unique", () -> subjectIndex(owner));
        check(checks, started, "shared-operator-private-instance-and-current-viewer-denial",
            () -> permissions(owner, operator, viewer));
        check(checks, started, "concurrent-qso-shared-profile-and-repeated-contribution",
            () -> contributions(owner, administrator));
        check(checks, started, "frozen-unknown-adoption-keeps-old-qso-out-of-usage", () -> unknown(owner, operator));
        check(checks, started, "soft-delete-model-candidate-profile-preservation", () -> softDelete(owner, operator));
        for (ModelStage stage : ModelStage.values()) {
            for (boolean after : new boolean[] {false, true}) {
                check(checks, started, "model-" + stage.name().toLowerCase() + (after ? "-after-commit" : "-before-write"),
                    () -> modelFailure(operator, stage, after));
            }
        }
        for (QsoStage stage : QsoStage.values()) {
            for (boolean after : new boolean[] {false, true}) {
                check(checks, started, "qso-" + stage.name().toLowerCase() + (after ? "-after-commit" : "-before-write"),
                    () -> qsoFailure(owner, stage, after));
            }
        }
        check(checks, started, "pending-reference-left-for-actual-halo-restart", () -> restartFixture(owner));
        lastReport = new Report(started, Instant.now(), JVM_START, true, List.copyOf(checks));
        return lastReport;
    }

    private Map<String, Object> modelIndexes(Actor owner) {
        String token = token();
        var first = rawModel(owner, Category.RIG, "主型号" + token, List.of("自由键" + token, "占用键" + token), null);
        var second = rawModel(owner, Category.RIG, "另一型号" + token, List.of("占用键" + token), null);
        await(client.create(second));
        expectDuplicate(() -> await(client.create(first)));
        ensure(!await(client.fetch(EquipmentModel.class, first.getMetadata().getName()).hasElement()), "冲突型号被持久保存");
        ensure(count(EquipmentModel.class, "matchKeys", "RIG:自由键" + token) == 0, "多值唯一冲突未回滚已插入的其他键");
        var free = rawModel(owner, Category.RIG, "自由键" + token, List.of(), null);
        await(client.create(free));
        var category = rawModel(owner, Category.ANTENNA, "占用键" + token, List.of(), null);
        await(client.create(category));
        var collisionA = rawModel(owner, Category.FEEDLINE, "并发" + token, List.of(), null);
        var collisionB = rawModel(owner, Category.FEEDLINE, "并发" + token, List.of(), null);
        concurrentUnique(collisionA, collisionB);
        var old = await(client.get(EquipmentModel.class, free.getMetadata().getName()));
        var edited = rawSpec(old.getSpec(), "自由键更正" + token);
        var current = await(client.get(EquipmentModel.class, free.getMetadata().getName()));
        current.setSpec(edited);
        var saved = await(client.update(current));
        expectOptimistic(() -> await(client.update(old)));
        ensure(count(EquipmentModel.class, "matchKeys", "RIG:自由键更正" + token) == 1, "编辑未更新真实名称索引");
        ensure(count(EquipmentModel.class, "matchKeys", "RIG:自由键" + token) == 0, "编辑后残留旧名称索引");
        return Map.of("token", token, "partialIndexRollback", true, "sameNameDifferentCategory", true,
            "concurrentSuccesses", 1, "concurrentUniqueConflicts", 1, "optimisticVersion", saved.getMetadata().getVersion());
    }

    private Map<String, Object> proposalIndex(Actor owner) {
        String name = "未知唯一" + token();
        var first = rawModel(owner, Category.RIG, name, List.of(), name);
        var second = rawModel(owner, Category.RIG, name.toLowerCase(), List.of(), name.toLowerCase());
        concurrentUnique(first, second);
        ensure(count(EquipmentModel.class, "proposalKey", "RIG:" + ReferenceText.key(name)) == 1, "待整理唯一键未生效");
        ensure(count(EquipmentModel.class, "matchKeys", "RIG:" + ReferenceText.key(name)) == 0, "待整理候选进入正式名称索引");
        return Map.of("proposalKey", "RIG:" + ReferenceText.key(name), "persisted", 1, "approvedMatches", 0);
    }

    private Map<String, Object> subjectIndex(Actor owner) {
        String subject = subject();
        var first = rawProfile(owner, subject);
        var second = rawProfile(owner, subject);
        concurrentUnique(first, second);
        ensure(count(SharedProfile.class, "subject", subject) == 1, "同主体存在重复档案");
        return Map.of("subject", subject, "persisted", 1, "concurrentUniqueConflicts", 1);
    }

    private Map<String, Object> permissions(Actor owner, Actor operator, Actor viewer) {
        var h = harness(client);
        String instance = instance(owner);
        var qso = await(h.qsos().create(owner, instance, input(subject(), null)));
        var model = await(h.models().create(owner, model("Permission model " + token(), List.of())));
        var edited = await(h.models().edit(operator, model.id(), new ModelInput(null, model.version(), Category.RIG,
            null, model.model(), List.of("操作员别名" + token()), null, "操作员独立维护")));
        ensure(edited.updatedBy().equals(operator.username()), "共享维护未记录真实操作员");
        await(h.profiles().get(operator, qso.contactProfileId()));
        expectStatus(403, () -> await(h.qsos().get(operator, instance, qso.qsoId())));
        var forged = new Actor(viewer.username(), true, true, true);
        expectStatus(403, () -> await(h.models().list(forged, null, null, false, 1, 20, null)));
        expectStatus(403, () -> await(h.models().create(forged, model("Unauthorized model " + token(), List.of()))));
        expectStatus(403, () -> await(h.profiles().get(forged, qso.contactProfileId())));
        expectStatus(403, () -> await(h.references().suggest(forged, qso.call(), null, Field.QTH, null, false)));
        return Map.of("callsignId", instance, "qsoId", qso.qsoId(), "profileId", qso.contactProfileId(),
            "operatorSharedMaintenance", true, "operatorPrivateQsoDenied", true, "forgedViewerRolesDenied", true);
    }

    private Map<String, Object> contributions(Actor owner, Actor administrator) {
        var h = harness(client);
        String instance = instance(owner);
        String subject = subject();
        var model = await(h.models().create(owner, model("Concurrent model " + token(), List.of("别名" + token()))));
        var commandA = input(subject, model.aliases().getFirst());
        var commandB = input(subject.toLowerCase(), model.model());
        var pair = await(Mono.zip(h.qsos().create(owner, instance, commandA),
            h.qsos().create(administrator, instance, commandB)));
        var first = pair.getT1();
        var second = pair.getT2();
        ensure(first.contactProfileId().equals(second.contactProfileId()), "同主体并发生成多份共享档案");
        ensure(count(SharedProfile.class, "subject", subject) == 1, "主体索引查询出现多份档案");
        var profile = await(client.get(SharedProfile.class, first.contactProfileId()));
        ensure(profile.getSpec().candidates().size() == 4, "同值贡献未按字段去重");
        ensure(profile.getSpec().candidates().stream().filter(item -> item.field() == Field.RIG).count() == 1,
            "型号和别名生成多份曾用记录");
        ensure(await(h.qsos().create(owner, instance, commandA)).equals(first), "原创建重放改变通联");
        var noOp = await(h.qsos().resumeReference(owner, instance, first.qsoId()));
        ensure(noOp.equals(first), "重复继续补充改变已完成通联");
        ensure(await(client.get(SharedProfile.class, profile.getMetadata().getName())).getMetadata().getVersion()
            .equals(profile.getMetadata().getVersion()), "重复贡献产生额外共享写入");
        return Map.of("callsignId", instance, "qsoIds", List.of(first.qsoId(), second.qsoId()),
            "profileId", first.contactProfileId(), "subjectCount", 1, "candidateCount", 4,
            "formalAliasDeduplicated", true, "repeatNoAdditionalWrite", true);
    }

    private Map<String, Object> unknown(Actor owner, Actor operator) {
        var h = harness(client);
        String instance = instance(owner);
        String subject = subject();
        String name = "自制 未知" + token();
        var command = input(subject, name);
        var original = await(h.qsos().create(owner, instance, command));
        var persisted = await(client.get(Qso.class, original.qsoId()));
        var fields = persisted.getSpec().fields();
        ensure(persisted.getEquipmentReferences().getFirst().modelId() == null, "未知型号被自动归为正式型号");
        var proposal = await(h.models().proposals(operator, name, Review.PENDING, 1, 20)).items().getFirst();
        ensure(!original.referenceWarnings().isEmpty(), "未知型号未提示待整理");
        ensure(rigCandidates(original.contactProfileId()) == 0, "未知型号进入曾用清单");
        var adopted = await(h.models().adopt(operator, proposal.id(), new ModelInput(null, proposal.version(), Category.RIG,
            null, "Formal model " + token(), List.of(), "5.0", "真实探针人工采纳")));
        ensure(adopted.id().equals(proposal.id()), "采纳没有保留原ID");
        ensure(rigCandidates(original.contactProfileId()) == 0, "采纳反向补入旧QSO曾用");
        ensure(await(client.get(Qso.class, original.qsoId())).getSpec().fields().equals(fields), "采纳改写旧QSO字段");
        ensure(await(h.qsos().create(owner, instance, command)).equals(original), "旧创建重放改写已保存QSO");
        var equivalent = edit(original, name.toUpperCase().replace(" ", ""));
        var changed = await(h.qsos().edit(owner, instance, original.qsoId(), equivalent));
        ensure(rigCandidates(original.contactProfileId()) == 0, "旧未知输入仅大小写或空白变化被追溯采纳");
        ensure(await(client.get(Qso.class, changed.qsoId())).getEquipmentReferences().getFirst().modelId() == null,
            "旧未知分类在编辑中被重新推断");
        var later = await(h.qsos().create(owner, instance, input(subject, name)));
        ensure(rigCandidates(later.contactProfileId()) == 1, "新QSO正式匹配未补入曾用");
        ensure(count(EquipmentModel.class, "proposalKey", "RIG:" + ReferenceText.key(name)) == 1,
            "同未知型号重复生成待整理条目");
        return Map.of("callsignId", instance, "oldQsoId", original.qsoId(), "newQsoId", later.qsoId(),
            "modelId", adopted.id(), "profileId", original.contactProfileId(), "adoptKeptId", true,
            "oldUsageNotRetrofitted", true, "equivalentEditStaysUnknown", true, "newQsoAddsUsage", true);
    }

    private Map<String, Object> softDelete(Actor owner, Actor operator) {
        var h = harness(client);
        String instance = instance(owner);
        String subject = subject();
        var model = await(h.models().create(operator, model("Deleted model " + token(), List.of())));
        var original = await(h.qsos().create(owner, instance, input(subject, model.model())));
        var oldFields = await(client.get(Qso.class, original.qsoId())).getSpec().fields();
        var deleted = await(h.models().state(operator, model.id(), new ReferenceModels.State(model.version(), true)));
        var repeated = await(h.qsos().create(owner, instance, input(subject, model.model())));
        ensure(!repeated.referenceWarnings().isEmpty() && await(h.models().get(operator, model.id())).deleted(),
            "日志保存静默恢复软删型号");
        expectStatus(409, () -> await(h.models().create(operator, model(model.model(), List.of()))));
        await(h.models().state(operator, model.id(), new ReferenceModels.State(deleted.version(), false)));
        var profile = await(h.profiles().get(operator, original.contactProfileId()));
        var rig = profile.candidates().stream().filter(item -> item.field() == Field.RIG).findFirst().orElseThrow();
        var withoutRig = await(h.profiles().candidateState(operator, profile.id(), rig.id(),
            new ReferenceModels.State(profile.version(), true)));
        var candidateRetry = await(h.qsos().create(owner, instance, input(subject, model.model())));
        ensure(!candidateRetry.referenceWarnings().isEmpty(), "软删曾用候选命中未提示");
        ensure(await(h.profiles().get(operator, profile.id())).candidates().stream()
            .filter(item -> item.id().equals(rig.id())).allMatch(SharedProfile.Candidate::deleted), "软删候选被自动恢复");
        var hidden = await(h.profiles().state(operator, profile.id(), new ReferenceModels.State(withoutRig.version(), true)));
        var profileRetry = await(h.qsos().create(owner, instance, input(subject, null)));
        ensure(!profileRetry.referenceWarnings().isEmpty(), "软删档案命中未提示");
        ensure(await(h.profiles().get(operator, profile.id())).deleted(), "软删档案被自动恢复");
        var restored = await(h.profiles().state(operator, profile.id(), new ReferenceModels.State(hidden.version(), false)));
        ensure(restored.id().equals(profile.id()) && count(SharedProfile.class, "subject", subject) == 1, "恢复未保留唯一原档案");
        ensure(await(client.get(Qso.class, original.qsoId())).getSpec().fields().equals(oldFields), "共享软删或恢复回写旧QSO");
        return Map.of("callsignId", instance, "qsoId", original.qsoId(), "modelId", model.id(),
            "profileId", profile.id(), "candidateId", rig.id(), "softDeletePreserved", true,
            "manualRestoreSameId", true, "oldQsoUnchanged", true);
    }

    private Map<String, Object> modelFailure(Actor actor, ModelStage stage, boolean after) {
        var command = model("Fault model " + token(), List.of());
        String id = RequestIdentity.name("model", actor.username(), command.requestId());
        var injection = new Injection(value -> switch (stage) {
            case BUSINESS -> value instanceof EquipmentModel model && model.getMetadata().getName().equals(id)
                && model.getPendingAudit() != null;
            case AUDIT -> auditContains(value, id);
            case ACK -> value instanceof EquipmentModel model && model.getMetadata().getName().equals(id)
                && model.getPendingAudit() == null;
        }, after);
        var broken = harness(failing(client, injection));
        expectStatus(503, () -> await(broken.models().create(actor, command)));
        ensure(injection.fired().get(), "型号故障未注入");
        var stored = await(client.fetch(EquipmentModel.class, id));
        boolean committed = stage != ModelStage.BUSINESS || after;
        boolean acknowledged = stage == ModelStage.ACK && after;
        ensure((stored != null) == committed, "型号实际持久状态与注入时机不符");
        if (stored != null) { ensure((stored.getPendingAudit() != null) == !acknowledged, "型号待补状态错误"); }
        var recovered = await(harness(client).models().create(actor, command));
        ensure(!recovered.auditPending(), "型号原创建重放未恢复");
        var entries = events(id, recovered.createdAt());
        ensure(entries.size() == 1 && entries.getFirst().actor().equals(actor.username()), "型号恢复审计缺失、重复或操作者错误");
        ensure(entries.getFirst().occurredAt().equals(recovered.createdAt()), "恢复覆盖型号原创建时间");
        return Map.of("modelId", id, "afterCommit", after, "persistedBeforeRecovery", committed,
            "auditPendingBeforeRecovery", committed && !acknowledged, "auditEventsAfterRecovery", 1,
            "recoveryScope", "fresh-collaborators-same-jvm");
    }

    private Map<String, Object> qsoFailure(Actor owner, QsoStage stage, boolean after) {
        String instance = instance(owner);
        var command = input(subject(), null);
        String id = qsoId(owner, instance, command);
        String profileId = ReferenceText.id("profile", "qso:" + id + ":create");
        var injection = new Injection(value -> selected(stage, value, id, profileId), after);
        var broken = harness(failing(client, injection));
        expectStatus(503, () -> await(broken.qsos().create(owner, instance, command)));
        ensure(injection.fired().get(), "QSO共享故障未注入");
        var stored = await(client.fetch(Qso.class, id));
        boolean committed = stage != QsoStage.BUSINESS || after;
        boolean referenceDone = stage == QsoStage.REFERENCE_ACK && after;
        ensure((stored != null) == committed, "QSO持久状态不符");
        if (committed) {
            ensure((stored.getPendingReference() != null) == !referenceDone, "QSO共享待补状态不符");
            if (stored.getPendingReference() != null) {
                ensure(stored.getPendingReference().actor().equals(owner.username())
                    && stored.getPendingReference().occurredAt().equals(stored.getSpec().createdAt()), "共享任务丢失原操作者或时间");
                expectStatus(409, () -> await(harness(client).qsos().edit(owner, instance, id,
                    edit(await(harness(client).qsos().get(owner, instance, id)), null))));
            }
        }
        var recovered = await(harness(client).qsos().create(owner, instance, command));
        ensure(!recovered.referencePending() && !recovered.auditPending(), "原创建重放未补完共享任务");
        var profile = await(client.get(SharedProfile.class, recovered.contactProfileId()));
        ensure(profile.getPendingAudit() == null, "共享档案恢复后仍有审计待补");
        ensure(profile.getSpec().candidates().size() == 3, "共享任务恢复重复或遗漏候选");
        ensure(count(SharedProfile.class, "subject", command.call()) == 1, "故障恢复生成重复档案");
        ensure(events(id, recovered.createdAt()).size() == 1, "QSO恢复造成重复审计");
        var profileEvents = events(profile.getMetadata().getName(), recovered.createdAt());
        ensure(profileEvents.size() == 2, "档案创建与增量事件重复或遗漏");
        ensure(profileEvents.stream().allMatch(event -> event.actor().equals(owner.username())
            && event.occurredAt().equals(recovered.createdAt())), "共享恢复事件未保留原身份或时间");
        return Map.of("callsignId", instance, "qsoId", id, "profileId", recovered.contactProfileId(),
            "afterCommit", after, "persistedBeforeRecovery", committed, "referencePendingBeforeRecovery", committed && !referenceDone,
            "candidateCount", 3, "qsoAuditCount", 1, "profileAuditCount", 2,
            "recoveryScope", "fresh-collaborators-same-jvm");
    }

    private Map<String, Object> restartFixture(Actor owner) {
        String instance = instance(owner);
        var command = input(subject(), "重启前未知" + token());
        String id = qsoId(owner, instance, command);
        String profileId = ReferenceText.id("profile", "qso:" + id + ":create");
        var injection = new Injection(value -> selected(QsoStage.SHARED_BUSINESS, value, id, profileId), false);
        expectStatus(503, () -> await(harness(failing(client, injection)).qsos().create(owner, instance, command)));
        ensure(injection.fired().get(), "重启样本故障未注入");
        var stored = await(client.get(Qso.class, id));
        ensure(stored.getPendingAudit() == null && stored.getPendingReference() != null,
            "重启样本未保留仅共享待补的持久状态");
        ensure(!await(client.fetch(SharedProfile.class, profileId).hasElement()), "重启样本档案已提前创建");
        var result = new LinkedHashMap<>(pendingEvidence(stored));
        result.put("preparedJvmStart", JVM_START);
        result.put("pendingLeftForActualRestart", true);
        result.put("expectedProfileId", profileId);
        result.put("expectedProfileAbsent", true);
        return result;
    }

    private Map<String, Object> restartStatus(String instance, String id) {
        var stored = await(client.get(Qso.class, id));
        ensure(stored.getSpec().callsignId().equals(instance), "重启样本实例不匹配");
        var result = new LinkedHashMap<>(pendingEvidence(stored));
        result.put("currentJvmStart", JVM_START);
        result.put("recordPredatesCurrentJvm", stored.getSpec().createdAt().toEpochMilli() < JVM_START);
        return result;
    }

    private Map<String, Object> resumeAfterRestart(Actor administrator, RestartInput input) {
        if (input.preparedJvmStart() <= 0 || input.preparedJvmStart() >= JVM_START) {
            throw InputText.invalid("须在真实重启Halo后提供原样本preparedJvmStart");
        }
        var before = await(client.get(Qso.class, input.qsoId()));
        ensure(before.getSpec().callsignId().equals(input.callsignId()), "待恢复样本实例错误");
        ensure(before.getSpec().createdAt().toEpochMilli() < JVM_START, "当前JVM内新建对象不构成真实重启证据");
        var pending = before.getPendingReference();
        ensure(pending != null && pending.id().equals(input.contributionId())
            && pending.actor().equals(input.originalActor()) && pending.occurredAt().equals(input.occurredAt()),
            "持久任务与重启前保存的证据不一致");
        var h = harness(client);
        var recovered = await(h.qsos().resumeReference(administrator, input.callsignId(), input.qsoId()));
        ensure(!recovered.referencePending() && !recovered.auditPending(), "真实重启后恢复未完成");
        var after = await(client.get(Qso.class, input.qsoId()));
        ensure(after.getSpec().equals(before.getSpec()) && after.getEquipmentReferences().equals(before.getEquipmentReferences()),
            "恢复改写原通联或冻结型号判断");
        ensure(rigCandidates(recovered.contactProfileId()) == 0, "重启恢复把冻结未知型号补入曾用");
        var entries = events(recovered.contactProfileId(), pending.occurredAt());
        ensure(entries.size() == 2 && entries.stream().allMatch(event -> event.actor().equals(pending.actor())
            && event.occurredAt().equals(pending.occurredAt())), "重启补充未保留原操作者与时间或重复写审计");
        ensure(await(h.qsos().resumeReference(administrator, input.callsignId(), input.qsoId())).equals(recovered),
            "真实重启后重复继续不是幂等");
        return Map.of("callsignId", input.callsignId(), "qsoId", input.qsoId(), "profileId", recovered.contactProfileId(),
            "preparedJvmStart", input.preparedJvmStart(), "currentJvmStart", JVM_START, "actualJvmRestartVerified", true,
            "originalActor", pending.actor(), "occurredAt", pending.occurredAt().toString(),
            "profileAuditCount", 2, "unknownUsageCount", 0);
    }

    private static boolean selected(QsoStage stage, Object value, String qsoId, String profileId) {
        return switch (stage) {
            case BUSINESS -> value instanceof Qso qso && qso.getMetadata().getName().equals(qsoId) && qso.getPendingAudit() != null;
            case AUDIT -> auditContains(value, qsoId);
            case AUDIT_ACK -> value instanceof Qso qso && qso.getMetadata().getName().equals(qsoId)
                && qso.getPendingAudit() == null && qso.getPendingReference() != null;
            case SHARED_BUSINESS -> value instanceof SharedProfile profile && profile.getMetadata().getName().equals(profileId)
                && profile.getPendingAudit() != null;
            case SHARED_AUDIT -> auditContains(value, profileId);
            case SHARED_ACK -> value instanceof SharedProfile profile && profile.getMetadata().getName().equals(profileId)
                && profile.getPendingAudit() == null;
            case REFERENCE_ACK -> value instanceof Qso qso && qso.getMetadata().getName().equals(qsoId)
                && qso.getPendingAudit() == null && qso.getPendingReference() == null;
        };
    }

    private static boolean auditContains(Object value, String id) {
        return value instanceof DailyAudit day && day.getSpec().entries().stream().anyMatch(event -> event.objectId().equals(id));
    }

    private Map<String, Object> pendingEvidence(Qso value) {
        var result = new LinkedHashMap<String, Object>();
        result.put("callsignId", value.getSpec().callsignId());
        result.put("qsoId", value.getMetadata().getName());
        result.put("version", value.getMetadata().getVersion());
        result.put("createdAt", value.getSpec().createdAt().toString());
        result.put("auditPending", value.getPendingAudit() != null);
        result.put("referencePending", value.getPendingReference() != null);
        if (value.getPendingReference() != null) {
            var pending = value.getPendingReference();
            result.put("contributionId", pending.id());
            result.put("originalActor", pending.actor());
            result.put("occurredAt", pending.occurredAt().toString());
            result.put("subject", pending.subject());
            result.put("frozenUnknownCount", pending.equipment().stream().filter(item -> item.modelId() == null).count());
        }
        return result;
    }

    private void concurrentUnique(AbstractExtension first, AbstractExtension second) {
        var pair = await(Mono.zip(client.create(first).materialize(), client.create(second).materialize()));
        var signals = List.of(pair.getT1(), pair.getT2());
        ensure(signals.stream().filter(Signal::hasValue).count() == 1, "真实并发唯一写入应恰好一次成功");
        ensure(signals.stream().filter(signal -> signal.getThrowable() instanceof DuplicateKeyException).count() == 1,
            "真实并发唯一写入应恰好一次唯一冲突");
    }

    private long rigCandidates(String profileId) {
        return await(client.get(SharedProfile.class, profileId)).getSpec().candidates().stream()
            .filter(item -> item.field() == Field.RIG && !item.deleted()).count();
    }

    private List<AuditEvent> events(String id, Instant at) {
        return await(AuditProbeSupport.entries(client, AuditWriter.dayOf(at))
            .map(auditEvents -> auditEvents.stream().filter(event -> event.objectId().equals(id)).toList()));
    }

    private <T extends AbstractExtension> long count(Class<T> type, String index, String value) {
        return await(client.countBy(type, ListOptions.builder().andQuery(equal(index, value)).build()));
    }

    private Harness harness(ReactiveExtensionClient target) { return M2ReferenceProbeSupport.harness(target, access, callsigns); }
    private Actor owner(String name) {
        var actor = await(access.actorFor(name));
        ensure(actor.callsignAdmin(), "须提供真实呼号管理员账号");
        return actor;
    }
    private String instance(Actor owner) {
        return await(callsigns.create(owner, new ApiModels.CreateInstance(key(), "TEST-M203-PROBE"))).callsignId();
    }
    private static String parameter(ServerRequest request, String name) {
        return InputText.required(request.queryParam(name).orElse(null), name, 100);
    }
    private static ApiModels.CreateQso input(String call, String rig) {
        return new ApiModels.CreateQso(key(), "2026-10-20", "12:34:56", "M203PROBE/P", call,
            "SSB", "20m", "14.074", "北京", null, "上海", null, "PM01", null,
            null, null, null, null, rig, null, null, "0.00", null);
    }
    private static ApiModels.EditQso edit(ApiModels.QsoView qso, String rig) {
        return new ApiModels.EditQso(qso.version(), qso.qsoDate(), qso.timeOn(), qso.stationCallsign(), qso.call(),
            qso.mode(), qso.band(), qso.freq(), qso.myCity(), qso.myGridsquare(), qso.qth(), qso.address(), qso.gridsquare(),
            qso.callSubject(), qso.myRig(), qso.myAntenna(), qso.myFeedline(), qso.txPwr(), rig,
            qso.antenna(), qso.feedline(), qso.rxPwr());
    }
    private static ModelInput model(String name, List<String> aliases) {
        return new ModelInput(key(), null, Category.RIG, null, name, aliases, null, "M203探针");
    }
    private static EquipmentModel rawModel(Actor actor, Category category, String name, List<String> aliases, String original) {
        var value = new EquipmentModel();
        value.setMetadata(RequestIdentity.metadata("probe-model-" + key()));
        Instant now = Instant.now();
        value.setSpec(new EquipmentModel.Spec(category, null, name, aliases, null, "M203直接索引探针",
            false, original == null ? Review.APPROVED : Review.PENDING, original, null,
            actor.username(), now, actor.username(), now));
        return value;
    }
    private static EquipmentModel.Spec rawSpec(EquipmentModel.Spec before, String name) {
        return new EquipmentModel.Spec(before.category(), before.brand(), name, before.aliases(), before.ratedPower(),
            before.source(), before.deleted(), before.review(), before.originalName(), before.linkedModelId(),
            before.createdBy(), before.createdAt(), before.updatedBy(), Instant.now());
    }
    private static SharedProfile rawProfile(Actor actor, String subject) {
        var value = new SharedProfile();
        value.setMetadata(RequestIdentity.metadata("probe-profile-" + key()));
        Instant now = Instant.now();
        value.setSpec(new SharedProfile.Spec(subject, null, null, false, List.of(), List.of(), null,
            actor.username(), now, actor.username(), now));
        return value;
    }
    private static String qsoId(Actor actor, String instance, ApiModels.CreateQso input) {
        return RequestIdentity.name("qso", instance + ":" + actor.username(), input.requestId());
    }
    private void check(List<Check> checks, Instant started, String label, Supplier<Map<String, Object>> action) {
        try { checks.add(new Check(label, true, action.get(), null)); }
        catch (RuntimeException error) {
            String reason = error instanceof AssertionFailure ? error.getMessage()
                : error instanceof ResponseStatusException status ? "HTTP_" + status.getStatusCode().value()
                : error.getClass().getSimpleName();
            checks.add(new Check(label, false, Map.of(), reason));
            lastReport = new Report(started, Instant.now(), JVM_START, false, List.copyOf(checks));
            throw new ProbeFailure(lastReport);
        }
    }
    private static void expectDuplicate(Runnable action) {
        try { action.run(); } catch (DuplicateKeyException expected) { return; }
        throw new AssertionFailure("真实Halo未拒绝重复唯一索引键");
    }
    private static void expectOptimistic(Runnable action) {
        try { action.run(); } catch (OptimisticLockingFailureException expected) { return; }
        throw new AssertionFailure("真实Halo未拒绝旧版本覆盖");
    }
    private static void expectStatus(int expected, Runnable action) {
        try { action.run(); }
        catch (ResponseStatusException error) {
            ensure(error.getStatusCode().value() == expected, "接口返回状态不符，应为" + expected);
            return;
        }
        throw new AssertionFailure("预期拒绝没有发生，应为" + expected);
    }
    private static void ensure(boolean value, String message) { if (!value) { throw new AssertionFailure(message); } }
    private static <T> T await(Mono<T> mono) { return mono.block(WAIT); }
    private static String key() { return UUID.randomUUID().toString(); }
    private static String token() { return key().replace("-", "").substring(0, 12).toUpperCase(java.util.Locale.ROOT); }
    private static String subject() { return "P3" + token(); }
    private static Mono<ServerResponse> json(Object value) {
        return ServerResponse.ok().contentType(MediaType.APPLICATION_JSON).header("Cache-Control", "no-store").bodyValue(value);
    }
    private enum ModelStage { BUSINESS, AUDIT, ACK }
    private enum QsoStage { BUSINESS, AUDIT, AUDIT_ACK, SHARED_BUSINESS, SHARED_AUDIT, SHARED_ACK, REFERENCE_ACK }
    public record RestartInput(String callsignId, String qsoId, long preparedJvmStart,
                               String contributionId, String originalActor, Instant occurredAt) { }
    public record Check(String label, boolean passed, Map<String, Object> evidence, String failure) { }
    public record Report(Instant startedAt, Instant finishedAt, long jvmStart, boolean passed, List<Check> checks) { }
    private static final class ProbeFailure extends RuntimeException {
        private final Report report;
        private ProbeFailure(Report value) { super("Shared reference platform probe failed"); report = value; }
    }
    private static final class AssertionFailure extends RuntimeException {
        private AssertionFailure(String message) { super(message); }
    }
}
