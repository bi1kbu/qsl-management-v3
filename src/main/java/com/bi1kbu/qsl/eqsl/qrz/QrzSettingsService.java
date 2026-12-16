package com.bi1kbu.qsl.eqsl.qrz;

import static com.bi1kbu.qsl.eqsl.qrz.QrzSettingsModels.Method.WEB;
import static com.bi1kbu.qsl.eqsl.qrz.QrzSettingsModels.Method.XML;

import com.bi1kbu.qsl.api.InputText;
import com.bi1kbu.qsl.api.RequestIdentity;
import com.bi1kbu.qsl.audit.AuditEvent;
import com.bi1kbu.qsl.audit.AuditWriter;
import com.bi1kbu.qsl.eqsl.EqslOperations;
import com.bi1kbu.qsl.qso.CallsignSubject;
import com.bi1kbu.qsl.security.AccessControl;
import com.bi1kbu.qsl.security.AccessControl.Actor;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import run.halo.app.core.extension.User;
import run.halo.app.extension.ReactiveExtensionClient;

@Component
public class QrzSettingsService {
    static final String SITE_SCOPE = "site";
    static final long DEFAULT_BATCH_INTERVAL_SECONDS = 5;
    private static final long MAX_BATCH_INTERVAL_SECONDS = Integer.MAX_VALUE / 1000;
    private final ReactiveExtensionClient client;
    private final AccessControl access;
    private final EqslOperations operations;
    private final AuditWriter audit;
    private final QrzCredentials credentials;
    private final QrzXmlClient xml;
    private final QrzWebClient web;
    private final QrzWebLogin login;

    public QrzSettingsService(ReactiveExtensionClient client, AccessControl access, EqslOperations operations,
                              AuditWriter audit, QrzCredentials credentials, QrzXmlClient xml, QrzWebClient web,
                              QrzWebLogin login) {
        this.client = client;
        this.access = access;
        this.operations = operations;
        this.audit = audit;
        this.credentials = credentials;
        this.xml = xml;
        this.web = web;
        this.login = login;
    }

    public Mono<QrzSettingsModels.View> get(Actor actor) {
        return operations.run(() -> superuser(actor).then(Mono.defer(this::site)).flatMap(this::siteView));
    }

    public Mono<QrzSettingsModels.View> update(Actor actor, QrzSettingsModels.Update input) {
        return operations.run(() -> superuser(actor).then(Mono.defer(this::site)).flatMap(value -> {
            if (input == null || input.method() == null || input.xml() == null || input.xml().action() == null) {
                throw InputText.invalid("须选择全站读取方式和 XML 凭据操作");
            }
            version(value, input.version(), input.businessRevision());
            var before = value.getSpec();
            var change = input.xml();
            if (change.action() == QrzSettingsModels.Action.REPLACE) {
                QrzCredentials.validateXml(change.username(), change.password());
            } else if (change.username() != null || change.password() != null) {
                throw InputText.invalid("仅替换 XML 凭据时可提交用户名和密码");
            }
            Mono<String> reference = switch (change.action()) {
                case KEEP -> Mono.just(Objects.toString(before.xmlCredentialRef(), ""));
                case CLEAR -> Mono.just("");
                case REPLACE -> credentials.create(SITE_SCOPE, XML, change.username(), change.password());
            };
            return reference.flatMap(ref -> save(value, actor, input.method(), nullable(ref), null,
                change.action().name())).flatMap(this::siteView);
        }));
    }

    public Mono<QrzSettingsModels.View> retryAudit(Actor actor) {
        return operations.run(() -> superuser(actor).then(Mono.defer(this::site))
            .flatMap(this::completePending).flatMap(this::siteView));
    }

    public Mono<QrzSettingsModels.WebView> webSession(Actor actor) {
        return operations.run(() -> personalScope(actor).flatMap(this::settings)
            .flatMap(value -> site().flatMap(site -> webView(site, value))));
    }

