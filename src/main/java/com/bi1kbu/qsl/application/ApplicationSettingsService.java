package com.bi1kbu.qsl.application;

import com.bi1kbu.qsl.api.InputText;
import com.bi1kbu.qsl.api.IntegerInput;
import com.bi1kbu.qsl.api.RequestIdentity;
import com.bi1kbu.qsl.audit.AuditEvent;
import com.bi1kbu.qsl.audit.AuditWriter;
import com.bi1kbu.qsl.callsign.CallsignInstance;
import com.bi1kbu.qsl.callsign.CallsignService;
import com.bi1kbu.qsl.security.AccessControl.Actor;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Mono;
import run.halo.app.extension.ReactiveExtensionClient;
import tools.jackson.databind.annotation.JsonDeserialize;

@Component
public class ApplicationSettingsService {
    private final ReactiveExtensionClient client;
    private final CallsignService callsigns;
    private final ApplicationOperations operations;
    private final AuditWriter audit;
    private final ApplicationEmailConfiguration emailConfiguration;

    public ApplicationSettingsService(ReactiveExtensionClient client, CallsignService callsigns,
                                      ApplicationOperations operations, AuditWriter audit,
                                      ApplicationEmailConfiguration emailConfiguration) {
        this.client = client;
        this.callsigns = callsigns;
        this.operations = operations;
        this.audit = audit;
        this.emailConfiguration = emailConfiguration;
    }

    public record Edit(@JsonDeserialize(using = IntegerInput.class) Long version,
                       Boolean eyeballEnabled, Boolean qslEnabled,
                       @JsonDeserialize(using = IntegerInput.class) Long maxEyeballDesigns, Boolean verifyEmailEnabled,
                       Boolean publicQueryEnabled, @JsonDeserialize(using = ApplicationReviewModeInput.class) ApplicationSettings.ReviewMode eyeballReviewMode,
                       @JsonDeserialize(using = ApplicationReviewModeInput.class) ApplicationSettings.ReviewMode qslReviewMode,
                       @JsonDeserialize(using = IntegerInput.class) Long cooldownMinutes,
                       Boolean notifyStationOnAutoApproval) {
        public Edit(Long version, Boolean eyeballEnabled, Boolean qslEnabled,
                    Long maxEyeballDesigns, Boolean verifyEmailEnabled, Boolean publicQueryEnabled) {
            this(version, eyeballEnabled, qslEnabled, maxEyeballDesigns, verifyEmailEnabled,
                publicQueryEnabled, null, null, null, null);
        }
        public Edit(Long version, Boolean eyeballEnabled, Boolean qslEnabled,
                    Long maxEyeballDesigns, Boolean verifyEmailEnabled) {
            this(version, eyeballEnabled, qslEnabled, maxEyeballDesigns, verifyEmailEnabled, null);
        }
    }
    public record View(String callsignId, long version, boolean eyeballEnabled, boolean qslEnabled,
                       int maxEyeballDesigns, boolean auditPending, boolean verifyEmailEnabled,
                       boolean publicQueryEnabled, ApplicationSettings.ReviewMode eyeballReviewMode,
                       ApplicationSettings.ReviewMode qslReviewMode, int cooldownMinutes,
                       boolean notifyStationOnAutoApproval) {
        public View(String callsignId, long version, boolean eyeballEnabled, boolean qslEnabled,
                    int maxEyeballDesigns, boolean auditPending, boolean verifyEmailEnabled, boolean publicQueryEnabled) {
            this(callsignId, version, eyeballEnabled, qslEnabled, maxEyeballDesigns, auditPending,
                verifyEmailEnabled, publicQueryEnabled, ApplicationSettings.ReviewMode.MANUAL,
                ApplicationSettings.ReviewMode.MANUAL, 5, false);
        }
    }
    public enum Kind { EYEBALL, QSL }
    public record OpenInstance(CallsignInstance instance, int maxEyeballDesigns, boolean verifyEmailEnabled,
                                ApplicationSettings.ReviewMode eyeballReviewMode, ApplicationSettings.ReviewMode qslReviewMode,
                                int cooldownMinutes, boolean notifyStationOnAutoApproval) {
        public OpenInstance(CallsignInstance instance, int maxEyeballDesigns, boolean verifyEmailEnabled) {
            this(instance, maxEyeballDesigns, verifyEmailEnabled, ApplicationSettings.ReviewMode.MANUAL,
                ApplicationSettings.ReviewMode.MANUAL, 5, false);
        }
        public ApplicationSettings.ReviewMode reviewMode(CardApplication.Kind kind) {
            return kind == CardApplication.Kind.EYEBALL ? eyeballReviewMode : qslReviewMode;
        }
    }

