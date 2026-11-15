package com.bi1kbu.qsl.card;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.bi1kbu.qsl.api.RequestIdentity;
import com.bi1kbu.qsl.audit.AuditEvent;
import com.bi1kbu.qsl.audit.AuditWriter;
import com.bi1kbu.qsl.callsign.CallsignInstance;
import com.bi1kbu.qsl.callsign.CallsignService;
import com.bi1kbu.qsl.callsign.PermissionNode;
import com.bi1kbu.qsl.security.AccessControl.Actor;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.domain.Sort;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import run.halo.app.extension.ListOptions;
import run.halo.app.extension.ReactiveExtensionClient;
import run.halo.app.infra.utils.JsonUtils;

class CardDesignOrderingTest {
    private final ReactiveExtensionClient client = mock(ReactiveExtensionClient.class);
    private final CallsignService callsigns = mock(CallsignService.class);
    private final AuditWriter audit = mock(AuditWriter.class);
    private final CardOperations operations = new CardOperations(new com.bi1kbu.qsl.backup.QslMaintenance());
    private final CardDesignOrdering service = new CardDesignOrdering(client, callsigns, operations, audit);
    private final Actor actor = new Actor("alice", false, true, true);
    private final List<AuditEvent> events = new ArrayList<>();
    private final List<CardDesign> designs = new ArrayList<>();
    private CardDesignOrder saved;

    @BeforeEach
    void setup() {
        operations.indexesReady();
        var instance = new CallsignInstance();
        when(callsigns.requireAccessible(actor, "scope")).thenReturn(Mono.just(instance));
        when(callsigns.requireOperation(actor, "scope", PermissionNode.P03)).thenReturn(Mono.just(instance));
        when(callsigns.requireAuditRecovery(actor, "scope", PermissionNode.P03)).thenReturn(Mono.just(instance));
        when(client.fetch(eq(CardDesignOrder.class), anyString())).thenAnswer(call -> Mono.justOrEmpty(copy(saved)));
        when(client.listAll(eq(CardDesign.class), any(ListOptions.class), any(Sort.class)))
            .thenAnswer(call -> Flux.fromIterable(designs));
        when(client.create(any(CardDesignOrder.class))).thenAnswer(call -> persist(call.getArgument(0)));
        when(client.update(any(CardDesignOrder.class))).thenAnswer(call -> persist(call.getArgument(0)));
        successfulAudit();
        designs.add(design("second", "2026-10-23T01:00:01Z"));
        designs.add(design("first", "2026-10-23T01:00:00Z"));
    }

    @Test
    void defaultCreationOrderThenAtomicManualOrderAndNewDesignAppended() {
        var first = service.get(actor, "scope").block();
        assertThat(ids(first)).containsExactly("first", "second");
        assertThat(first.version()).isZero();
        var ordered = service.update(actor, "scope", new CardDesignOrdering.Input(0L, List.of("second", "first"))).block();
        assertThat(ids(ordered)).containsExactly("second", "first");
        assertThat(events).hasSize(1);
        designs.add(design("new", "2026-10-23T01:00:02Z"));
        assertThat(ids(service.get(actor, "scope").block())).containsExactly("second", "first", "new");
        assertThat(events.getFirst().changes()).containsExactly(
            new AuditEvent.Change("designIds", "first,second", "second,first"));
    }

    @Test
    void unknownCreationTimesHaveDeterministicFallbackWithoutOverridingExplicitOrder() {
        designs.addFirst(design("unknown-b", null));
        designs.add(design("unknown-a", null));
        assertThat(ids(service.get(actor, "scope").block()))
            .containsExactly("first", "second", "unknown-a", "unknown-b");

        var planned = List.of("unknown-b", "first", "unknown-a", "second");
        var ordered = service.update(actor, "scope", new CardDesignOrdering.Input(0L, planned)).block();
        assertThat(ids(ordered)).containsExactlyElementsOf(planned);
        assertThat(ids(service.get(actor, "scope").block())).containsExactlyElementsOf(planned);
        assertThat(designs.stream().filter(value -> value.getMetadata().getName().startsWith("unknown-")))
            .allSatisfy(value -> assertThat(value.getSpec().createdAt()).isNull());
    }

