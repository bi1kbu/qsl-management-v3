package com.bi1kbu.qsl.card;

import static org.assertj.core.api.Assertions.assertThat;

import com.bi1kbu.qsl.api.RequestIdentity;
import com.bi1kbu.qsl.qso.QsoFields;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.Test;
import run.halo.app.infra.utils.JsonUtils;

class HistoricalCardSnapshotViewTest {
    @Test
    void cardSnapshotViewPreservesUnknownHistoricalDateAndTimeAsNull() {
        var card = new Card();
        card.setMetadata(RequestIdentity.metadata("card-history"));
        card.getMetadata().setVersion(1L);
        var snapshot = new Card.QsoSnapshot("qso-history", "activity-a", fields(), null);
        card.setSpec(new Card.Spec("instance-a", "design-a", "batch-a", "设计",
            List.of(snapshot), Card.Stage.CREATION, false, false, null, null,
            "operator", Instant.EPOCH, "operator", Instant.EPOCH));

        var view = CardModels.CardView.from(card, null).qsoSnapshots().getFirst();

        assertThat(view.qsoDate()).isNull();
        assertThat(view.timeOn()).isNull();
    }

    @Test
    void snapshotSavedDuringUnreleasedSourceFlagSliceRemainsReadable() throws Exception {
        var mapper = JsonUtils.mapper();
        var json = (com.fasterxml.jackson.databind.node.ObjectNode) mapper.valueToTree(
            new Card.QsoSnapshot("qso-history", "activity-a", fields(), null));
        json.put("historicalSource", true);

        var persisted = mapper.treeToValue(json, Card.QsoSnapshot.class);
        var view = CardModels.QsoSnapshotView.from(persisted);

        assertThat(persisted.fields()).isEqualTo(fields());
        assertThat(view.qsoDate()).isNull();
        assertThat(mapper.valueToTree(persisted).has("historicalSource")).isFalse();
        assertThat(mapper.valueToTree(view).has("historicalSource")).isFalse();
    }

    private static QsoFields fields() {
        return new QsoFields(null, null, null, null, null, null, null,
            null, null, null, null, null, null, null, null, null, null, null, null, null, null);
    }
}