    public Mono<View> get(Actor actor, String callsignId) {
        return operations.run(() -> callsigns.requireGrantManager(actor, callsignId)
            .then(Mono.defer(() -> current(callsignId))).map(ApplicationSettingsService::view));
    }

    public Mono<View> save(Actor actor, String callsignId, Edit input) {
        return operations.run(() -> callsigns.requireGrantManager(actor, callsignId).then(Mono.defer(() -> {
            if (input == null || input.version() == null || input.version() < 0) {
                throw InputText.invalid("请先读取申请设置的当前版本");
            }
            if (input.eyeballEnabled() == null || input.qslEnabled() == null) {
                throw InputText.invalid("须明确两类申请是否开放");
            }
            if (input.verifyEmailEnabled() == null) { throw InputText.invalid("须明确是否启用邮箱验证"); }
            if (input.maxEyeballDesigns() == null || input.maxEyeballDesigns() < 1
                || input.maxEyeballDesigns() > Integer.MAX_VALUE) {
                throw InputText.invalid("眼球申请最多卡款种数须为有效正整数");
            }
            if (input.cooldownMinutes() != null && (input.cooldownMinutes() < 0 || input.cooldownMinutes() > 1440)) {
                throw InputText.invalid("申请冷却时间须为 0–1440 分钟的整数");
            }
            return current(callsignId).flatMap(value -> {
                if (input.version() != version(value)) { throw conflict("申请设置已变化，请重新读取"); }
                if (value.getPendingAudit() != null) { throw conflict("申请设置审计待补记，请先完成补记"); }
                var before = value.getSpec();
                var changes = changes(before, input);
                if (input.publicQueryEnabled() != null && queryEnabled(value) != input.publicQueryEnabled()) {
                    changes.add(new AuditEvent.Change("publicQueryEnabled", Boolean.toString(queryEnabled(value)),
                        input.publicQueryEnabled().toString()));
                }
                reviewChanges(changes, value, input);
                if (changes.isEmpty()) { return Mono.just(value); }
                Mono<Void> ready = input.verifyEmailEnabled() && !before.verifyEmailEnabled()
                    ? emailConfiguration.requireReady() : Mono.empty();
                return ready.then(Mono.defer(() -> {
                    Instant at = Instant.now();
                    // An older settings client omitting the new field must not reopen a closed query page.
                    if (input.publicQueryEnabled() != null) { value.setPublicQueryEnabled(input.publicQueryEnabled()); }
                    if (input.eyeballReviewMode() != null) { value.setEyeballReviewMode(input.eyeballReviewMode()); }
                    if (input.qslReviewMode() != null) { value.setQslReviewMode(input.qslReviewMode()); }
                    if (input.cooldownMinutes() != null) { value.setCooldownMinutes(input.cooldownMinutes().intValue()); }
                    if (input.notifyStationOnAutoApproval() != null) { value.setNotifyStationOnAutoApproval(input.notifyStationOnAutoApproval()); }
                    value.setSpec(new ApplicationSettings.Spec(callsignId, input.eyeballEnabled(),
                        input.qslEnabled(), input.maxEyeballDesigns().intValue(), actor.username(), at,
                        input.verifyEmailEnabled()));
                    value.setPendingAudit(new AuditEvent(value.getMetadata().getName() + ":" + UUID.randomUUID(),
                        at, actor.username(), callsignId, "ApplicationSettings", value.getMetadata().getName(),
                        "UPDATE", changes));
                    return operations.write(value.getMetadata().getVersion() == null
                        ? client.create(value) : client.update(value)).flatMap(this::finishAudit);
                }));
            });
        })).map(ApplicationSettingsService::view));
    }

