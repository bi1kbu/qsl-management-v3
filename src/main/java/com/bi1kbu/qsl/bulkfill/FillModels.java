package com.bi1kbu.qsl.bulkfill;

import com.bi1kbu.qsl.qso.QsoFieldMerge;
import com.bi1kbu.qsl.qso.QsoFields;
import java.time.Instant;
import java.util.List;
import java.util.Map;

public final class FillModels {
    private FillModels() { }

    public record Create(String requestId, FillTask.Scope scope, Map<String, Object> fields,
                         String evidence, Boolean confirmFrequencyConflict) { }
    public record Continue(Long version) { }
    public record Task(String id, Long version, FillTask.State state, String reason,
                       FillTask.Scope scope, QsoFields fields, String evidence,
                       boolean confirmFrequencyConflict, int total, String createdBy,
                       Instant createdAt, String runner, Instant confirmedAt, boolean auditPending,
                       Map<String, Long> counts) { }
    public record Tasks(List<Task> items, int page, int size, long total) { }
    public record Item(int number, String qsoId, FillItem.State state,
                       List<QsoFieldMerge.Diff> preview, String previewError,
                       List<String> changedFields, String error, String actor, Instant attemptedAt) { }
    public record Items(List<Item> items, int page, int size, long total) { }
}
