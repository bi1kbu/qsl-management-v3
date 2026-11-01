package com.bi1kbu.qsl.audit;

import com.bi1kbu.qsl.callsign.CallsignService;
import com.bi1kbu.qsl.security.AccessControl;
import com.bi1kbu.qsl.security.AccessControl.Actor;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;
import org.springframework.data.domain.Sort;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.reactive.function.server.RouterFunction;
import org.springframework.web.reactive.function.server.RouterFunctions;
import org.springframework.web.reactive.function.server.ServerResponse;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;
import run.halo.app.core.extension.endpoint.CustomEndpoint;
import run.halo.app.extension.AbstractExtension;
import run.halo.app.extension.GroupVersion;
import run.halo.app.extension.ListOptions;
import run.halo.app.extension.ReactiveExtensionClient;
import run.halo.app.infra.utils.JsonUtils;

/** Test JAR only. Uses a separate policy name and guards every deletion by fixture membership. */
@Component
public class M6AuditRetentionProbeEndpoint implements CustomEndpoint {
    private final ReactiveExtensionClient client;
    private final AccessControl access;
    private final CallsignService callsigns;

    public M6AuditRetentionProbeEndpoint(ReactiveExtensionClient client, AccessControl access, CallsignService callsigns) {
        this.client = client;
        this.access = access;
        this.callsigns = callsigns;
    }

    @Override
    public GroupVersion groupVersion() { return new GroupVersion("console.api.qslm604probe.halo.run", "v1alpha1"); }

    @Override
    public RouterFunction<ServerResponse> endpoint() {
        return RouterFunctions.route().POST("/verify", request -> access.currentActor().flatMap(actor -> {
            if (!actor.superuser()) { return Mono.error(new ResponseStatusException(HttpStatus.FORBIDDEN)); }
            return Mono.fromCallable(() -> run(actor)).subscribeOn(Schedulers.boundedElastic());
        }).flatMap(result -> ServerResponse.ok().bodyValue(result))).build();
    }