    public Mono<View> retryAudit(Actor actor, String callsignId) {
        return operations.run(() -> callsigns.requireGrantManager(actor, callsignId)
            .then(Mono.defer(() -> current(callsignId))).flatMap(this::finishAudit).map(ApplicationSettingsService::view));
    }

    /** Resolves only an explicit instance; default-link resolution belongs to the site settings. */
    public Mono<OpenInstance> requireOpen(String callsignId, Kind kind) {
        return operations.run(() -> openWithinOperation(callsignId, kind));
    }

    /** The submission use case already holds ApplicationOperations; that queue is not reentrant. */
    Mono<OpenInstance> openWithinOperation(String callsignId, Kind kind) {
        return client.fetch(CallsignInstance.class, callsignId)
            .filter(instance -> instance.getSpec().ready() && !instance.getSpec().blocked()
                && instance.getPendingAudit() == null)
            .switchIfEmpty(Mono.error(unavailable()))
            .flatMap(instance -> current(callsignId).flatMap(settings -> {
                var spec = settings.getSpec();
                boolean enabled = kind == Kind.EYEBALL ? spec.eyeballEnabled() : spec.qslEnabled();
                if (!enabled || settings.getPendingAudit() != null) { return Mono.error(unavailable()); }
                return Mono.just(open(instance, settings));
            }));
    }

    /** A saved new request may finish its acceptance notice after the current policy was changed. */
    Mono<OpenInstance> automaticWithinOperation(String callsignId, CardApplication.Kind kind) {
        return client.fetch(CallsignInstance.class, callsignId)
            .filter(instance -> instance.getSpec().ready() && !instance.getSpec().blocked()
                && instance.getMetadata().getDeletionTimestamp() == null && instance.getPendingAudit() == null)
            .flatMap(instance -> current(callsignId)
                .filter(value -> value.getPendingAudit() == null
                    && value.reviewMode(kind) == ApplicationSettings.ReviewMode.AUTO_APPROVE
                    && (kind == CardApplication.Kind.EYEBALL ? value.getSpec().eyeballEnabled() : value.getSpec().qslEnabled()))
                .map(value -> open(instance, value)));
    }

    private static OpenInstance open(CallsignInstance instance, ApplicationSettings value) {
        return new OpenInstance(instance, value.getSpec().maxEyeballDesigns(), value.getSpec().verifyEmailEnabled(),
            value.reviewMode(CardApplication.Kind.EYEBALL), value.reviewMode(CardApplication.Kind.QSL),
            value.cooldownMinutes(), value.notifyStationOnAutoApproval());
    }

    /** Caller holds ApplicationOperations. Public queries are independent of application switches. */
    public Mono<CallsignInstance> requireQueryOpenWithinOperation(String callsignId) {
        return client.fetch(CallsignInstance.class, callsignId)
            .filter(instance -> instance.getSpec().ready() && !instance.getSpec().blocked()
                && instance.getMetadata().getDeletionTimestamp() == null && instance.getPendingAudit() == null)
            .switchIfEmpty(Mono.error(queryUnavailable()))
            .flatMap(instance -> current(callsignId)
                .filter(value -> callsignId.equals(value.getSpec().callsignId()) && queryEnabled(value)
                    && value.getPendingAudit() == null)
                .switchIfEmpty(Mono.error(queryUnavailable())).map(value -> instance));
    }

    private static boolean queryEnabled(ApplicationSettings value) {
        // Existing settings have no flag; normal instances are open by the confirmed default.
        return !Boolean.FALSE.equals(value.getPublicQueryEnabled());
    }

    private static ResponseStatusException queryUnavailable() {
        return new ResponseStatusException(HttpStatus.NOT_FOUND, "此呼号的公开查询暂不可用");
    }

    private Mono<ApplicationSettings> current(String callsignId) {
        return client.fetch(ApplicationSettings.class, ApplicationSettings.idFor(callsignId))
            .switchIfEmpty(Mono.fromSupplier(() -> {
                var value = new ApplicationSettings();
                value.setMetadata(RequestIdentity.metadata(ApplicationSettings.idFor(callsignId)));
                value.setSpec(new ApplicationSettings.Spec(callsignId, false, false, 2, null, null, false));
                return value;
            }));
    }

