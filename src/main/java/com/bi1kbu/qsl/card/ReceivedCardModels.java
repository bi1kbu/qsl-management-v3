package com.bi1kbu.qsl.card;

import com.bi1kbu.qsl.api.IntegerInput;
import com.bi1kbu.qsl.received.ReceivedCardMove;
import com.bi1kbu.qsl.received.ReceivedItem;
import com.fasterxml.jackson.annotation.JsonInclude;
import java.time.Instant;
import java.util.List;
import tools.jackson.databind.annotation.JsonDeserialize;

public final class ReceivedCardModels {
    private ReceivedCardModels() { }

    public record Link(String requestId, String cardId,
                       @JsonDeserialize(using = IntegerInput.class) Long cardVersion,
                       @JsonDeserialize(using = IntegerInput.class) Long receivedVersion, String reason) { }
    public record Unlink(String requestId, @JsonDeserialize(using = IntegerInput.class) Long cardVersion,
                         String reason) { }
    public record MatchRequest(@JsonDeserialize(using = IntegerInput.class) Long receivedVersion) { }
    public enum MatchStatus { PENDING, LINKED, UNMATCHED, CANDIDATES, MANUAL, UNAVAILABLE }
    public record Matching(MatchStatus status, Long receivedVersion, List<Candidate> candidates) { }
    public record Move(String requestId, @JsonDeserialize(using = IntegerInput.class) Long sourceCardVersion,
                       String targetCardId, @JsonDeserialize(using = IntegerInput.class) Long targetCardVersion,
                       @JsonDeserialize(using = IntegerInput.class) Long receivedVersion, String reason) { }
    public record ResumeMove(String requestId) { }
    public record MoveResult(String requestId, String sourceCardId, String targetCardId, Instant completedAt) {
        static MoveResult from(ReceivedCardMove move) {
            return new MoveResult(move.requestId(), move.sourceCardId(), move.targetCardId(), move.completedAt());
        }
    }
    public record PendingMove(String requestId) { }
    @JsonInclude(JsonInclude.Include.ALWAYS)
    public record Difference(String field, String receivedValue, String cardValue) { }
    public record Candidate(String cardId, Long cardVersion, Long receivedVersion, Card.Type type,
                            String designName, Card.Stage stage, List<String> calls,
                            List<Difference> differences, boolean reasonRequired, boolean managementRequired) { }
    public record Candidates(List<Candidate> items, int page, int size, long total) { }
    public record Mutation(String cardId, Long cardVersion, String receivedItemId,
                           boolean current, boolean released, boolean deleted, boolean auditPending) {
        static Mutation from(Card card, String receivedId) {
            return new Mutation(card.getMetadata().getName(), card.getMetadata().getVersion(), receivedId,
                card.currentReceivedIds().contains(receivedId), card.getSpec().released(),
                card.getSpec().deleted(), card.getPendingAudit() != null);
        }
    }
    @JsonInclude(JsonInclude.Include.ALWAYS)
    public record LinkView(boolean viewable, boolean current, String cardId, Long cardVersion, Card.Type type,
                           String designName, Boolean released, Boolean deleted, String receivedItemId,
                           String receivedNumber, ReceivedItem.Kind kind, String call, Boolean receivedDeleted,
                           String reason, String actor, Instant at, Card.ReceivedUnlink unlink, Boolean voided) {
        static LinkView hidden(boolean current) {
            return new LinkView(false, current, null, null, null, null, null, null,
                null, null, null, null, null, null, null, null, null, null);
        }
    }
    @JsonInclude(JsonInclude.Include.ALWAYS)
    public record ReplySource(boolean viewable, String receivedItemId, String receivedNumber,
                              ReceivedItem.Kind kind, String call, Boolean softDeleted) { }
    public record ReceivedHistory(String receivedItemId, Long receivedVersion, List<LinkView> items,
                                  PendingMove pendingMove) { }
    @JsonInclude(JsonInclude.Include.ALWAYS)
    public record CardHistory(String cardId, Long cardVersion, List<LinkView> items, ReplySource source,
                              boolean matchPending) { }
}
