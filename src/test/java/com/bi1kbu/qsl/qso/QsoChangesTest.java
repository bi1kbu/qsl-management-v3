package com.bi1kbu.qsl.qso;

import static org.assertj.core.api.Assertions.assertThat;

import com.bi1kbu.qsl.audit.AuditEvent;
import com.bi1kbu.qsl.api.RequestIdentity;
import java.math.BigDecimal;
import java.time.LocalDate;
import org.junit.jupiter.api.Test;
import run.halo.app.infra.utils.JsonUtils;

class QsoChangesTest {
    @Test
    void missingHistoricalDateAndTimeAreSafeForDigestAndAuditChanges() {
        var missing = new QsoFields(null, null, null, null, null, null, null,
            null, null, null, null, null, null, null, null, null, null, null, null, null, null);
        var supplied = new QsoFields(LocalDate.of(2026, 10, 22), "12:34", null, null, null,
            null, null, null, null, null, null, null, null, null, null, null, null, null, null, null, null);

        assertThat(QsoChanges.creationDigest(missing)).isNotBlank();
        assertThat(QsoChanges.between(missing, supplied)).extracting(AuditEvent.Change::field)
            .contains("qsoDate", "timeOn");
        assertThat(QsoChanges.between(supplied, missing)).filteredOn(change ->
            change.field().equals("qsoDate") || change.field().equals("timeOn"))
            .allSatisfy(change -> assertThat(change.after()).isNull());
    }

    @Test
    void oldPersistedFieldsRemainUnknownAndKeepTheOriginalCreateDigest() {
        var fields = JsonUtils.jsonToObject("""
            {"qsoDate":"2026-10-18","timeOn":"12:34","stationCallsign":"BI1KBU/P",
            "call":"BG4ABC","mode":"SSB","band":"20m","freq":14.074000,
            "myCity":"北京","myGridsquare":null,"qth":"上海","address":null,"gridsquare":null}
            """, QsoFields.class);

        assertThat(fields.callSubject()).isNull();
        assertThat(fields.myRig()).isNull();
        assertThat(fields.txPwr()).isNull();
        assertThat(fields.rxPwr()).isNull();
        assertThat(QsoChanges.creationDigest(fields)).isEqualTo(RequestIdentity.digest(
            "2026-10-18", "12:34", "BI1KBU/P", "BG4ABC", "SSB", "20m", "14.074",
            "北京", null, "上海", null, null));
    }

    @Test
    void digestAndAuditIncludeAllNewFieldsAndNormalizePowerScale() {
        var original = equipment("5.000", "0.00");
        var equivalent = equipment("5", "0");
        assertThat(QsoChanges.creationDigest(original)).isEqualTo(QsoChanges.creationDigest(equivalent));
        assertThat(QsoChanges.between(original, equivalent)).isEmpty();
        var legacy = new QsoFields(original.qsoDate(), original.timeOn(), original.stationCallsign(),
            original.call(), original.mode(), original.band(), original.freq(), original.myCity(),
            original.myGridsquare(), original.qth(), original.address(), original.gridsquare(),
            null, null, null, null, null, null, null, null, null);
        assertThat(QsoChanges.creationDigest(original)).isNotEqualTo(QsoChanges.creationDigest(legacy));
        assertThat(QsoChanges.between(legacy, original)).extracting(change -> change.field())
            .containsExactly("callSubject", "myRig", "myAntenna", "myFeedline", "txPwr", "rig", "antenna", "feedline", "rxPwr");
        assertThat(QsoChanges.between(original, legacy)).allMatch(change -> change.after() == null);
    }

    private static QsoFields equipment(String tx, String rx) {
        return new QsoFields(LocalDate.of(2026, 10, 18), "12:34", "BI1KBU/P", "BG4ABC",
            "SSB", "20m", new BigDecimal("14.074000"), "北京", null, "上海", null, null,
            "BG4ABC", "设备甲", "天线甲", "馈线甲", new BigDecimal(tx),
            "设备乙", "天线乙", "馈线乙", new BigDecimal(rx));
    }
}
