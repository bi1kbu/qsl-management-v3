package com.bi1kbu.qsl.cardbuild;

import com.bi1kbu.qsl.api.IntegerInput;
import com.bi1kbu.qsl.card.CardDesign;
import com.bi1kbu.qsl.card.CardImageService;
import com.bi1kbu.qsl.card.StockModels;
import com.fasterxml.jackson.annotation.JsonIgnore;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import tools.jackson.databind.annotation.JsonDeserialize;

public final class CardBuildModels {
    private CardBuildModels() { }

    public record Create(String requestId, String cardDesignId, CardBuildTask.Scope scope,
                         List<String> qsoIds, CardBuildTask.Filters filters) { }
    public record Continue(@JsonDeserialize(using = IntegerInput.class) Long version,
                           @JsonDeserialize(using = IntegerInput.class) Long designVersion) { }
    public record Design(String cardDesignId, Long version, String name, String designVersion,
                         CardDesign.Usages usages, long qsoCapacity, boolean enabled,
                         boolean deleted, boolean auditPending, CardImageService.ImageView image) {
        public static Design from(StockModels.DesignView source) {
            return new Design(source.cardDesignId(), source.version(), source.name(),
                source.designVersion(), source.usages(), source.qsoCapacity(), source.enabled(),
                source.deleted(), source.auditPending(), source.image());
        }
    }
    public record Stock(Design design, StockModels.DesignInventory inventory,
                        @JsonIgnore String designBusinessRevision) { }
    public record Task(String id, Long version, CardBuildTask.State state, String reason,
                       CardBuildTask.Scope scope, String cardDesignId, int totalQsos, int totalCards,
                       String createdBy, Instant createdAt, String runner, Instant confirmedAt,
                       boolean auditPending, Map<String, Long> counts, Stock stock,
                       Stock currentStock, String stockIssue) { }
    public record Tasks(List<Task> items, int page, int size, long total) { }
    public enum ItemState { READY, CREATED, SKIPPED }
    public record Item(int number, ItemState state, List<CardBuildTask.QsoHint> qsos,
                       String cardId, String reason) { }
    public record Items(List<Item> items, int page, int size, long total) { }
}
