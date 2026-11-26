package com.bi1kbu.qsl.eqsl.qrz;

import com.bi1kbu.qsl.api.InputText;
import com.bi1kbu.qsl.api.RequestIdentity;
import com.bi1kbu.qsl.audit.AuditEvent;
import com.bi1kbu.qsl.audit.AuditWriter;
import com.bi1kbu.qsl.callsign.CallsignService;
import com.bi1kbu.qsl.callsign.PermissionNode;
import com.bi1kbu.qsl.eqsl.EqslOperations;
import com.bi1kbu.qsl.security.AccessControl.Actor;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import run.halo.app.extension.ReactiveExtensionClient;

@Component
public class QrzSettingsService {
    private final ReactiveExtensionClient client;
    private final CallsignService callsigns;
    private final EqslOperations operations;
    private final AuditWriter audit;
    private final QrzCredentials credentials;
    private final QrzXmlClient xml;
    private final QrzWebClient web;

    public QrzSettingsService(ReactiveExtensionClient client, CallsignService callsigns, EqslOperations operations,
                              AuditWriter audit, QrzCredentials credentials, QrzXmlClient xml, QrzWebClient web) {
        this.client = client; this.callsigns = callsigns; this.operations = operations; this.audit = audit;
        this.credentials = credentials; this.xml = xml; this.web = web;
    }

    public Mono<QrzSettingsModels.View> get(Actor actor, String scope) {
        return operations.run(() -> callsigns.requireOperation(actor, scope, PermissionNode.P03)
            .then(settings(scope)).flatMap(this::view));
    }

    public Mono<QrzSettingsModels.View> update(Actor actor, String scope, QrzSettingsModels.Update input) {
        return operations.run(() -> callsigns.requireManagement(actor, scope, PermissionNode.P03)
            .then(settings(scope)).flatMap(settings -> {
                validate(input);
                requireVersion(settings, input);
                if (pending(settings)) { throw conflict("QRZ配置尚有审计或凭据清理待完成，请先补记"); }
                var before = settings.getSpec();
                boolean changeXml = input.xml().action() != QrzSettingsModels.Action.KEEP;
                boolean changeWeb = input.web().action() != QrzSettingsModels.Action.KEEP;
                if (settings.getMetadata().getVersion() != null && !changeXml && !changeWeb
                    && before.method() == input.method()) { return view(settings); }
                return reference(scope, QrzSettingsModels.Method.XML, input.xml().action(), before.xmlCredentialRef(),
                    input.xml().username(), input.xml().password()).flatMap(xmlRef ->
                    reference(scope, QrzSettingsModels.Method.WEB, input.web().action(), before.webCredentialRef(),
                        null, input.web().cookie()).flatMap(webRef -> {
                        Instant now = Instant.now();
                        var retired = new ArrayList<String>();
                        retire(retired, before.xmlCredentialRef(), xmlRef);
                        retire(retired, before.webCredentialRef(), webRef);
                        settings.setRetiredCredentialRefs(retired);
                        settings.setSpec(new QrzSettings.Spec(scope, input.method(), nullable(xmlRef), nullable(webRef),
                            actor.username(), now));
                        settings.setBusinessRevision(UUID.randomUUID().toString());
                        settings.setPendingAudit(new AuditEvent(settings.getMetadata().getName() + ":update:" + UUID.randomUUID(),
                            now, actor.username(), scope, "QrzSettings", settings.getMetadata().getName(), "UPDATE",
                            changes(before, input)));
                        return callsigns.requireManagement(actor, scope, PermissionNode.P03)
                            .then(write(settings.getMetadata().getVersion() == null
                                ? client.create(settings) : client.update(settings)))
                            .doOnNext(saved -> {
                                if (!Objects.equals(before.xmlCredentialRef(), saved.getSpec().xmlCredentialRef())) {
                                    xml.forget(before.xmlCredentialRef());
                                }
                            }).flatMap(this::completePending).flatMap(this::view);
                    }));
            }));
    }

    public Mono<QrzSettingsModels.View> retryAudit(Actor actor, String scope) {
        return operations.run(() -> callsigns.requireManagement(actor, scope, PermissionNode.P03)
            .then(settings(scope)).flatMap(this::completePending).flatMap(this::view));
    }

