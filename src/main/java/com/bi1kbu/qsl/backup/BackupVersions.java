package com.bi1kbu.qsl.backup;

import com.bi1kbu.qsl.card.CardBatch;
import com.bi1kbu.qsl.card.CardDesign;
import com.bi1kbu.qsl.cardbuild.CardBuildTask;
import com.bi1kbu.qsl.importlog.ImportEntry;
import com.bi1kbu.qsl.importlog.ImportReviewModels;
import com.bi1kbu.qsl.qso.Qso;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import run.halo.app.extension.Extension;
import tools.jackson.databind.json.JsonMapper;

/** Preserves frozen command comparisons when Halo assigns new object versions during restore. */
public final class BackupVersions {
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final String STALE_QSOS = "qsl-management/restore-stale-qso-ids";
    private static final String STALE_STOCK = "qsl-management/restore-stock-changed";

    private BackupVersions() { }

    public record VersionPair(Long source, Long target) {
        public VersionPair {
            if (source == null || target == null || source < 0 || target < 0) {
                throw new IllegalArgumentException("Restore versions must be known nonnegative integers");
            }
        }
    }

    /** The original decision is retained so the restore coordinator can record the review transition. */
    public record ImportReviewRequired(String entryId, ImportReviewModels.Decision decision, String reason) { }
    public record Result(Extension extension, List<ImportReviewRequired> needsReview) {
        public Result { needsReview = List.copyOf(needsReview); }
    }

    public static String key(Class<? extends Extension> type, String name) {
        return type.getSimpleName() + "/" + Objects.requireNonNull(name);
    }

    /** Mutates the deserialized backup copy; target versions must include all restore-time writes. */
    public static Result rebase(Extension extension, Map<String, VersionPair> versions,
                                 Set<String> committedImportCommands) {
        Objects.requireNonNull(extension);
        Objects.requireNonNull(versions);
        Objects.requireNonNull(committedImportCommands);
        if (extension instanceof CardBuildTask task && task.getState() != CardBuildTask.State.COMPLETED) {
            rebaseTask(task, versions);
        } else if (extension instanceof ImportEntry entry) {
            var decision = entry.getDecision();
            if (decision != null && entry.decisionPending() && entry.getPendingAudit() == null
                && decision.action() == ImportReviewModels.Action.MERGE
                && !committedImportCommands.contains(decision.commandId())) {
                var pair = versions.get(key(Qso.class, decision.targetId()));
                if (!matches(decision.targetVersion(), pair)) {
                    return new Result(extension, List.of(new ImportReviewRequired(
                        entry.getMetadata().getName(), decision,
                        "恢复前目标通联已变化或不存在，须重新预览并核对原选择")));
                }
                entry.setDecision(new ImportReviewModels.Decision(decision.commandId(), decision.action(),
                    decision.targetId(), pair.target(), decision.fieldChoices(), decision.retainedChoices(),
                    decision.confirmFrequencyConflict(), decision.actor(), decision.actorIdentity(),
                    decision.occurredAt(), decision.outcome()));
            }
        }
        return new Result(extension, List.of());
    }

    public static Result rebase(Extension extension, Map<String, VersionPair> versions) {
        return rebase(extension, versions, Set.of());
    }

    private static void rebaseTask(CardBuildTask task, Map<String, VersionPair> versions) {
        var spec = Objects.requireNonNull(task.getSpec(), "Build task spec");
        var stale = new LinkedHashSet<>(staleQsoIds(task));
        var plan = new ArrayList<CardBuildTask.PlanCard>();
        for (var card : spec.plan()) {
            var hints = new ArrayList<CardBuildTask.QsoHint>();
            for (var hint : card.qsos()) {
                var pair = versions.get(key(Qso.class, hint.qsoId()));
                Long version = hint.version();
                if (matches(version, pair) && !stale.contains(hint.qsoId())) {
                    version = pair.target();
                } else {
                    stale.add(hint.qsoId());
                }
                hints.add(new CardBuildTask.QsoHint(hint.qsoId(), version, hint.stationCallsign(), hint.call(),
                    hint.qsoDate(), hint.timeOn(), hint.mode(), hint.band(), hint.freq()));
            }
            plan.add(new CardBuildTask.PlanCard(card.number(), hints, card.exclusionReason()));
        }
        boolean changed = stockChanged(task) || staleStock(spec.stock(), versions)
            || staleStock(task.getAdoptedStock(), versions);
        var original = rebaseStock(spec.stock(), versions);
        task.setSpec(new CardBuildTask.Spec(spec.callsignId(), spec.batchId(), spec.scope(), spec.filters(),
            spec.requestDigest(), plan, original, spec.createdBy(), spec.createdAt(), spec.createdIdentity()));
        task.setAdoptedStock(rebaseStock(task.getAdoptedStock(), versions));
        var annotations = annotations(task);
        if (!stale.isEmpty()) annotations.put(STALE_QSOS, JSON.writeValueAsString(stale));
        if (changed) annotations.put(STALE_STOCK, "true");
        task.getMetadata().setAnnotations(annotations);
    }

    private static boolean matches(Long expected, VersionPair pair) {
        return pair != null && Objects.equals(expected, pair.source());
    }

    private static boolean staleStock(CardBuildTask.StockSnapshot stock, Map<String, VersionPair> versions) {
        return stock != null && (!matches(stock.design().version(),
            versions.get(key(CardDesign.class, stock.design().cardDesignId())))
            || !matches(stock.batch().version(), versions.get(key(CardBatch.class, stock.batch().batchId()))));
    }

    private static CardBuildTask.StockSnapshot rebaseStock(CardBuildTask.StockSnapshot stock,
                                                            Map<String, VersionPair> versions) {
        if (stock == null) return null;
        var design = stock.design();
        var batch = stock.batch();
        var designPair = versions.get(key(CardDesign.class, design.cardDesignId()));
        var batchPair = versions.get(key(CardBatch.class, batch.batchId()));
        return new CardBuildTask.StockSnapshot(new CardBuildTask.DesignSnapshot(design.cardDesignId(),
            matches(design.version(), designPair) ? designPair.target() : design.version(), design.name(),
            design.purpose(), design.qsoCapacity(), design.image()),
            new CardBuildTask.BatchSnapshot(batch.batchId(),
                matches(batch.version(), batchPair) ? batchPair.target() : batch.version(),
                batch.name(), batch.available(), batch.occupied()));
    }

    public static boolean qsoChanged(CardBuildTask task, CardBuildTask.PlanCard card) {
        var stale = staleQsoIds(task);
        return card.qsos().stream().anyMatch(hint -> stale.contains(hint.qsoId()));
    }

    public static boolean stockChanged(CardBuildTask task) {
        return "true".equals(annotations(task).get(STALE_STOCK));
    }

    public static void stockConfirmed(CardBuildTask task) {
        var annotations = annotations(task);
        annotations.remove(STALE_STOCK);
        task.getMetadata().setAnnotations(annotations);
    }

    private static Set<String> staleQsoIds(CardBuildTask task) {
        String value = annotations(task).get(STALE_QSOS);
        if (value == null) return Set.of();
        return Set.of(JSON.readValue(value, String[].class));
    }

    private static Map<String, String> annotations(CardBuildTask task) {
        var current = task.getMetadata().getAnnotations();
        return current == null ? new LinkedHashMap<>() : new LinkedHashMap<>(current);
    }
}
