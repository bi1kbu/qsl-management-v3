package com.bi1kbu.qsl;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;
import java.util.Comparator;
import java.util.List;
import org.junit.jupiter.api.Test;

class QslPluginTimeIndexTest {
    @Test
    void submissionIndexSortsDifferentFractionPrecisionsInActualTimeOrder() {
        var values = List.of(
            "2026-11-11T00:00:00.123001Z",
            "2026-11-11T00:00:01Z",
            "2026-11-11T00:00:00.123Z",
            "2026-11-11T00:00:00Z",
            "2026-11-10T23:59:59.999999999Z",
            "2026-11-11T00:00:00.000000001Z"
        ).stream().map(Instant::parse).toList();

        var indexed = values.stream()
            .sorted(Comparator.comparing(QslPlugin::applicationSubmissionIndex)).toList();

        assertThat(indexed).containsExactlyElementsOf(values.stream().sorted().toList());
    }

    @Test
    void unknownHistoricalSubmissionDoesNotIndexAMigrationOrEpochTime() {
        assertThat(QslPlugin.applicationSubmissionIndex(null)).isNull();
    }

    @Test
    void designCreationIndexLeavesUnknownHistoryAbsentAndKeepsKnownRepresentation() {
        assertThat(QslPlugin.cardDesignCreationIndex(null)).isNull();
        var known = Instant.parse("2026-11-11T00:00:00.123Z");
        assertThat(QslPlugin.cardDesignCreationIndex(known)).isEqualTo("2026-11-11T00:00:00.123Z");
    }
}