    public Mono<QrzSettingsModels.WebView> updateWebSession(Actor actor, QrzSettingsModels.WebUpdate input) {
        if (input != null && input.action() == QrzSettingsModels.WebAction.BATCH_INTERVAL) {
            return operations.run(() -> personalScope(actor).flatMap(this::settings).flatMap(current -> {
                validateWeb(input);
                version(current, input.version(), input.businessRevision());
                return site().flatMap(site -> saveBatchInterval(current, actor, input.batchIntervalSeconds())
                    .flatMap(saved -> webView(site, saved)));
            }));
        }
        return operations.run(() -> personalScope(actor).flatMap(scope -> settings(scope).map(value -> {
                validateWeb(input);
                version(value, input.version(), input.businessRevision());
                return scope;
            }))).flatMap(scope -> {
                // A login handshake waits on QRZ outside the business mutation gate.
                Mono<String> cookie = switch (input.action()) {
                    case COOKIE -> Mono.just(input.cookie());
                    case LOGIN -> login.cookie(input.username(), input.password());
                    case CLEAR -> Mono.just("");
                    case BATCH_INTERVAL -> throw new IllegalStateException("Batch interval updates do not read credentials");
                };
                return cookie.flatMap(value -> operations.run(() -> personalScope(actor).flatMap(currentScope -> {
                    if (!scope.equals(currentScope)) { throw conflict("当前账户已变化，请重新登录"); }
                    return site().flatMap(site -> settings(scope).flatMap(current -> {
                        version(current, input.version(), input.businessRevision());
                        Mono<String> ref = value.isEmpty() ? Mono.just("") : credentials.create(scope, WEB, null, value);
                        return ref.flatMap(savedRef -> save(current, actor, WEB, null, nullable(savedRef),
                            input.action() == QrzSettingsModels.WebAction.CLEAR ? "CLEAR" : "REPLACE"))
                            .flatMap(saved -> webView(site, saved));
                    }));
                })));
            });
    }

    public Mono<QrzSettingsModels.WebView> retryWebAudit(Actor actor) {
        return operations.run(() -> personalScope(actor).flatMap(this::settings)
            .flatMap(this::completePending).flatMap(value -> site().flatMap(site -> webView(site, value))));
    }

    public Mono<QrzSettingsModels.QueryResult> lookup(Actor actor, QrzSettingsModels.Query input) {
        return operations.run(() -> lookupScope(actor, input)).flatMap(request -> {
            var result = request.method() == XML ? xml.lookup(request.callsign(), request.credential())
                : web.lookup(request.callsign(), request.credential());
            return result.flatMap(found -> operations.run(() -> lookupScope(actor, input).flatMap(current -> {
                if (current.method() != request.method() || !current.owner().equals(request.owner())
                    || !Objects.equals(current.siteRevision(), request.siteRevision())
                    || !Objects.equals(current.credential().reference, request.credential().reference)) {
                    throw conflict("查询期间 QRZ 设置已变化，请重新查询");
                }
                var event = new AuditEvent("qrz-lookup:" + UUID.randomUUID(), Instant.now(), actor.username(), null,
                    "QrzSettings", name(request.owner()), "LOOKUP_PROFILE", List.of(
                        new AuditEvent.Change("callsign", null, request.callsign()),
                        new AuditEvent.Change("method", null, request.method().name()),
                        new AuditEvent.Change("candidateCount", null, Integer.toString(found.candidates().candidates().size()))));
                return audit.append(event).thenReturn(new QrzSettingsModels.QueryResult(
                    request.callsign(), request.method(), found.candidates(), found.profile()));
            })));
        });
    }

    public static boolean webSessionExpired(Throwable error) {
        return error instanceof QrzHttp.WebSessionExpired;
    }

    private Mono<Lookup> lookupScope(Actor actor, QrzSettingsModels.Query input) {
        return operator(actor).then(Mono.defer(this::site)).flatMap(site -> {
            if (input == null) { throw InputText.invalid("须提供查询呼号"); }
            String call = CallsignSubject.resolve(CallsignSubject.query(input.callsign()), null);
            if (pending(site)) { throw conflict("全站 QRZ 设置尚有待办，请联系超管处理"); }
            var method = site.getSpec().method();
            var owner = method == XML ? Mono.just(site) : personalScope(actor).flatMap(this::settings);
            return owner.flatMap(settings -> {
                if (pending(settings)) { throw conflict("个人 QRZ 会话尚有待办，请先补记"); }
                String scope = settings.getSpec().scope();
                String ref = method == XML ? settings.getSpec().xmlCredentialRef() : settings.getSpec().webCredentialRef();
                return credentials.find(scope, method, ref)
                    .switchIfEmpty(Mono.error(conflict(method == XML
                        ? "全站 XML 凭据尚未配置，请联系超管" : "请先在呼号档案配置自己的 QRZ 网页会话")))
                    .map(secret -> new Lookup(call, scope, site.getBusinessRevision(), method, secret));
            });
        });
    }

    private Mono<QrzSettings> site() { return settings(SITE_SCOPE); }

