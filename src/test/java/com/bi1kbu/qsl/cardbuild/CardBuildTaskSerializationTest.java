package com.bi1kbu.qsl.cardbuild;

import static org.assertj.core.api.Assertions.assertThat;

import com.bi1kbu.qsl.api.RequestIdentity;
import com.bi1kbu.qsl.card.CardDesign;
import com.bi1kbu.qsl.card.CardImage;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import run.halo.app.infra.utils.JsonUtils;

class CardBuildTaskSerializationTest {
    @Test
    void largestSupportedPreviewRoundTripsThroughHaloJsonMapper() {
        var plan = new ArrayList<CardBuildTask.PlanCard>();
        for (int number = 1; number <= 5000; number++) {
            var hint = new CardBuildTask.QsoHint(UUID.randomUUID().toString(), UUID.randomUUID().toString(),
                "BI1KBU/P", "JA1ABC/P", "2025-10-23", "09:15:00", "SSB", "20m", "14.200");
            plan.add(new CardBuildTask.PlanCard(number, List.of(hint), null));
        }
        var task = new CardBuildTask();
        task.setMetadata(RequestIdentity.metadata("build-size"));
        var stock = new CardBuildTask.StockSnapshot(
            new CardBuildTask.DesignSnapshot("design-a", "design-revision", "QSL",
                new CardDesign.Usages(true, false, false), 1L, new CardImage("picture-a", "/picture-a")),
            new com.bi1kbu.qsl.card.StockModels.DesignInventory("design-a", 5000L, 0, 0, 0, 0, 0, 5000L, 5000L, false));
        task.setSpec(new CardBuildTask.Spec("instance-a", "design-a", CardBuildTask.Scope.SELECTED,
            null, "digest", plan, stock, "alice", null, null));
        task.setAdoptedStock(stock);

        String json = JsonUtils.objectToJson(task);
        var restored = JsonUtils.jsonToObject(json, CardBuildTask.class);

        assertThat(restored.getSpec().plan()).containsExactlyElementsOf(plan);
        assertThat(restored.getSpec().stock()).isEqualTo(stock);
        System.out.println("CardBuildTask 5000-card JSON bytes: "
            + json.getBytes(StandardCharsets.UTF_8).length);
    }
}
