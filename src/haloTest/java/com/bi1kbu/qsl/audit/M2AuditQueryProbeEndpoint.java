package com.bi1kbu.qsl.audit;

import com.bi1kbu.qsl.api.ApiModels;
import com.bi1kbu.qsl.api.InputText;
import com.bi1kbu.qsl.callsign.CallsignService;
import com.bi1kbu.qsl.security.AccessControl;
import com.bi1kbu.qsl.security.AccessControl.Actor;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.reactive.function.server.RouterFunction;
import org.springframework.web.reactive.function.server.RouterFunctions;
import org.springframework.web.reactive.function.server.ServerResponse;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;
import run.halo.app.core.extension.endpoint.CustomEndpoint;
import run.halo.app.extension.GroupVersion;
import run.halo.app.extension.ReactiveExtensionClient;

/** Opt-in Halo index/query evidence. Creates isolated test instances and explicitly synthetic historical events. */
@Component
public class M2AuditQueryProbeEndpoint implements CustomEndpoint {
    private static final Duration WAIT = Duration.ofSeconds(45);
    private static final String FROM = "1900-01-01";
    private static final String TO = "1900-02-15";
    private final ReactiveExtensionClient client;
    private final AccessControl access;
    private final CallsignService callsigns;
    private final AuditService audit;
    private final AtomicBoolean running = new AtomicBoolean();
    private volatile Report lastReport;

    public M2AuditQueryProbeEndpoint(ReactiveExtensionClient client, AccessControl access,
                                     CallsignService callsigns, AuditService audit) {
        this.client = client;
        this.access = access;
        this.callsigns = callsigns;
        this.audit = audit;
    }

    @Override
    public GroupVersion groupVersion() {
        return new GroupVersion("console.api.qslauditqueryprobe.halo.run", "v1alpha1");
    }

    @Override
    public RouterFunction<ServerResponse> endpoint() {
        return RouterFunctions.route()
            .POST("/verify", request -> administrator().flatMap(actor -> Mono.defer(() -> {
                String owner = InputText.required(request.queryParam("owner").orElse(null), "owner", 253);
                if (!running.compareAndSet(false, true)) {
                    return Mono.error(new ResponseStatusException(HttpStatus.CONFLICT, "审计查询探针正在运行"));
                }
                return Mono.fromCallable(() -> verify(actor, owner)).subscribeOn(Schedulers.boundedElastic())
                    .doFinally(signal -> running.set(false)).cache().flatMap(M2AuditQueryProbeEndpoint::json);
            })))
            .GET("/result", request -> administrator().flatMap(actor -> lastReport == null
                ? Mono.error(new ResponseStatusException(HttpStatus.NOT_FOUND, "本进程尚无审计查询探针结果"))
                : json(lastReport)))
            .filter((request, next) -> Mono.defer(() -> next.handle(request))
                .onErrorResume(ResponseStatusException.class, error -> ServerResponse.status(error.getStatusCode())
                    .contentType(MediaType.APPLICATION_JSON).header("Cache-Control", "no-store")
                    .bodyValue(new ApiModels.Error(error.getStatusCode().value(), error.getReason()))))
            .build();
    }

    private Mono<Actor> administrator() {
        return access.currentActor().flatMap(actor -> actor.superuser() ? Mono.just(actor)
            : Mono.error(new ResponseStatusException(HttpStatus.FORBIDDEN, "审计查询平台探针仅允许超级管理员")));
    }

