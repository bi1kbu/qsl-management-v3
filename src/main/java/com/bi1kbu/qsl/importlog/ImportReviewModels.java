package com.bi1kbu.qsl.importlog;

import com.bi1kbu.qsl.adif.AdifRetainedValues;
import com.bi1kbu.qsl.api.ApiModels;
import com.bi1kbu.qsl.qso.ImportOrigin;
import com.bi1kbu.qsl.qso.QsoFieldMerge;
import com.bi1kbu.qsl.qso.QsoImportMutations;
import com.bi1kbu.qsl.qso.SourceIdentity;
import java.time.Instant;
import java.util.List;
import java.util.Map;

public final class ImportReviewModels {
    private ImportReviewModels() { }
    public enum Action { MERGE, NEW, SKIP }
    public record Resolve(Long version, Action action, String targetId, Long targetVersion,
                          Map<String, QsoFieldMerge.Choice> fieldChoices,
                          Map<String, AdifRetainedValues.Choice> retainedChoices,
                          boolean confirmFrequencyConflict) { }
    /** Saved before any QSO write; retries use this exact command, not a newly calculated merge. */
    public record Decision(String commandId, Action action, String targetId, String targetRevision,
                           Map<String, QsoFieldMerge.Choice> fieldChoices,
                           Map<String, AdifRetainedValues.Choice> retainedChoices,
                           boolean confirmFrequencyConflict, String actor, Instant actorIdentity,
                           Instant occurredAt, ImportEntry.State outcome) { }
    public record Candidates(List<ApiModels.QsoView> items, int page, int size, long total) { }
    public record Review(int number, Long version, String state, String error, boolean decisionPending,
                         SourceIdentity sourceIdentity, boolean bound, boolean deletedTarget,
                         ApiModels.QsoView deletedQso, QsoImportMutations.MergePreview preview,
                         Candidates candidates) { }
    public record Sources(List<ImportOrigin> origins, List<SourceIdentity> identities,
                          List<AdifRetainedValues.Value> retainedValues) { }
}