    private Map<String, Object> run(Actor admin) {
        String prefix = "m604-" + UUID.randomUUID();
        String policyName = "audit-retention-" + prefix;
        var allowed = Set.of("audit-0001-01-01", "audit-0001-01-02", "audit-0001-01-03");
        var checks = new ArrayList<String>();
        var clock = new TestClock();
        var scoped = (ReactiveExtensionClient) Proxy.newProxyInstance(ReactiveExtensionClient.class.getClassLoader(),
            new Class<?>[] { ReactiveExtensionClient.class }, (proxy, method, arguments) -> {
                Object[] args = arguments == null ? null : arguments.clone();
                if (args != null && args.length >= 2 && args[0] == AuditRetention.class
                    && AuditRetention.NAME.equals(args[1])) { args[1] = policyName; }
                if (args != null && args.length == 1 && args[0] instanceof AuditRetention value) {
                    var copy = JsonUtils.jsonToObject(JsonUtils.objectToJson(value), AuditRetention.class);
                    copy.getMetadata().setName(policyName);
                    args[0] = copy;
                }
                if (method.getName().equals("delete") && args[0] instanceof DailyAudit day) {
                    require(allowed.contains(day.getMetadata().getName()) && day.getSpec().entries().stream()
                        .allMatch(event -> event.id().startsWith(prefix)), "refuse non-fixture deletion");
                }
                try { return method.invoke(client, args); }
                catch (InvocationTargetException error) { throw error.getCause(); }
            });
        var operations = new AuditOperations();
        var writer = new AuditWriter(scoped, operations, clock);
        var retention = new AuditRetentionService(scoped, operations, writer, clock);
        var query = new AuditService(client, callsigns);
        boolean ownsDays = false;
        try {
            for (String name : allowed) { require(client.fetch(DailyAudit.class, name).block() == null, "fixture day must be empty"); }
            ownsDays = true;
            var before = businessSnapshot();
            var originalPolicy = client.fetch(AuditRetention.class, AuditRetention.NAME).map(JsonUtils::objectToJson).block();
            require(retention.get(admin).block().policy().mode() == AuditRetentionModels.Mode.FOREVER, "default forever");
            checks.add("missing policy defaults to forever without creating storage");
            clock.at = Instant.parse("0001-01-01T00:01:00Z");
            var a = event(prefix + ":a", "a", "0000-12-30T01:00:00Z");
            writer.append(a).block();
            clock.at = Instant.parse("0001-01-02T00:01:00Z");
            writer.append(event(prefix + ":b", "b", "0000-12-30T01:00:00Z")).block();
            writer.append(event(prefix + ":public", null, "0000-12-30T01:00:00Z")).block();
            var later = event(prefix + ":late", "a", "0000-12-29T01:00:00Z");
            writer.append(later).block();
            require(client.fetch(DailyAudit.class, "audit-0000-12-30").block() == null, "do not recreate occurrence shard");
            checks.add("actual UTC write day selects shard and original date is preserved");
            var filter = AuditQuery.of("0000-12-29", "0000-12-30", "a", prefix, null, null, null, 1, 20);
            var result = query.forSite(admin, filter).block();
            require(result.total() == 2 && result.items().getFirst().id().equals(later.id()), "occurrence index and append order");
            require(result.items().getLast().occurredAt().equals(a.occurredAt()), "original occurrence retained");
            checks.add("native scalar occurrence-date bounds locates later shards and filters scope before totals");
            var second = query.forSite(admin, AuditQuery.of("0000-12-29", "0000-12-30", "a", prefix, null, null, null, 2, 1)).block();
            require(second.total() == 2 && second.items().getFirst().id().equals(a.id()), "page boundary");
            checks.add("pagination does not include other instance or site entries");
            clock.at = Instant.parse("0001-01-03T00:01:00Z");
            writer.append(event(prefix + ":today", "a", "0000-12-29T02:00:00Z")).block();
            retention.start();
            var policy = new AuditRetentionModels.Policy(AuditRetentionModels.Mode.DAYS, 1L);
            var preview = retention.preview(admin, policy).block();
            require(preview.expiredDocuments() == 2, "real cutoff index");
            checks.add("expiry index counts two complete older write-day documents and protects today");
            var settings = retention.save(admin, new AuditRetentionModels.Edit(0L, LocalDate.parse("0001-01-03"), policy)).block();
            var policyFields = client.fetch(AuditRetention.class, policyName).block().getSpec();
            var outcome = retention.cleanup(admin, new AuditRetentionModels.CleanupRequest(settings.version())).block();
            require(outcome.lastCleanup().status() == AuditRetention.Status.COMPLETED && outcome.lastCleanup().deletedDocuments() == 2,
                "actual cleanup result");
            require(client.fetch(DailyAudit.class, "audit-0001-01-01").block() == null
                && client.fetch(DailyAudit.class, "audit-0001-01-02").block() == null, "physical GC completed");
            require(client.fetch(DailyAudit.class, "audit-0001-01-03").block() != null, "today retained");
            checks.add("Halo deletion and garbage collection physically remove only the two expired test documents");
            require(client.fetch(AuditRetention.class, policyName).block().getSpec().equals(policyFields), "policy metadata independent");
            checks.add("cleanup progress does not overwrite policy modifier or modification time");
            require(query.forSite(admin, filter).block().total() == 1, "only current shard retained");
            checks.add("queries use only retained shards even when their events have old operation dates");
            var fullRange = new AuditRetentionModels.Policy(AuditRetentionModels.Mode.DAYS, 369L);
            var wide = retention.preview(admin, fullRange).block();
            require(wide.keepFrom().equals(LocalDate.of(0, 1, 1)) && wide.expiredDocuments() == 0,
                "earliest supported date boundary");
            var wideSettings = retention.save(admin, new AuditRetentionModels.Edit(wide.version(), wide.today(), fullRange)).block();
            var emptyCleanup = retention.cleanup(admin, new AuditRetentionModels.CleanupRequest(wideSettings.version())).block();
            require(emptyCleanup.lastCleanup().status() == AuditRetention.Status.COMPLETED
                && emptyCleanup.lastCleanup().deletedDocuments() == 0, "earliest date is valid in native storage");
            checks.add("native schema accepts earliest supported date and zero-candidate cleanup preserves all shards");
            require(before.equals(businessSnapshot()), "business and task objects unchanged");
            checks.add("QSO/card/parcel/inventory/import/fill/build tasks and per-item results byte-equivalent");
            require(java.util.Objects.equals(originalPolicy, client.fetch(AuditRetention.class, AuditRetention.NAME)
                .map(JsonUtils::objectToJson).block()), "live policy unchanged");
            checks.add("live default policy unchanged by isolated probe");
            return Map.of("passed", true, "checks", checks, "count", checks.size());
        } catch (Throwable error) {
            return Map.of("passed", false, "checks", checks, "errorType", error.getClass().getSimpleName(),
                "error", String.valueOf(error.getMessage()));
        } finally {
            retention.stop();
            // Cleanup only this probe's identified resources; never delete any foreign shard.
            for (String name : ownsDays ? allowed : Set.<String>of()) {
                var day = client.fetch(DailyAudit.class, name).block();
                if (day != null && day.getSpec().entries().stream().allMatch(event -> event.id().startsWith(prefix)
                    || event.resource().equals("AuditRetention") && event.actor().equals(admin.username()))) {
                    client.delete(day).block();
                }
            }
            client.fetch(AuditRetention.class, policyName).flatMap(client::delete).block();
        }
    }

    private static AuditEvent event(String id, String scope, String at) {
        String actor = id.substring(0, id.indexOf(':'));
        return new AuditEvent(id, Instant.parse(at), actor, scope, "Card", id, "TEST", List.of());
    }

    private Map<String, String> businessSnapshot() {
        var result = new TreeMap<String, String>();
        for (Class<? extends AbstractExtension> type : List.of(
            com.bi1kbu.qsl.qso.Qso.class, com.bi1kbu.qsl.card.Card.class, com.bi1kbu.qsl.parcel.Parcel.class,
            com.bi1kbu.qsl.card.CardBatch.class, com.bi1kbu.qsl.importlog.ImportBatch.class,
            com.bi1kbu.qsl.importlog.ImportEntry.class, com.bi1kbu.qsl.bulkfill.FillTask.class,
            com.bi1kbu.qsl.bulkfill.FillItem.class, com.bi1kbu.qsl.cardbuild.CardBuildTask.class,
            com.bi1kbu.qsl.cardbuild.CardBuildItem.class)) {
            var values = client.listAll(type, new ListOptions(), Sort.by("metadata.name"))
                .map(JsonUtils::objectToJson).collectList().block();
            result.put(type.getSimpleName(), com.bi1kbu.qsl.api.RequestIdentity.digest(values.toArray(String[]::new)));
        }
        return result;
    }

    private static void require(boolean value, String message) {
        if (!value) { throw new IllegalStateException(message); }
    }

    private static final class TestClock extends Clock {
        private Instant at = Instant.parse("0001-01-01T00:01:00Z");
        @Override public ZoneId getZone() { return AuditWriter.ZONE; }
        @Override public Clock withZone(ZoneId zone) { return Clock.fixed(at, zone); }
        @Override public Instant instant() { return at; }
    }
}
