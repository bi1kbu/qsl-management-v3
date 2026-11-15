package com.bi1kbu.qsl.migration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.LinkedHashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;
import run.halo.app.extension.Unstructured;

class V2CardSuppressionTest {
    @Test
    void noSendAndStrictNoCardPlaceholderAreQsoConstraintsNotPhysicalCards() {
        var noSend = V2CardSuppression.inspect(card("不发卡", "", "", "" )).orElseThrow();
        assertThat(noSend.reason()).isEqualTo(V2CardSuppression.Reason.NO_SEND);
        assertThat(noSend.sourceQsoId()).isEqualTo("qso-old");
        var noCard = V2CardSuppression.inspect(card("", "", "", " 不创建卡片 ")).orElseThrow();
        assertThat(noCard.reason()).isEqualTo(V2CardSuppression.Reason.NO_CARD);
    }

    @Test
    void remarksOrNameAloneDoNotTurnAnActualCardIntoANonPhysicalRecord() {
        assertThat(V2CardSuppression.inspect(card("实际卡款", "", "", "不创建卡片"))).isEmpty();
        assertThat(V2CardSuppression.inspect(card("", "2026-10-01", "", "不创建卡片"))).isEmpty();
        assertThat(V2CardSuppression.inspect(card("", "", "12:00", "不创建卡片"))).isEmpty();
        assertThat(V2CardSuppression.inspect(card("", "", "", "另有说明"))).isEmpty();
    }

    @Test
    void mixedDesignsMissingQsoAndWrongSourceRemainExplicitProblems() {
        assertThatThrownBy(() -> V2CardSuppression.inspect(card("不发卡,A", "", "", "")))
            .hasMessageContaining("MIXED_PHYSICAL_AND_NO_SEND");
        var source = card("不发卡", "", "", "");
        @SuppressWarnings("unchecked") var spec = (Map<String, Object>) source.getData().get("spec");
        spec.remove("qsoRecordName");
        assertThatThrownBy(() -> V2CardSuppression.inspect(source)).hasMessageContaining("REFERENCE_UNRESOLVED");
        source.getData().put("apiVersion", "other/v1alpha1");
        assertThatThrownBy(() -> V2CardSuppression.inspect(source)).hasMessageContaining("SOURCE_IDENTITY_MISMATCH");
    }

    private static Unstructured card(String version, String date, String time, String note) {
        return new Unstructured(new LinkedHashMap<>(Map.of(
            "apiVersion", V2SourceCatalog.GROUP + "/" + V2SourceCatalog.VERSION,
            "kind", "CardRecord", "metadata", Map.of("name", "no-card-old"),
            "spec", new LinkedHashMap<>(Map.of("qsoRecordName", "qso-old", "cardType", "QSO", "sceneType", "QSO",
                "cardVersion", version, "cardDate", date, "cardTime", time, "businessRemarks", note)))));
    }
}