    private Mono<ApplicationSettings> finishAudit(ApplicationSettings value) {
        if (value.getPendingAudit() == null) { return Mono.just(value); }
        return audit.append(value.getPendingAudit()).then(Mono.defer(() -> {
            value.setPendingAudit(null);
            return operations.write(client.update(value));
        })).onErrorMap(error -> new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,
            "申请设置已保存但审计待完成；请重新读取并补记，完成前公开入口暂不可用", error));
    }

    private static List<AuditEvent.Change> changes(ApplicationSettings.Spec before, Edit input) {
        var changes = new ArrayList<AuditEvent.Change>();
        if (before.eyeballEnabled() != input.eyeballEnabled()) {
            changes.add(new AuditEvent.Change("eyeballEnabled", Boolean.toString(before.eyeballEnabled()),
                Boolean.toString(input.eyeballEnabled())));
        }
        if (before.qslEnabled() != input.qslEnabled()) {
            changes.add(new AuditEvent.Change("qslEnabled", Boolean.toString(before.qslEnabled()),
                Boolean.toString(input.qslEnabled())));
        }
        if (before.maxEyeballDesigns() != input.maxEyeballDesigns()) {
            changes.add(new AuditEvent.Change("maxEyeballDesigns", Integer.toString(before.maxEyeballDesigns()),
                Long.toString(input.maxEyeballDesigns())));
        }
        if (before.verifyEmailEnabled() != input.verifyEmailEnabled()) {
            changes.add(new AuditEvent.Change("verifyEmailEnabled", Boolean.toString(before.verifyEmailEnabled()),
                Boolean.toString(input.verifyEmailEnabled())));
        }
        return changes;
    }

    private static void reviewChanges(List<AuditEvent.Change> changes, ApplicationSettings value, Edit input) {
        if (input.eyeballReviewMode() != null && input.eyeballReviewMode() != value.reviewMode(CardApplication.Kind.EYEBALL)) {
            changes.add(new AuditEvent.Change("eyeballReviewMode", value.reviewMode(CardApplication.Kind.EYEBALL).name(), input.eyeballReviewMode().name()));
        }
        if (input.qslReviewMode() != null && input.qslReviewMode() != value.reviewMode(CardApplication.Kind.QSL)) {
            changes.add(new AuditEvent.Change("qslReviewMode", value.reviewMode(CardApplication.Kind.QSL).name(), input.qslReviewMode().name()));
        }
        if (input.cooldownMinutes() != null && input.cooldownMinutes() != value.cooldownMinutes()) {
            changes.add(new AuditEvent.Change("cooldownMinutes", Integer.toString(value.cooldownMinutes()), input.cooldownMinutes().toString()));
        }
        if (input.notifyStationOnAutoApproval() != null && input.notifyStationOnAutoApproval() != value.notifyStationOnAutoApproval()) {
            changes.add(new AuditEvent.Change("notifyStationOnAutoApproval", Boolean.toString(value.notifyStationOnAutoApproval()), input.notifyStationOnAutoApproval().toString()));
        }
    }

    private static long version(ApplicationSettings value) {
        return value.getMetadata().getVersion() == null ? 0 : value.getMetadata().getVersion();
    }

    private static View view(ApplicationSettings value) {
        var s = value.getSpec();
        return new View(s.callsignId(), version(value), s.eyeballEnabled(), s.qslEnabled(),
            s.maxEyeballDesigns(), value.getPendingAudit() != null, s.verifyEmailEnabled(), queryEnabled(value),
            value.reviewMode(CardApplication.Kind.EYEBALL), value.reviewMode(CardApplication.Kind.QSL),
            value.cooldownMinutes(), value.notifyStationOnAutoApproval());
    }

    private static ResponseStatusException conflict(String message) {
        return new ResponseStatusException(HttpStatus.CONFLICT, message);
    }

    private static ResponseStatusException unavailable() {
        return new ResponseStatusException(HttpStatus.NOT_FOUND, "此呼号暂未开放这类申请");
    }
}