    public Mono<QrzSettingsModels.QueryResult> lookup(Actor actor, String scope, QrzSettingsModels.Query input) {
        return operations.run(() -> callsigns.requireOperation(actor, scope, PermissionNode.P03)
            .then(settings(scope)).flatMap(settings -> {
                if (input == null) { throw InputText.invalid("须提供查询呼号"); }
                String call = InputText.required(input.callsign(), "查询呼号", 32).toUpperCase(Locale.ROOT);
                if (!call.matches("[A-Z0-9]+(?:/[A-Z0-9]+)*") || !call.matches(".*[A-Z].*")
                    || !call.matches(".*[0-9].*")) { throw InputText.invalid("查询呼号须包含字母和数字，仅允许字母、数字及分隔斜杠"); }
                if (pending(settings)) { throw conflict("QRZ配置尚有审计或凭据清理待完成，请先补记"); }
                var spec = settings.getSpec();
                String ref = spec.method() == QrzSettingsModels.Method.XML ? spec.xmlCredentialRef() : spec.webCredentialRef();
                Mono<QrzCredentials.Credential> selected = spec.method() == QrzSettingsModels.Method.WEB && ref == null
                    ? Mono.just(new QrzCredentials.Credential(null, null, null))
                    : credentials.find(scope, spec.method(), ref);
                return selected
                    .switchIfEmpty(Mono.error(new ResponseStatusException(HttpStatus.CONFLICT,
                        "当前QRZ读取方式尚未配置凭据，请联系管理人员或人工填写邮箱")))
                    .map(secret -> new Lookup(call, settings.getBusinessRevision(), spec.method(), secret));
            }))
            // Network latency must not hold the electronic-card mutation queue.
            .flatMap(request -> (request.method == QrzSettingsModels.Method.XML
                ? xml.lookup(request.callsign, request.credential) : web.lookup(request.callsign, request.credential))
                .flatMap(candidates -> operations.run(() -> callsigns.requireOperation(actor, scope, PermissionNode.P03)
                    .then(settings(scope)).flatMap(current -> {
                        String active = current.getSpec().method() == QrzSettingsModels.Method.XML
                            ? current.getSpec().xmlCredentialRef() : current.getSpec().webCredentialRef();
                        if (pending(current) || current.getSpec().method() != request.method
                            || !Objects.equals(current.getBusinessRevision(), request.revision)
                            || !Objects.equals(active, request.credential.reference)) {
                            throw conflict("查询期间QRZ配置已改变，请重新查询");
                        }
                        var event = new AuditEvent("qrz-lookup:" + UUID.randomUUID(), Instant.now(), actor.username(), scope,
                            "QrzSettings", current.getMetadata().getName(), "LOOKUP_EMAIL", List.of(
                                new AuditEvent.Change("callsign", null, request.callsign),
                                new AuditEvent.Change("method", null, request.method.name()),
                                new AuditEvent.Change("candidateCount", null, Integer.toString(candidates.candidates().size()))));
                        return audit.append(event).thenReturn(new QrzSettingsModels.QueryResult(request.callsign,
                            request.method, candidates));
                    }))));
    }

