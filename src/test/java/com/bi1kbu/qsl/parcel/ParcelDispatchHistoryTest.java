package com.bi1kbu.qsl.parcel;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.bi1kbu.qsl.api.RequestIdentity;
import com.bi1kbu.qsl.audit.AuditEvent;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.data.domain.Sort;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Flux;
import run.halo.app.extension.ListOptions;
import run.halo.app.extension.ReactiveExtensionClient;

class ParcelDispatchHistoryTest {
    private static final Instant FIRST = Instant.parse("2026-01-01T00:00:00Z");
    private static final Instant SECOND = Instant.parse("2026-02-01T00:00:00Z");
    private final ReactiveExtensionClient client = mock(ReactiveExtensionClient.class);
    private final ParcelCardRelations relations = new ParcelCardRelations(client);

    @Test void includesRecalledAndResentCardsButExcludesOtherInstancesAndRemovedUnsentMembers() {
        var original = parcel("original", FIRST, group("a", "instance-a", "card-a"),
            group("b", "instance-b", "card-b"));
        original.setAssignments(List.of(new Parcel.Assignment("removed-before-send", "a")));
        original.setRecalls(List.of(new Parcel.Recall("recall", "card-a", 1L, 1L, "manager", FIRST, null, null)));
        var resent = parcel("resent", SECOND, group("again", "instance-a", "card-a"));
        resent.setResendOrigins(List.of(new Parcel.ResendOrigin("card-a", "original", "recall")));
        var unpacked = parcel("awaiting", null, group("waiting", "instance-a", "card-c"));
        stored(original, resent, unpacked);

        assertThat(relations.dispatches("instance-a").block()).containsExactly(
            new ParcelCardRelations.DispatchFact("original", "card-a", FIRST),
            new ParcelCardRelations.DispatchFact("resent", "card-a", SECOND));
    }

    @Test void refusesDuplicateMembershipAndWrongScopeInsteadOfLeakingCounts() {
        stored(parcel("duplicate", FIRST, group("a", "instance-a", "card-a"), group("b", "instance-b", "card-a")));
        unavailable();
        stored(parcel("foreign", FIRST, group("b", "instance-b", "card-b")));
        unavailable();
    }

    @Test void refusesPendingDispatchAuditAndStorageFailure() {
        var pending = parcel("pending", FIRST, group("a", "instance-a", "card-a"));
        pending.setPendingAudit(new AuditEvent("event", FIRST, "manager", "instance-a", "Parcel", "pending", "DISPATCH", List.of()));
        stored(pending);
        unavailable();
        when(client.listAll(eq(Parcel.class), any(ListOptions.class), any(Sort.class)))
            .thenReturn(Flux.error(new IllegalStateException("index unavailable")));
        unavailable();
    }

    private void unavailable() {
        assertThatThrownBy(() -> relations.dispatches("instance-a").block())
            .isInstanceOfSatisfying(ResponseStatusException.class,
                error -> assertThat(error.getStatusCode().value()).isEqualTo(503));
    }

    private void stored(Parcel... values) {
        when(client.listAll(eq(Parcel.class), any(ListOptions.class), any(Sort.class))).thenReturn(Flux.fromArray(values));
    }

    private static Parcel.ConfirmationGroup group(String id, String scope, String card) {
        return new Parcel.ConfirmationGroup(id, scope, "BI1AAA", "BG1BBB", List.of(card), "token", null);
    }

    private static Parcel parcel(String id, Instant dispatch, Parcel.ConfirmationGroup... groups) {
        var value = new Parcel();
        value.setMetadata(RequestIdentity.metadata(id));
        value.setSpec(new Parcel.Spec(new Parcel.Contact("姓名", null, "地址", null, "CN", null, null), "digest",
            List.of(groups), dispatch == null ? null : new Parcel.Dispatch("邮寄", null, "manager", dispatch),
            "manager", FIRST, "manager", FIRST));
        return value;
    }
}
