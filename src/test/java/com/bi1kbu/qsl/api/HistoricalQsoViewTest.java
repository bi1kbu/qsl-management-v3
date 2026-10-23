package com.bi1kbu.qsl.api;

import static org.assertj.core.api.Assertions.assertThat;

import com.bi1kbu.qsl.qso.Qso;
import com.bi1kbu.qsl.qso.QsoFields;
import java.time.Instant;
import org.junit.jupiter.api.Test;

class HistoricalQsoViewTest {
    @Test
    void qsoViewPreservesUnknownHistoricalDateAndTimeAsNull() {
        var qso = new Qso();
        qso.setMetadata(RequestIdentity.metadata("qso-history"));
        qso.getMetadata().setVersion(1L);
        qso.setSpec(new Qso.Spec("instance-a", "activity-a", fields(null, null),
            "operator", Instant.EPOCH, "operator", Instant.EPOCH));

        var view = ApiModels.QsoView.from(qso);

        assertThat(view.qsoDate()).isNull();
        assertThat(view.timeOn()).isNull();
    }

    private static QsoFields fields(java.time.LocalDate date, String time) {
        return new QsoFields(date, time, null, null, null, null, null,
            null, null, null, null, null, null, null, null, null, null, null, null, null, null);
    }
}