    private Report verify(Actor admin, String username) {
        Instant started = Instant.now();
        var owner = await(access.actorFor(username));
        ensure(owner.callsignAdmin() && !owner.superuser(), "owner 须为真实非超管呼号管理员");
        var a = await(callsigns.create(owner, new ApiModels.CreateInstance(UUID.randomUUID().toString(), "BI1KBU")));
        var b = await(callsigns.create(admin, new ApiModels.CreateInstance(UUID.randomUUID().toString(), "BI1KBU")));
        String token = "m205-query-" + UUID.randomUUID();
        var events = List.of(
            event(token + "-outside-before", "1899-12-31T23:59:59Z", owner.username(), a.callsignId(), "Card", token, "CREATE"),
            event(token + "-1", "1900-01-01T00:00:00Z", owner.username(), a.callsignId(), "Card", token, "CREATE"),
            event(token + "-2", "1900-01-02T12:00:00Z", owner.username(), a.callsignId(), "Card", token, "CREATE"),
            event(token + "-3", "1900-01-02T12:00:00Z", owner.username(), a.callsignId(), "Qso", token, "CREATE"),
            event(token + "-4", "1900-01-02T12:00:00Z", admin.username(), b.callsignId(), "Card", token, "CREATE"),
            event(token + "-5", "1900-01-02T12:00:00Z", admin.username(), null, "SharedProfile", token, "MANUAL_UPDATE"),
            event(token + "-6", "1900-02-15T23:59:59Z", owner.username(), a.callsignId(), "Card", token, "CREATE"),
            event(token + "-outside-after", "1900-02-16T00:00:00Z", owner.username(), a.callsignId(), "Card", token, "CREATE"));
        var writer = new AuditWriter(client, new com.bi1kbu.qsl.audit.AuditOperations(new com.bi1kbu.qsl.backup.QslMaintenance()));
        events.forEach(value -> await(writer.append(value)));
        var fixture = new Fixture(FROM, TO, a.callsignId(), b.callsignId(), token, events);
        var checks = new ArrayList<Check>();
        try {
            var site = await(audit.forSite(admin, query(null, null, null, null, token, 1, 100)));
            ensure(site.total() == 6 && site.items().size() == 6, "范围索引未排除UTC边界外事件或遗漏跨度超过31天的事件");
            ensure(site.items().stream().map(AuditEvent::id).toList().equals(List.of(token + "-6", token + "-5",
                token + "-4", token + "-3", token + "-2", token + "-1")), "跨日及同时间事件未按时间和ID倒序");
            checks.add(new Check("real-index-inclusive-range-and-stable-descending-order", true));

            var scoped = await(audit.forInstance(owner, a.callsignId(), query(null, null, null, null, token, 2, 2)));
            ensure(scoped.total() == 4 && scoped.items().stream().map(AuditEvent::id).toList()
                .equals(List.of(token + "-2", token + "-1")), "同日其他实例或公共事件泄露到实例分页/计数");
            checks.add(new Check("same-day-instance-filter-before-page-and-total", true));

            var exact = await(audit.forSite(admin, query(a.callsignId(), owner.username(), "Card", "CREATE", token, 1, 100)));
            ensure(exact.total() == 3 && exact.items().stream().allMatch(value -> "Card".equals(value.resource())),
                "同objectId的不同resource未隔离或准确用户名筛选失效");
            ensure(await(audit.forSite(admin, query(null, null, "SharedProfile", "MANUAL_UPDATE", token, 1, 100))).total() == 1,
                "全站范围遗漏公共事件");
            ensure(await(audit.forInstance(owner, a.callsignId(), query(null, null, "SharedProfile", null, token, 1, 100))).total() == 0,
                "公共事件进入实例范围");
            checks.add(new Check("exact-event-filters-and-public-site-only-events", true));

            var legacy = await(audit.forSite(admin, "1900-01-02", token, 1, 100));
            ensure(legacy.items().stream().map(AuditEvent::id).toList().equals(List.of(token + "-5", token + "-4", token + "-3", token + "-2")),
                "date参数未按实际追加顺序倒序");
            checks.add(new Check("single-date-keeps-append-descending-response", true));

            expectStatus(403, () -> await(audit.forSite(owner, query(null, null, null, null, token, 1, 20))));
            expectStatus(403, () -> await(audit.forInstance(owner, b.callsignId(), query(null, null, null, null, token, 1, 20))));
            ensure(await(audit.forSite(admin, query(null, "missing-" + token, null, null, token, 1, 20))).total() == 0,
                "未知准确用户名不应匹配事件");
            ensure(await(audit.forSite(admin, AuditQuery.of("1800-01-01", "1800-01-01", null, null, null, null, token, 1, 20))).total() == 0,
                "无日文档的范围未返回空结果");
            checks.add(new Check("native-owner-site-and-foreign-denials-and-empty-results", true));
            lastReport = new Report(started, Instant.now(), true, fixture, List.copyOf(checks), null);
            return lastReport;
        } catch (RuntimeException error) {
            lastReport = new Report(started, Instant.now(), false, fixture, List.copyOf(checks),
                error instanceof AssertionFailure ? error.getMessage() : error.getClass().getSimpleName());
            throw new ResponseStatusException(HttpStatus.INTERNAL_SERVER_ERROR, "审计查询探针失败，请读取/result", error);
        }
    }

    private static AuditQuery query(String scope, String actor, String resource, String action, String objectId, int page, int size) {
        return AuditQuery.of(FROM, TO, scope, actor, resource, action, objectId, page, size);
    }

    private static AuditEvent event(String id, String time, String actor, String scope, String resource, String objectId, String action) {
        return new AuditEvent(id, Instant.parse(time), actor, scope, resource, objectId, action, List.of());
    }

    private static void expectStatus(int expected, Runnable work) {
        try { work.run(); }
        catch (ResponseStatusException error) {
            ensure(error.getStatusCode().value() == expected, "拒绝状态不符，应为" + expected);
            return;
        }
        throw new AssertionFailure("预期拒绝没有发生，应为" + expected);
    }

    private static void ensure(boolean value, String message) { if (!value) { throw new AssertionFailure(message); } }
    private static <T> T await(Mono<T> value) { return value.block(WAIT); }
    private static Mono<ServerResponse> json(Object value) {
        return ServerResponse.ok().contentType(MediaType.APPLICATION_JSON).header("Cache-Control", "no-store").bodyValue(value);
    }

    public record Fixture(String from, String to, String callsignId, String otherCallsignId, String objectId, List<AuditEvent> events) { }
    public record Check(String label, boolean passed) { }
    public record Report(Instant startedAt, Instant finishedAt, boolean passed, Fixture fixture, List<Check> checks, String failure) { }
    private static final class AssertionFailure extends RuntimeException {
        private AssertionFailure(String message) { super(message); }
    }
}
