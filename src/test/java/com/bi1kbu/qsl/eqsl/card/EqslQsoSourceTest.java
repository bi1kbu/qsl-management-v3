package com.bi1kbu.qsl.eqsl.card;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.bi1kbu.qsl.api.RequestIdentity;
import com.bi1kbu.qsl.backup.QslMaintenance;
import com.bi1kbu.qsl.callsign.CallsignInstance;
import com.bi1kbu.qsl.callsign.CallsignService;
import com.bi1kbu.qsl.qso.Qso;
import com.bi1kbu.qsl.qso.QsoFields;
import com.bi1kbu.qsl.qso.QsoOperations;
import com.bi1kbu.qsl.security.AccessControl.Actor;
import java.time.Instant;
import java.time.LocalDate;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Mono;
import run.halo.app.extension.ReactiveExtensionClient;

class EqslQsoSourceTest {
    final ReactiveExtensionClient client = mock(ReactiveExtensionClient.class);
    final CallsignService callsigns = mock(CallsignService.class);
    final Actor actor = new Actor("operator", false, false, true);
    final QsoOperations operations = new QsoOperations(new QslMaintenance());
    final EqslQsoSource source = new EqslQsoSource(client, callsigns, operations);
    Qso qso;
    @BeforeEach void prepare() {
        operations.indexesReady(); qso = qso("scope", null);
        when(callsigns.requireAccessible(actor, "scope")).thenReturn(Mono.just(new CallsignInstance()));
        when(client.fetch(eq(Qso.class), anyString())).thenAnswer(call -> Mono.justOrEmpty(qso));
    }
    @Test void paperSuppressionDoesNotPreventElectronicSnapshotOrAlterFullCallsignsAndUtcTime() {
        qso.setCardSuppressed(true);
        var snapshot = source.read(actor, "scope", "qso").block();
        assertThat(snapshot.data().stationCallsign()).isEqualTo("BI1KBU/P");
        assertThat(snapshot.data().call()).isEqualTo("BG1TEST/M");
        assertThat(snapshot.data().qsoDate()).isEqualTo("2026-11-24"); assertThat(snapshot.data().timeOn()).isEqualTo("03:04:05");
        assertThat(snapshot.data().cardSuppressed()).isTrue();
    }
    @ParameterizedTest @ValueSource(strings = {"station", "counterpart", "date", "time", "revision"})
    void formalCardRejectsMissingRequiredFactsInsteadOfFillingThem(String missing) {
        qso = qso("scope", missing);
        assertThatThrownBy(() -> source.read(actor, "scope", "qso").block()).isInstanceOf(EqslQsoSource.SourceChanged.class);
    }
    @Test void absentDeletedAndCrossInstanceSourcesAreExplicitlyUnavailable() {
        qso = null;
        assertThatThrownBy(() -> source.read(actor, "scope", "qso").block()).isInstanceOf(EqslQsoSource.SourceChanged.class);
        qso = qso("other", null);
        assertThatThrownBy(() -> source.read(actor, "scope", "qso").block()).isInstanceOf(EqslQsoSource.SourceChanged.class);
        qso = qso("scope", null); qso.setDeleted(true);
        assertThatThrownBy(() -> source.read(actor, "scope", "qso").block()).isInstanceOf(EqslQsoSource.SourceChanged.class);
    }
    @Test void staleSnapshotAndRevokedReadNeverCommit() {
        var snapshot = source.read(actor, "scope", "qso").block(); var committed = new AtomicBoolean();
        qso.setBusinessRevision("new-revision");
        assertThatThrownBy(() -> source.verifyAndCommit(actor, "scope", snapshot, () -> {
            committed.set(true); return Mono.just(true);
        }).block()).isInstanceOf(EqslQsoSource.SourceChanged.class);
        assertThat(committed).isFalse();
        when(callsigns.requireAccessible(actor, "scope")).thenReturn(Mono.error(new ResponseStatusException(HttpStatus.FORBIDDEN, "读取权限已撤销")));
        assertThatThrownBy(() -> source.read(actor, "scope", "qso").block()).isInstanceOf(ResponseStatusException.class);
    }
    private static Qso qso(String scope, String missing) {
        var fields = new QsoFields("date".equals(missing) ? null : LocalDate.of(2026, 11, 24), "time".equals(missing) ? null : "03:04:05",
            "station".equals(missing) ? null : "BI1KBU/P", "counterpart".equals(missing) ? null : "BG1TEST/M", "SSB", "20m",
            null, null, null, null, null, null, null, null, null, null, null, null, null, null, null);
        var value = new Qso(); value.setMetadata(RequestIdentity.metadata("qso")); value.getMetadata().setVersion(1L);
        value.setSpec(new Qso.Spec(scope, "activity", fields, "operator", Instant.EPOCH, "operator", Instant.EPOCH));
        value.setBusinessRevision("revision".equals(missing) ? null : "revision"); return value;
    }
}