    private Mono<QrzSettings> settings(String scope) {
        String id = name(scope);
        return client.fetch(QrzSettings.class, id).map(settings -> {
            if (settings.getSpec() == null || !scope.equals(settings.getSpec().callsignId())
                || settings.getSpec().method() == null || settings.getMetadata().getDeletionTimestamp() != null) {
                throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "QRZ配置归属或内容无效，请核对存储");
            }
            return settings;
        }).switchIfEmpty(Mono.fromSupplier(() -> {
            var settings = new QrzSettings();
            settings.setMetadata(RequestIdentity.metadata(id));
            settings.setSpec(new QrzSettings.Spec(scope, QrzSettingsModels.Method.XML, null, null, null, null));
            return settings;
        }));
    }

    private Mono<QrzSettingsModels.View> view(QrzSettings settings) {
        var s = settings.getSpec();
        return credentials.find(s.callsignId(), QrzSettingsModels.Method.XML, s.xmlCredentialRef())
            .map(credential -> credential.username).defaultIfEmpty("").flatMap(username ->
                credentials.find(s.callsignId(), QrzSettingsModels.Method.WEB, s.webCredentialRef()).hasElement()
                    .map(webConfigured -> new QrzSettingsModels.View(s.callsignId(), settings.getMetadata().getVersion(),
                        settings.getBusinessRevision(), s.method(), !username.isEmpty(), nullable(username), webConfigured,
                        s.updatedBy(), s.updatedAt(), pending(settings))));
    }

    private Mono<String> reference(String scope, QrzSettingsModels.Method method, QrzSettingsModels.Action action,
                                    String old, String username, String value) {
        return switch (action) {
            case KEEP -> Mono.just(old == null ? "" : old);
            case CLEAR -> Mono.just("");
            case REPLACE -> credentials.create(scope, method, username, value);
        };
    }

    private Mono<QrzSettings> completePending(QrzSettings settings) {
        if (!pending(settings)) { return Mono.just(settings); }
        Mono<Void> append = settings.getPendingAudit() == null ? Mono.empty() : audit.append(settings.getPendingAudit());
        return append.thenMany(Flux.fromIterable(settings.getRetiredCredentialRefs()))
            .concatMap(reference -> {
                if (reference.equals(settings.getSpec().xmlCredentialRef()) || reference.equals(settings.getSpec().webCredentialRef())) {
                    return Mono.error(new IllegalStateException("An active QRZ credential cannot be retired"));
                }
                return credentials.delete(settings.getSpec().callsignId(), reference);
            }).then(Mono.defer(() -> {
                settings.setPendingAudit(null);
                settings.setRetiredCredentialRefs(List.of());
                return write(client.update(settings));
            })).onErrorMap(error -> new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,
                "QRZ配置已保存，审计或旧凭据清理待完成；请重新读取并补记，勿重复替换凭据"));
    }

    private Mono<QrzSettings> write(Mono<QrzSettings> write) {
        return operations.write(write).onErrorMap(ResponseStatusException.class,
            error -> new ResponseStatusException(error.getStatusCode(), error.getReason()));
    }

    static String name(String scope) { return "qrz-" + RequestIdentity.digest(scope).substring(0, 48); }
    private static String nullable(String value) { return value.isEmpty() ? null : value; }
    private static boolean pending(QrzSettings settings) {
        return settings.getPendingAudit() != null || !settings.getRetiredCredentialRefs().isEmpty();
    }
    private static void retire(List<String> retired, String old, String next) {
        if (old != null && !old.equals(next)) { retired.add(old); }
    }
    private static void requireVersion(QrzSettings settings, QrzSettingsModels.Update input) {
        if (!Objects.equals(settings.getMetadata().getVersion(), input.version())
            || !Objects.equals(settings.getBusinessRevision(), input.businessRevision())) {
            throw conflict("QRZ配置已改变，请重新读取后编辑");
        }
    }
    private static void validate(QrzSettingsModels.Update input) {
        if (input == null || input.method() == null || input.xml() == null || input.xml().action() == null
            || input.web() == null || input.web().action() == null || input.version() != null && input.version() < 0) {
            throw InputText.invalid("须提供读取方式及两套凭据的保留、替换或清除操作");
        }
        if (input.xml().action() == QrzSettingsModels.Action.REPLACE) {
            QrzCredentials.validateXml(input.xml().username(), input.xml().password());
        } else if (input.xml().username() != null || input.xml().password() != null) {
            throw InputText.invalid("仅替换XML凭据时可提交登录名和密码");
        }
        if (input.web().action() == QrzSettingsModels.Action.REPLACE) { QrzCredentials.validateCookie(input.web().cookie()); }
        else if (input.web().cookie() != null) { throw InputText.invalid("仅替换网页凭据时可提交Cookie"); }
    }
    private static List<AuditEvent.Change> changes(QrzSettings.Spec before, QrzSettingsModels.Update input) {
        var changes = new ArrayList<AuditEvent.Change>();
        if (before.method() != input.method()) { changes.add(new AuditEvent.Change("method", before.method().name(), input.method().name())); }
        if (input.xml().action() != QrzSettingsModels.Action.KEEP) {
            changes.add(new AuditEvent.Change("xmlCredential", null, input.xml().action().name()));
        }
        if (input.web().action() != QrzSettingsModels.Action.KEEP) {
            changes.add(new AuditEvent.Change("webCredential", null, input.web().action().name()));
        }
        if (changes.isEmpty()) { changes.add(new AuditEvent.Change("method", null, input.method().name())); }
        return changes;
    }
    private static ResponseStatusException conflict(String message) { return new ResponseStatusException(HttpStatus.CONFLICT, message); }
    private static final class Lookup {
        final String callsign;
        final String revision;
        final QrzSettingsModels.Method method;
        final QrzCredentials.Credential credential;
        Lookup(String callsign, String revision, QrzSettingsModels.Method method, QrzCredentials.Credential credential) {
            this.callsign = callsign; this.revision = revision; this.method = method; this.credential = credential;
        }
    }
}