    private Mono<QrzSettings> settings(String scope) {
        return client.fetch(QrzSettings.class, name(scope)).map(value -> {
            var spec = value.getSpec();
            if (spec == null || !scope.equals(spec.scope()) || spec.method() == null
                || value.getMetadata().getDeletionTimestamp() != null
                || SITE_SCOPE.equals(scope) && (spec.webCredentialRef() != null || spec.batchIntervalSeconds() != null)
                || spec.batchIntervalSeconds() != null && !validBatchInterval(spec.batchIntervalSeconds())
                || !SITE_SCOPE.equals(scope) && (spec.method() != WEB || spec.xmlCredentialRef() != null)) {
                throw QrzHttp.failure(HttpStatus.SERVICE_UNAVAILABLE, "QRZ 配置归属或内容无效");
            }
            return value;
        }).switchIfEmpty(Mono.fromSupplier(() -> {
            var value = new QrzSettings();
            value.setMetadata(RequestIdentity.metadata(name(scope)));
            value.setSpec(new QrzSettings.Spec(scope, WEB, null, null, null, null, null));
            return value;
        }));
    }

    private Mono<QrzSettings> save(QrzSettings value, Actor actor, QrzSettingsModels.Method method,
                                   String xmlRef, String webRef, String credentialChange) {
        var before = value.getSpec();
        var retired = new ArrayList<String>();
        if (before.xmlCredentialRef() != null && !before.xmlCredentialRef().equals(xmlRef)) {
            retired.add(before.xmlCredentialRef());
        }
        if (before.webCredentialRef() != null && !before.webCredentialRef().equals(webRef)) {
            retired.add(before.webCredentialRef());
        }
        if (value.getMetadata().getVersion() != null && before.method() == method
            && Objects.equals(before.xmlCredentialRef(), xmlRef) && Objects.equals(before.webCredentialRef(), webRef)) {
            return Mono.just(value);
        }
        Instant now = Instant.now();
        value.setSpec(new QrzSettings.Spec(before.scope(), method, xmlRef, webRef, actor.username(), now,
            before.batchIntervalSeconds()));
        value.setBusinessRevision(UUID.randomUUID().toString());
        value.setRetiredCredentialRefs(retired);
        return writeUpdate(value, actor, now, List.of(
                new AuditEvent.Change("method", before.method().name(), method.name()),
                new AuditEvent.Change("credential", null, credentialChange)))
            .doOnNext(saved -> {
                if (!Objects.equals(before.xmlCredentialRef(), xmlRef)) { xml.forget(before.xmlCredentialRef()); }
            }).flatMap(this::completePending);
    }

    private Mono<QrzSettings> saveBatchInterval(QrzSettings value, Actor actor, long seconds) {
        var before = value.getSpec();
        long previous = batchInterval(before);
        if (previous == seconds) { return Mono.just(value); }
        Instant now = Instant.now();
        value.setSpec(new QrzSettings.Spec(before.scope(), WEB, null, before.webCredentialRef(),
            actor.username(), now, seconds));
        // The session revision identifies the same cookie for expiration tracking. Halo's version still advances.
        return writeUpdate(value, actor, now, List.of(new AuditEvent.Change("batchIntervalSeconds",
            Long.toString(previous), Long.toString(seconds)))).flatMap(this::completePending);
    }

    private Mono<QrzSettings> writeUpdate(QrzSettings value, Actor actor, Instant now, List<AuditEvent.Change> changes) {
        String resource = value.getMetadata().getName();
        value.setPendingAudit(new AuditEvent(resource + ":update:" + UUID.randomUUID(), now, actor.username(),
            null, "QrzSettings", resource, "UPDATE", changes));
        return operations.write(value.getMetadata().getVersion() == null ? client.create(value) : client.update(value));
    }

    private static long batchInterval(QrzSettings.Spec spec) {
        return spec.batchIntervalSeconds() == null ? DEFAULT_BATCH_INTERVAL_SECONDS : spec.batchIntervalSeconds();
    }

    private static boolean validBatchInterval(long seconds) {
        return seconds >= 0 && seconds <= MAX_BATCH_INTERVAL_SECONDS;
    }

    private Mono<QrzSettings> completePending(QrzSettings value) {
        if (!pending(value)) { return Mono.just(value); }
        Mono<Void> append = value.getPendingAudit() == null ? Mono.empty() : audit.append(value.getPendingAudit());
        return append.thenMany(Flux.fromIterable(value.getRetiredCredentialRefs())).concatMap(ref -> {
            if (ref.equals(value.getSpec().xmlCredentialRef()) || ref.equals(value.getSpec().webCredentialRef())) {
                return Mono.error(new IllegalStateException("An active QRZ credential cannot be retired"));
            }
            return credentials.delete(value.getSpec().scope(), ref);
        }).then(Mono.defer(() -> {
            value.setPendingAudit(null);
            value.setRetiredCredentialRefs(List.of());
            return operations.write(client.update(value));
        })).onErrorMap(error -> QrzHttp.failure(HttpStatus.SERVICE_UNAVAILABLE,
            "QRZ 设置已保存，审计或旧凭据清理待完成，请重新读取后补记"));
    }

