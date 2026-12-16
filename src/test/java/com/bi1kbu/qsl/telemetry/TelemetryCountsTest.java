package com.bi1kbu.qsl.telemetry;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.bi1kbu.qsl.card.Card;
import com.bi1kbu.qsl.eqsl.card.EqslCard;
import com.bi1kbu.qsl.qso.Qso;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.domain.Sort;
import reactor.core.publisher.Flux;
import run.halo.app.extension.ListOptions;
import run.halo.app.extension.ReactiveExtensionClient;

class TelemetryCountsTest {
    private static final Instant NOW = Instant.parse("2026-12-07T12:00:00Z");
    private final ReactiveExtensionClient client = mock(ReactiveExtensionClient.class);
    private final TelemetryCounts counts = new TelemetryCounts(client, Clock.fixed(NOW, ZoneOffset.UTC), "3.0.47");

    @BeforeEach void empty() {
        when(client.listAll(eq(Qso.class), any(ListOptions.class), any(Sort.class))).thenReturn(Flux.empty());
        when(client.listAll(eq(Card.class), any(ListOptions.class), any(Sort.class))).thenReturn(Flux.empty());
        when(client.listAll(eq(EqslCard.class), any(ListOptions.class), any(Sort.class))).thenReturn(Flux.empty());
    }

    @Test void countsAllRetainedObjectsOnceAndKeepsOverlappingSubsets() {
        var deletedQso = new Qso(); deletedQso.setDeleted(true);
        var voidedEqsl = new EqslCard(); voidedEqsl.setVoided(true);
        when(client.listAll(eq(Qso.class), any(ListOptions.class), any(Sort.class)))
            .thenReturn(Flux.just(new Qso(), deletedQso, new Qso()));
        when(client.listAll(eq(Card.class), any(ListOptions.class), any(Sort.class)))
            .thenReturn(Flux.just(card(true, true), card(true, true), card(true, false), card(false, true), card(false, true)));
        when(client.listAll(eq(EqslCard.class), any(ListOptions.class), any(Sort.class)))
            .thenReturn(Flux.just(new EqslCard(), voidedEqsl));
        var preview = counts.collect("https://site.example").block();
        assertThat(preview.pluginVersion()).isEqualTo("3.0.47");
        assertThat(preview.counts()).isEqualTo(new TelemetryModels.Counts(3, 1, 5, 3, 4, 2, 1));
        assertThat(preview.startedAt()).isEqualTo(NOW);
        assertThat(preview.completedAt()).isEqualTo(NOW);
    }

    @Test void genuinelyEmptyStorageIsZeroButQueryFailureNeverBecomesZero() {
        assertThat(counts.collect("https://site.example").block().counts())
            .isEqualTo(new TelemetryModels.Counts(0, 0, 0, 0, 0, 0, 0));
        when(client.listAll(eq(Card.class), any(ListOptions.class), any(Sort.class)))
            .thenReturn(Flux.error(new IllegalStateException("storage unavailable")));
        assertThatThrownBy(() -> counts.collect("https://site.example").block())
            .isInstanceOf(IllegalStateException.class).hasMessage("storage unavailable");
    }

    @Test void malformedCardStateCannotProducePlausibleTotals() {
        when(client.listAll(eq(Card.class), any(ListOptions.class), any(Sort.class))).thenReturn(Flux.just(new Card()));
        assertThatThrownBy(() -> counts.collect("https://site.example").block())
            .isInstanceOf(IllegalStateException.class).hasMessageContaining("缺少状态");
    }

    private static Card card(boolean deleted, boolean voided) {
        var value = new Card();
        value.setSpec(new Card.Spec("instance", "design", "卡款", List.of(), Card.Stage.MADE,
            false, deleted, null, null, "admin", NOW, "admin", NOW));
        if (voided) { value.setVoiding(new Card.Voiding(1L, "作废", "admin", NOW)); }
        return value;
    }
}
