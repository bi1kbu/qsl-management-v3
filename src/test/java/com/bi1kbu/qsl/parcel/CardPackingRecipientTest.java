package com.bi1kbu.qsl.parcel;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.bi1kbu.qsl.api.RequestIdentity;
import com.bi1kbu.qsl.card.Card;
import com.bi1kbu.qsl.eyeball.EyeballFields;
import com.bi1kbu.qsl.qso.QsoFields;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Mono;
import run.halo.app.extension.ReactiveExtensionClient;

class CardPackingRecipientTest {
    private final ReactiveExtensionClient client = mock(ReactiveExtensionClient.class);
    private final CardPacking packing = new CardPacking(client);
    private static final Instant NOW = Instant.parse("2026-10-28T00:00:00Z");

    @ParameterizedTest
    @ValueSource(strings = {"JA1M601", "JA1M601/P", "JA1M601/M", "JA1M601/MM", "JA1M601/AM", "JA1M601/QRP", " ja1m601/p "})
    void aCertainMainCallCannotBeReplacedForEitherQslOrOnlineEye(String fullCall) {
        for (boolean eye : List.of(false, true)) {
            var card = card(List.of(snapshot("qso", fullCall)), eye ? fullCall : null);
            stub(card);
            packing.requirePackable("scope", "card", 3L, "JA1M601").block();
            rejected(() -> packing.requirePackable("scope", "card", 3L, "JA9OTHER").block());
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"JA1/BI1M601/P", "JA1/BI1M601", "BI1M601/7/P"})
    void complexCallsRemainAnExplicitManualSelectionWithoutResolveRules(String fullCall) {
        for (boolean eye : List.of(false, true)) {
            stub(card(List.of(snapshot("qso", fullCall)), eye ? fullCall : null));
            // A different manually confirmed main is accepted here; this boundary intentionally uses suggestion only.
            packing.requirePackable("scope", "card", 3L, "JA9MANUAL").block();
        }
    }

    @Test
    void everyQslSnapshotIsCheckedEvenWhenAnEarlierHistoricalCallIsUnknown() {
        stub(card(List.of(snapshot("historical-missing", null), snapshot("known-later", "JA1M601/P")), null));
        rejected(() -> packing.requirePackable("scope", "card", 3L, "JA9OTHER").block());
        packing.requirePackable("scope", "card", 3L, "JA1M601").block();
    }

    private void stub(Card card) { when(client.fetch(eq(Card.class), eq("card"))).thenReturn(Mono.just(card)); }
    private static Card card(List<Card.QsoSnapshot> snapshots, String eyeCall) {
        var card = new Card(); card.setMetadata(RequestIdentity.metadata("card")); card.getMetadata().setVersion(3L);
        card.setSpec(new Card.Spec("scope", "design", "batch", "card", eyeCall == null ? snapshots : List.of(), Card.Stage.MADE, false, false,
            null, null, "maker", NOW, "maker", NOW));
        card.setProduction(new Card.Production(Card.ProductionMethod.HANDWRITTEN, "maker", NOW));
        if (eyeCall != null) { card.setEyeball(new Card.EyeballSnapshot("source", new EyeballFields(
            "BI1M601", eyeCall, "2026-10-28", "00:00", null, null))); }
        return card;
    }
    private static Card.QsoSnapshot snapshot(String id, String call) {
        return new Card.QsoSnapshot(id, "activity", new QsoFields(LocalDate.of(2026, 10, 28), "00:00", "BI1M601", call,
            "SSB", "20m", null, "北京", null, "东京", null, null, null, null, null, null, null, null, null, null, null), null);
    }
    private static void rejected(org.assertj.core.api.ThrowableAssert.ThrowingCallable action) {
        assertThatThrownBy(action).isInstanceOfSatisfying(ResponseStatusException.class,
            error -> org.assertj.core.api.Assertions.assertThat(error.getStatusCode().value()).isEqualTo(409));
    }
}