    private Mono<QrzSettingsModels.View> siteView(QrzSettings value) {
        var spec = value.getSpec();
        return credentials.find(SITE_SCOPE, XML, spec.xmlCredentialRef()).map(secret -> secret.username)
            .defaultIfEmpty("").map(username -> new QrzSettingsModels.View(value.getMetadata().getVersion(),
                value.getBusinessRevision(), spec.method(), !username.isEmpty(), nullable(username),
                spec.updatedBy(), spec.updatedAt(), pending(value)));
    }

    private Mono<QrzSettingsModels.WebView> webView(QrzSettings site, QrzSettings own) {
        return credentials.find(own.getSpec().scope(), WEB, own.getSpec().webCredentialRef()).hasElement()
            .map(configured -> new QrzSettingsModels.WebView(own.getMetadata().getVersion(), own.getBusinessRevision(),
                site.getSpec().method(), configured, site.getSpec().xmlCredentialRef() != null && !pending(site),
                own.getSpec().updatedAt(), pending(own), batchInterval(own.getSpec())));
    }

    private Mono<Actor> operator(Actor actor) {
        return access.actorFor(actor.username()).filter(Actor::operator)
            .switchIfEmpty(Mono.error(QrzHttp.failure(HttpStatus.FORBIDDEN, "需要操作员权限")));
    }

    private Mono<Actor> superuser(Actor actor) {
        return access.actorFor(actor.username()).filter(Actor::superuser)
            .switchIfEmpty(Mono.error(QrzHttp.failure(HttpStatus.FORBIDDEN, "需要站点超级管理员权限")));
    }

    private Mono<String> personalScope(Actor actor) {
        return operator(actor).then(Mono.defer(() -> client.fetch(User.class, actor.username())))
            .filter(user -> user.getMetadata().getDeletionTimestamp() == null && user.getSpec() != null
                && !Boolean.TRUE.equals(user.getSpec().getDisabled()) && user.getMetadata().getCreationTimestamp() != null)
            .map(user -> "account-" + RequestIdentity.digest(user.getMetadata().getName(),
                user.getMetadata().getCreationTimestamp().toString()))
            .switchIfEmpty(Mono.error(QrzHttp.failure(HttpStatus.FORBIDDEN, "无法确认当前账户身份")));
    }

    private static void validateWeb(QrzSettingsModels.WebUpdate input) {
        if (input == null || input.action() == null) { throw InputText.invalid("须选择网页会话操作"); }
        if (input.batchIntervalSeconds() != null && input.action() != QrzSettingsModels.WebAction.BATCH_INTERVAL) {
            throw InputText.invalid("请单独保存批量建档查询间隔");
        }
        switch (input.action()) {
            case BATCH_INTERVAL -> {
                if (input.batchIntervalSeconds() == null || !validBatchInterval(input.batchIntervalSeconds())) {
                    throw InputText.invalid("批量建档查询间隔须为 0 至 " + MAX_BATCH_INTERVAL_SECONDS + " 秒的整数");
                }
                if (input.cookie() != null || input.username() != null || input.password() != null) {
                    throw InputText.invalid("保存查询间隔时无需提交凭据");
                }
            }
            case COOKIE -> {
                if (input.username() != null || input.password() != null) {
                    throw InputText.invalid("直接填入 Cookie 时请勿提交登录账号");
                }
                QrzCredentials.validateCookie(input.cookie());
            }
            case LOGIN -> {
                if (input.cookie() != null) { throw InputText.invalid("账号登录时请勿同时填入 Cookie"); }
                QrzCredentials.validateXml(input.username(), input.password());
            }
            case CLEAR -> {
                if (input.cookie() != null || input.username() != null || input.password() != null) {
                    throw InputText.invalid("清除会话时无需提交凭据");
                }
            }
        }
    }

    private static void version(QrzSettings value, Long version, String revision) {
        if (version != null && version < 0) { throw InputText.invalid("QRZ 设置版本无效"); }
        if (!Objects.equals(value.getMetadata().getVersion(), version) || !Objects.equals(value.getBusinessRevision(), revision)) {
            throw conflict("QRZ 设置已改变，请重新读取后编辑");
        }
        if (pending(value)) { throw conflict("QRZ 设置尚有审计或凭据清理待办，请先补记"); }
    }

    static String name(String scope) { return "qrz-" + RequestIdentity.digest(scope).substring(0, 48); }
    private static String nullable(String value) { return value.isEmpty() ? null : value; }
    private static boolean pending(QrzSettings value) {
        return value.getPendingAudit() != null || !value.getRetiredCredentialRefs().isEmpty();
    }
    private static ResponseStatusException conflict(String message) { return QrzHttp.failure(HttpStatus.CONFLICT, message); }

    private record Lookup(String callsign, String owner, String siteRevision, QrzSettingsModels.Method method,
                          QrzCredentials.Credential credential) { }
}
