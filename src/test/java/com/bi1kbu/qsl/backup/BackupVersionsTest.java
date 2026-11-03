package com.bi1kbu.qsl.backup;

import static org.assertj.core.api.Assertions.assertThat;

import com.bi1kbu.qsl.api.RequestIdentity;
import com.bi1kbu.qsl.card.CardBatch;
import com.bi1kbu.qsl.card.CardDesign;
import com.bi1kbu.qsl.cardbuild.CardBuildTask;
import com.bi1kbu.qsl.importlog.ImportEntry;
import com.bi1kbu.qsl.importlog.ImportReviewModels;
import com.bi1kbu.qsl.qso.Qso;
import com.bi1kbu.qsl.qso.QsoFieldMerge;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

class BackupVersionsTest {
    private static final Instant AT = Instant.parse("2026-01-01T00:00:00Z");

    @Test
    void unchangedFrozenReferencesFollowTheFinalRestoredVersion() {
        var task = task(7L);
        var result = BackupVersions.rebase(task, versions(7L, 2L));

        assertThat(result.extension()).isSameAs(task);
        assertThat(result.needsReview()).isEmpty();
        assertThat(task.getSpec().plan().getFirst().qsos().getFirst().version()).isEqualTo(2L);
        assertThat(task.getSpec().stock().design().version()).isEqualTo(2L);
        assertThat(task.getAdoptedStock().batch().version()).isEqualTo(2L);
        assertThat(BackupVersions.qsoChanged(task, task.getSpec().plan().getFirst())).isFalse();
        assertThat(BackupVersions.stockChanged(task)).isFalse();
        assertThat(task.getMetadata().getAnnotations()).containsEntry("kept", "value");
        assertThat(task.getSpec().createdBy()).isEqualTo("alice");
        assertThat(task.getRunnerIdentity()).isEqualTo(AT);
    }

    @Test
    void staleReferenceDoesNotBecomeCurrentWhenItsOldNumberEqualsTheNewVersion() {
        var task = task(2L);
        BackupVersions.rebase(task, versions(7L, 2L));

        assertThat(task.getSpec().plan().getFirst().qsos().getFirst().version()).isEqualTo(2L);
        assertThat(BackupVersions.qsoChanged(task, task.getSpec().plan().getFirst())).isTrue();
        assertThat(BackupVersions.stockChanged(task)).isTrue();
        BackupVersions.stockConfirmed(task);
        assertThat(BackupVersions.stockChanged(task)).isFalse();
        assertThat(BackupVersions.qsoChanged(task, task.getSpec().plan().getFirst())).isTrue();
    }

    @Test
    void missingQsoRemainsUnavailableAndRestoredMarkersSurviveAnotherBackup() {
        var task = task(2L);
        BackupVersions.rebase(task, Map.of());
        BackupVersions.rebase(task, versions(2L, 0L));

        assertThat(BackupVersions.qsoChanged(task, task.getSpec().plan().getFirst())).isTrue();
        assertThat(BackupVersions.stockChanged(task)).isTrue();
    }

    @Test
    void completedTaskSnapshotsRemainHistorical() {
        var task = task(7L);
        task.setState(CardBuildTask.State.COMPLETED);
        var original = task.getSpec();

        BackupVersions.rebase(task, versions(7L, 2L));

        assertThat(task.getSpec()).isSameAs(original);
        assertThat(task.getMetadata().getAnnotations()).containsOnlyKeys("kept");
    }

    @Test
    void uncommittedImportDecisionCanFollowAnUnchangedTargetWithoutLosingChoicesOrActor() {
        var entry = entry(7L);
        var original = entry.getDecision();

        var result = BackupVersions.rebase(entry, versions(7L, 2L), Set.of());

        assertThat(result.needsReview()).isEmpty();
        assertThat(entry.getDecision().targetVersion()).isEqualTo(2L);
        assertThat(entry.getDecision().fieldChoices()).isEqualTo(original.fieldChoices());
        assertThat(entry.getDecision().actorIdentity()).isEqualTo(AT);
        assertThat(entry.getDecision().commandId()).isEqualTo(original.commandId());
    }

    @Test
    void staleImportDecisionReportsOriginalChoicesForAnAuditedReviewTransition() {
        var entry = entry(2L);
        var original = entry.getDecision();

        var result = BackupVersions.rebase(entry, versions(7L, 2L), Set.of());

        assertThat(result.needsReview()).singleElement().satisfies(review -> {
            assertThat(review.entryId()).isEqualTo("entry");
            assertThat(review.decision()).isSameAs(original);
        });
        assertThat(entry.getDecision()).isSameAs(original);
        assertThat(entry.getState()).isEqualTo(ImportEntry.State.READY);
    }

    @Test
    void committedImportDecisionKeepsTheOriginalVersionForItsCommandDigest() {
        var entry = entry(7L);
        var original = entry.getDecision();

        var result = BackupVersions.rebase(entry, versions(7L, 2L), Set.of("command"));

        assertThat(entry.getDecision()).isSameAs(original);
        assertThat(entry.getDecision().targetVersion()).isEqualTo(7L);
        assertThat(result.needsReview()).isEmpty();
    }

    private static Map<String, BackupVersions.VersionPair> versions(long source, long target) {
        var pair = new BackupVersions.VersionPair(source, target);
        return Map.of(BackupVersions.key(Qso.class, "qso"), pair,
            BackupVersions.key(CardDesign.class, "design"), pair,
            BackupVersions.key(CardBatch.class, "batch"), pair);
    }

    private static CardBuildTask task(long version) {
        var task = new CardBuildTask();
        task.setMetadata(RequestIdentity.metadata("task"));
        task.getMetadata().setAnnotations(Map.of("kept", "value"));
        var stock = new CardBuildTask.StockSnapshot(new CardBuildTask.DesignSnapshot(
            "design", version, "设计", CardDesign.Purpose.QSL, 1, null),
            new CardBuildTask.BatchSnapshot("batch", version, "批次", 10, 0));
        var hint = new CardBuildTask.QsoHint("qso", version, "BI1ABC", "JA1XYZ",
            "2026-01-01", "00:00:00", "CW", "20m", "14.050");
        task.setSpec(new CardBuildTask.Spec("instance", "batch", CardBuildTask.Scope.SELECTED,
            null, "digest", List.of(new CardBuildTask.PlanCard(1, List.of(hint), null)),
            stock, "alice", AT, AT));
        task.setAdoptedStock(stock);
        task.setRunner("alice");
        task.setRunnerIdentity(AT);
        task.setState(CardBuildTask.State.PAUSED);
        return task;
    }

    private static ImportEntry entry(long version) {
        var entry = new ImportEntry();
        entry.setMetadata(RequestIdentity.metadata("entry"));
        entry.setState(ImportEntry.State.READY);
        entry.setDecision(new ImportReviewModels.Decision("command", ImportReviewModels.Action.MERGE,
            "qso", version, Map.of("name", QsoFieldMerge.Choice.INCOMING), Map.of(), false,
            "alice", AT, AT, ImportEntry.State.MERGED));
        return entry;
    }
}
