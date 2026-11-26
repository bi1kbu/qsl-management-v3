package com.bi1kbu.qsl.migration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.bi1kbu.qsl.application.CardApplication;
import com.bi1kbu.qsl.card.CardDesign;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class V2MigrationReviewTest {
    private static final CardDesign.Usages ALL = new CardDesign.Usages(true, true, true);
    private static final String RECEIVED = "received";

    @Test
    void firstReviewCannotSkipStepsOrUseUnreviewedFieldsFromTheSameRequest() {
        var preview = preview(false);
        var input = values();
        assertThatThrownBy(() -> V2MigrationReview.save(null, V2MigrationReview.Step.TARGET, input, preview))
            .hasMessageContaining("前面的核对步骤");
        var scope = V2MigrationReview.save(null, V2MigrationReview.Step.SCOPE, input, preview);
        assertThat(scope.values().callsign()).isNull();
        assertThat(scope.values().designs()).isNull();
        assertThat(scope.values().receivedLinks()).isNull();
        assertThat(scope.values().confirmSnapshots()).isFalse();
        assertThat(scope.confirmedSteps()).containsExactly(V2MigrationReview.Step.SCOPE);
        assertThat(scope.nextStep()).isEqualTo(V2MigrationReview.Step.TARGET);
        assertThatThrownBy(() -> V2MigrationReview.save(scope, V2MigrationReview.Step.FINAL, input, preview))
            .hasMessageContaining("前面的核对步骤");
    }

    @ParameterizedTest
    @ValueSource(strings = {"target", "qso", "usages", "stock", "order", "link"})
    void modifyingSavedValuesInvalidatesOnlyTheirConfirmedDependencies(String change) {
        var preview = preview(false);
        var complete = complete(preview);
        var before = complete.values();
        var designs = before.designs();
        var links = before.receivedLinks();
        String call = before.callsign();
        String qso = before.confirmedQsoStationCallsign();
        var step = V2MigrationReview.Step.DESIGNS;
        switch (change) {
            case "target" -> { call = "BI2NEW"; step = V2MigrationReview.Step.TARGET; }
            case "qso" -> { qso = "BI1OWN/M"; step = V2MigrationReview.Step.TARGET; }
            case "usages" -> designs = Map.of("A", design(new CardDesign.Usages(false, false, false), null, 1), "B", designs.get("B"));
            case "stock" -> designs = Map.of("A", design(ALL, 6L, 1), "B", designs.get("B"));
            case "order" -> designs = Map.of("A", design(ALL, null, 3), "B", designs.get("B"));
            case "link" -> { links = Map.of(RECEIVED, new V2ReceivedLinkPlanning.Choice("card-B")); step = V2MigrationReview.Step.LINKS; }
            default -> throw new IllegalArgumentException(change);
        }
        var input = new V2MigrationReview.Values(call, qso, designs, links, true, true);
        var changed = V2MigrationReview.save(complete, step, input, preview);
        assertThat(changed.confirmedSteps()).doesNotContain(V2MigrationReview.Step.FINAL);
        assertThat(changed.values().confirmSnapshots()).isFalse();
        assertThat(changed.values().confirmIgnored()).isTrue();
        if (change.equals("order")) {
            assertThat(changed.confirmedSteps()).doesNotContain(V2MigrationReview.Step.LINKS);
            assertThat(changed.nextStep()).isEqualTo(V2MigrationReview.Step.LINKS);
            assertThat(changed.values().receivedLinks()).isEqualTo(before.receivedLinks());
            assertThatThrownBy(() -> V2MigrationReview.save(changed, V2MigrationReview.Step.FINAL, input, preview))
                .hasMessageContaining("前面的核对步骤");
            var reviewed = V2MigrationReview.save(changed, V2MigrationReview.Step.LINKS, input, preview);
            assertThat(reviewed.nextStep()).isEqualTo(V2MigrationReview.Step.FINAL);
        } else {
            assertThat(changed.confirmedSteps()).contains(V2MigrationReview.Step.LINKS);
            assertThat(changed.nextStep()).isEqualTo(V2MigrationReview.Step.FINAL);
        }
    }

    @Test
    void resavingUnchangedStepsPreservesConfirmationAndIgnoresUnrelatedRequestFields() {
        var preview = preview(false);
        var complete = complete(preview);
        var input = new V2MigrationReview.Values(complete.values().callsign(), complete.values().confirmedQsoStationCallsign(),
            Map.of("unrelated", design(ALL, 20L, 0)), Map.of(), false, false);
        var repeated = V2MigrationReview.save(complete, V2MigrationReview.Step.TARGET, input, preview);
        assertThat(repeated).isEqualTo(complete);
    }

    @Test
    void targetAndScopeRequireExplicitValidReview() {
        var preview = preview(false);
        var empty = new V2MigrationReview.Values(null, null, null, null, null, null);
        assertThat(empty.confirmIgnored()).isFalse();
        assertThat(empty.confirmSnapshots()).isFalse();
        assertThatThrownBy(() -> V2MigrationReview.save(null, V2MigrationReview.Step.SCOPE, empty, preview))
            .hasMessageContaining("排除结果");
        var beforeFinal = until(V2MigrationReview.Step.LINKS, preview);
        assertThatThrownBy(() -> V2MigrationReview.save(beforeFinal, V2MigrationReview.Step.FINAL, empty, preview))
            .hasMessageContaining("卡面快照");
        var scope = V2MigrationReview.save(null, V2MigrationReview.Step.SCOPE, values(), preview);
        assertThatThrownBy(() -> V2MigrationReview.save(scope, V2MigrationReview.Step.TARGET, empty, preview))
            .hasMessageContaining("目标主呼号");
        var invalid = new V2MigrationReview.Values("BI1OWN/P", null, null, null, false, false);
        assertThatThrownBy(() -> V2MigrationReview.save(scope, V2MigrationReview.Step.TARGET, invalid, preview))
            .hasMessageContaining("字母和数字");
        var normalized = V2MigrationReview.save(scope, V2MigrationReview.Step.TARGET,
            new V2MigrationReview.Values(" bi1own ", null, null, null, false, false), preview);
        assertThat(normalized.values().callsign()).isEqualTo("BI1OWN");
        assertThat(normalized.values().confirmedQsoStationCallsign()).isNull();
    }

    @Test
    void designReviewRejectsWrongIdentitiesInvalidStockAndUsesActualReservationType() {
        var preview = preview(true);
        var draft = until(V2MigrationReview.Step.TARGET, preview);
        assertThatThrownBy(() -> V2MigrationReview.save(draft, V2MigrationReview.Step.DESIGNS,
            new V2MigrationReview.Values(null, null, Map.of(), null, false, false), preview))
            .hasMessageContaining("当前来源不一致");
        for (Long blanks : List.of(-1L, 0L, Long.MAX_VALUE)) {
            var choices = Map.of("A", design(ALL, blanks, 1), "B", design(ALL, null, 2));
            assertThatThrownBy(() -> V2MigrationReview.save(draft, V2MigrationReview.Step.DESIGNS,
                new V2MigrationReview.Values(null, null, choices, null, false, false), preview))
                .hasMessageContaining("库存核对未通过");
        }
        var wrongUse = Map.of("A", design(new CardDesign.Usages(false, true, true), 1L, 1), "B", design(ALL, null, 2));
        assertThatThrownBy(() -> V2MigrationReview.save(draft, V2MigrationReview.Step.DESIGNS,
            new V2MigrationReview.Values(null, null, wrongUse, null, false, false), preview))
            .hasMessageContaining("申请预占");
        var exact = Map.of("A", design(ALL, 1L, 1), "B", design(ALL, null, 2));
        var saved = V2MigrationReview.save(draft, V2MigrationReview.Step.DESIGNS,
            new V2MigrationReview.Values(null, null, exact, null, false, false), preview);
        assertThat(V2MigrationReview.stocks(preview, saved).get("A").availableCards()).isZero();
        assertThat(V2MigrationReview.stocks(preview, saved).get("A").targetTotal()).isEqualTo(2L);
    }

    @Test
    void linksRequireARealCandidateOrAnExplicitUnlinkedChoice() {
        var preview = preview(false);
        var draft = until(V2MigrationReview.Step.DESIGNS, preview);
        var unselected = new V2MigrationReview.Values(null, null, null, Map.of(), false, false);
        assertThatThrownBy(() -> V2MigrationReview.save(draft, V2MigrationReview.Step.LINKS, unselected, preview))
            .hasMessageContaining("尚未核对完成");
        var invalid = new V2MigrationReview.Values(null, null, null,
            Map.of(RECEIVED, new V2ReceivedLinkPlanning.Choice("another-card")), false, false);
        assertThatThrownBy(() -> V2MigrationReview.save(draft, V2MigrationReview.Step.LINKS, invalid, preview))
            .hasMessageContaining("原关联候选");
        var explicit = new V2MigrationReview.Values(null, null, null,
            Map.of(RECEIVED, new V2ReceivedLinkPlanning.Choice(null)), false, false);
        var saved = V2MigrationReview.save(draft, V2MigrationReview.Step.LINKS, explicit, preview);
        assertThat(saved.nextStep()).isEqualTo(V2MigrationReview.Step.FINAL);
        assertThat(saved.values().receivedLinks()).containsEntry(RECEIVED, new V2ReceivedLinkPlanning.Choice(null));
        assertThatThrownBy(() -> V2MigrationReview.save(saved, V2MigrationReview.Step.FINAL, explicit, preview))
            .hasMessageContaining("卡面快照");
    }

    private static V2MigrationReview.Draft complete(V2MigrationPreview.Preview preview) {
        return until(V2MigrationReview.Step.FINAL, preview);
    }

    private static V2MigrationReview.Draft until(V2MigrationReview.Step last, V2MigrationPreview.Preview preview) {
        V2MigrationReview.Draft draft = null;
        for (var step : V2MigrationReview.Step.values()) {
            draft = V2MigrationReview.save(draft, step, values(), preview);
            if (step == last) { break; }
        }
        return draft;
    }

    private static V2MigrationReview.Values values() {
        return new V2MigrationReview.Values("BI1OWN", "BI1OWN/P",
            Map.of("A", design(ALL, null, 1), "B", design(ALL, null, 2)),
            Map.of(RECEIVED, new V2ReceivedLinkPlanning.Choice("card-A")), true, true);
    }

    private static V2MigrationTargets.DesignChoice design(CardDesign.Usages usages, Long blank, int order) {
        return new V2MigrationTargets.DesignChoice(usages, blank, order);
    }

    private static V2MigrationPreview.Preview preview(boolean reservation) {
        var applications = new ArrayList<V2MigrationPreview.ApplicationRow>();
        if (reservation) {
            var plan = new V2ApplicationDisposition.Entry(new V2SourceReader.SourceName("QslCardRequest", "request"),
                CardApplication.State.APPROVED, CardApplication.State.APPROVED, List.of(),
                List.of(new V2ApplicationDisposition.UncreatedItem("qso", "A")), List.of());
            applications.add(new V2MigrationPreview.ApplicationRow(plan, null));
        }
        long reserved = reservation ? 1 : 0;
        var first = new V2MigrationPreview.PhysicalCard("card-A", "card", "A", "A");
        var second = new V2MigrationPreview.PhysicalCard("card-B", "card", "B", "B");
        return new V2MigrationPreview.Preview("UTC", "Asia/Shanghai", Map.of(), List.of(), null, Map.of(),
            new V2MigrationPreview.Counts(1, 1, 2L, 0L, 0L, true),
            List.of(new V2MigrationPreview.DesignRow("A", "A", 1, ALL, 10L, 1L, reserved,
                    V2StockReconciliation.reconcile(10L, 1L, reserved, null)),
                new V2MigrationPreview.DesignRow("B", "B", 2, ALL, 10L, 1L, 0L,
                    V2StockReconciliation.reconcile(10L, 1L, 0L, null))),
            List.of(), List.of(first, second), null,
            List.of(new V2MigrationPreview.ReceivedLink(RECEIVED, List.of(first, second), List.of(), null,
                V2ReceivedLinkPlanning.PendingReason.CHOICE_REQUIRED, List.of())), applications, List.of());
    }
}