    @Test
    void restoredExistingZeroVersionOrderUpdatesInsteadOfCreatingAnotherObject() {
        service.update(actor, "scope", new CardDesignOrdering.Input(0L, List.of("second", "first"))).block();
        saved.getMetadata().setVersion(0L);
        org.mockito.Mockito.clearInvocations(client);

        var result = service.update(actor, "scope", new CardDesignOrdering.Input(0L, List.of("first", "second"))).block();

        assertThat(ids(result)).containsExactly("first", "second");
        org.mockito.Mockito.verify(client, org.mockito.Mockito.never()).create(any(CardDesignOrder.class));
        org.mockito.Mockito.verify(client, org.mockito.Mockito.atLeastOnce()).update(any(CardDesignOrder.class));
        assertThat(events).hasSize(2).extracting(AuditEvent::id).doesNotHaveDuplicates();
    }

    @Test
    void rejectsDuplicatesForeignOrMissingIdsAndConcurrentCatalogChange() {
        for (var ids : List.of(List.of("first", "first"), List.of("foreign", "second"), List.of("first"))) {
            assertThatThrownBy(() -> service.update(actor, "scope", new CardDesignOrdering.Input(0L, ids)).block())
                .isInstanceOf(org.springframework.web.server.ResponseStatusException.class);
        }
        designs.add(design("new", "2026-10-23T01:00:02Z"));
        assertThatThrownBy(() -> service.update(actor, "scope",
            new CardDesignOrdering.Input(0L, List.of("second", "first"))).block()).hasMessageContaining("409");
        assertThat(saved).isNull();
        assertThat(events).isEmpty();
    }

    @Test
    void staleOrderCannotOverwriteAndSameOrderDoesNotWriteAgain() {
        var value = service.update(actor, "scope", new CardDesignOrdering.Input(0L, List.of("second", "first"))).block();
        assertThatThrownBy(() -> service.update(actor, "scope", new CardDesignOrdering.Input(0L, List.of("first", "second")))
            .block()).hasMessageContaining("409");
        assertThat(service.update(actor, "scope", new CardDesignOrdering.Input(value.version(), List.of("second", "first")))
            .block()).isEqualTo(value);
        assertThat(events).hasSize(1);
    }

    @Test
    void auditFailureKeepsCompleteOrderAndRetryRetainsOriginalActorAndTime() {
        when(audit.append(any())).thenReturn(Mono.error(new IllegalStateException("audit unavailable")));
        assertThatThrownBy(() -> service.update(actor, "scope", new CardDesignOrdering.Input(0L, List.of("second", "first")))
            .block()).hasMessageContaining("503");
        var pending = saved.getPendingAudit();
        assertThat(ids(service.get(actor, "scope").block())).containsExactly("second", "first");
        assertThat(service.get(actor, "scope").block().auditPending()).isTrue();
        assertThatThrownBy(() -> service.update(actor, "scope", new CardDesignOrdering.Input(saved.getMetadata().getVersion(),
            List.of("first", "second"))).block()).hasMessageContaining("待补记");
        successfulAudit();
        var recovered = service.retry(actor, "scope").block();
        assertThat(recovered.auditPending()).isFalse();
        assertThat(events).containsExactly(pending);
        assertThat(service.retry(actor, "scope").block()).isEqualTo(recovered);
    }

    private void successfulAudit() {
        when(audit.append(any())).thenAnswer(call -> Mono.fromRunnable(() -> events.add(call.getArgument(0))));
    }

    private Mono<CardDesignOrder> persist(CardDesignOrder value) {
        return Mono.fromSupplier(() -> {
            value.getMetadata().setVersion(value.getMetadata().getVersion() + 1);
            saved = copy(value);
            return value;
        });
    }

    private static CardDesignOrder copy(CardDesignOrder value) {
        return value == null ? null : JsonUtils.jsonToObject(JsonUtils.objectToJson(value), CardDesignOrder.class);
    }

    private static CardDesign design(String id, String at) {
        var value = new CardDesign();
        value.setMetadata(RequestIdentity.metadata(id));
        Instant createdAt = at == null ? null : Instant.parse(at);
        value.setSpec(new CardDesign.Spec("scope", id, new CardDesign.Usages(true, false, false), null, true, false, 1L, 100L, "alice", createdAt, "alice", createdAt));
        return value;
    }

    private static List<String> ids(CardDesignOrdering.View view) {
        return view.items().stream().map(CardDesignOrdering.Item::cardDesignId).toList();
    }
}
