package com.bi1kbu.qsl.parcel;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.bi1kbu.qsl.api.RequestIdentity;
import com.bi1kbu.qsl.audit.AuditEvent;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.web.server.ResponseStatusException;

class ParcelResendingTest {
    private static final Instant NOW = Instant.parse("2026-11-01T08:00:00Z");

    @Test
    void partialRecallPreservesOldConfirmationMembersAndHoldsMembershipUntilAuditCompletes() {
        var parcel = dispatched("first", "a", "b");
        var recall = recall("take-a", "a");
        parcel.setRecalls(List.of(recall));
        parcel.setPendingAudit(new AuditEvent("recall", NOW, "owner", "scope", "Parcel", "first", "RECALL_CARD",
            List.of(new AuditEvent.Change("movementRequestId", null, recall.requestId()))));
        assertThat(parcel.relatedCardIds()).containsExactlyInAnyOrder("a", "b");
        parcel.setPendingAudit(null);
        assertThat(parcel.relatedCardIds()).containsExactly("b");
        assertThat(parcel.allCardIds()).containsExactlyInAnyOrder("a", "b");
        assertThat(parcel.getSpec().groups().getFirst().cardIds()).containsExactly("a", "b");
        parcel.setSpec(parcel.getSpec().received("g-first", NOW.plusSeconds(1)));
        assertThat(parcel.relatedCardIds()).containsExactly("b");
        assertThat(ParcelResending.origin(List.of(parcel), "a").block())
            .isEqualTo(new Parcel.ResendOrigin("a", "first", "take-a"));
    }

    @Test
    void resendFollowsPredecessorsEvenIfServerClockMovesBack() {
        var first = dispatched("first", "a");
        first.setRecalls(List.of(recall("one", "a")));
        var next = dispatched("second", "a");
        next.setResendOrigins(List.of(new Parcel.ResendOrigin("a", "first", "one")));
        next.setRecalls(List.of(recall("two", "a")));
        next.setSpec(next.getSpec().dispatched(new Parcel.Dispatch("post", null, "owner", NOW.minusSeconds(60))));
        assertThat(ParcelResending.origin(List.of(first, next), "a").block())
            .isEqualTo(new Parcel.ResendOrigin("a", "second", "two"));
        assertThat(ParcelResending.repacked(List.of(next), "first", "one")).isTrue();
    }

    @Test
    void cancelledRecallRestoresOriginalMembershipAndDoesNotAuthorizeAnotherShipment() {
        var parcel = dispatched("first", "a");
        parcel.setRecalls(List.of(recall("one", "a").cancelled(
            new Parcel.RecallCancellation("undo", 4L, "选错卡片", "manager", NOW.plusSeconds(1)))));
        assertThat(parcel.relatedCardIds()).containsExactly("a");
        assertThatThrownBy(() -> ParcelResending.origin(List.of(parcel), "a").block())
            .isInstanceOf(ResponseStatusException.class).hasMessageContaining("实际取回");
        assertThat(parcel.getRecalls()).hasSize(1);
    }

    private static Parcel.Recall recall(String request, String card) {
        return new Parcel.Recall(request, card, 1L, 1L, "owner", NOW, null, null);
    }

    private static Parcel dispatched(String id, String... cards) {
        var parcel = new Parcel(); parcel.setMetadata(RequestIdentity.metadata(id));
        parcel.setSpec(new Parcel.Spec(new Parcel.Contact("recipient", null, "address", null, null, null, null), "digest",
            List.of(new Parcel.ConfirmationGroup("g-" + id, "scope", "BI1ABC", "BG1DEF", List.of(cards), "token", null)),
            new Parcel.Dispatch("post", null, "owner", NOW), "owner", NOW, "owner", NOW));
        parcel.setAssignments(ParcelAssignments.capture(parcel));
        return parcel;
    }
}
