package com.bi1kbu.qsl.exportcsv;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.bi1kbu.qsl.api.RequestIdentity;
import com.bi1kbu.qsl.audit.AuditEvent;
import com.bi1kbu.qsl.audit.AuditWriter;
import com.bi1kbu.qsl.eyeball.EyeballExchange;
import com.bi1kbu.qsl.eyeball.EyeballFields;
import com.bi1kbu.qsl.eyeball.EyeballModels;
import com.bi1kbu.qsl.eyeball.EyeballService;
import com.bi1kbu.qsl.qso.Qso;
import com.bi1kbu.qsl.qso.QsoDetails;
import com.bi1kbu.qsl.qso.QsoFields;
import com.bi1kbu.qsl.qso.QsoQuery;
import com.bi1kbu.qsl.qso.QsoSelection;
import com.bi1kbu.qsl.received.ReceivedItem;
import com.bi1kbu.qsl.received.ReceivedModels;
import com.bi1kbu.qsl.received.ReceivedQuery;
import com.bi1kbu.qsl.received.ReceivedService;
import com.bi1kbu.qsl.security.AccessControl.Actor;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Mono;
import tools.jackson.databind.json.JsonMapper;

class RecordCsvServiceTest {
    private final QsoSelection qsos = mock(QsoSelection.class);
    private final ReceivedService received = mock(ReceivedService.class);
    private final EyeballService eyeballs = mock(EyeballService.class);
    private final AuditWriter audit = mock(AuditWriter.class);
    private final RecordCsvService service = new RecordCsvService(qsos, received, eyeballs, new CsvExports(audit));
    private final Actor reader = new Actor("reader", false, false, true);
    private final QsoQuery qsoQuery = QsoQuery.page(1, 100).ordered("CALL", "ASC");
    private final ReceivedQuery receivedQuery = ReceivedQuery.of(null, null, "bg4abc/P", null, null, null, 1, 100);
    private final Instant time = Instant.parse("2026-12-07T12:30:00Z");

    @BeforeEach
    void setup() {
        when(audit.append(any())).thenReturn(Mono.empty());
        when(qsos.requireExportRead(reader, "a", false)).thenReturn(Mono.empty());
        when(received.requireExportRead(reader, "a", false)).thenReturn(Mono.empty());
        when(eyeballs.requireExportRead(reader, "a")).thenReturn(Mono.empty());
    }

    @Test
    void qsoCsvPreservesCurrentChineseFixedDetailsAndUnknownFieldsWithoutAdifConversion() {
        var qso = qso();
        when(qsos.select(reader, "a", null, qsoQuery, false)).thenReturn(Mono.just(List.of(qso)));
        var file = service.qsos(reader, "a", qsoQuery, false).block();
        String text = text(file);
        assertThat(text).startsWith("\uFEFF\"通联编号\"").contains("\"qso-a\",\"a\",\"activity-a\",\"周末通联\"");
        assertThat(text).contains("\"BI1AAA/P\",\"BG4ABC/MM\",\"BG4ABC\"", "\"北京\"", "\"普通中文\"", "\"Independent international\"");
        assertThat(text).contains("\"14.074\"", "\"通联评论\"", "\"结束时间（UTC）\"");
        assertThat(text).doesNotContain("BEI JING", "PRIVATE_RAW", "creationDigest", "2026-12-07T00:00:00Z");
        verify(qsos).requireExportRead(reader, "a", false);
        verify(audit).append(org.mockito.ArgumentMatchers.argThat(event -> event.callsignId().equals("a")
            && event.changes().contains(new AuditEvent.Change("recordIds", null, "qso-a"))));
    }

    @Test
    void qsoWithoutOptionalDetailsKeepsTheSameColumns() {
        var qso = qso();
        var f = qso.getSpec().fields();
        var s = qso.getSpec();
        qso.setSpec(new Qso.Spec(s.callsignId(), s.activityId(), new QsoFields(f.qsoDate(), null, f.stationCallsign(), f.call(),
            f.mode(), f.band(), f.freq(), f.myCity(), null, null, null, null, null, null, null, null, null, null, null, null, null),
            s.createdBy(), s.createdAt(), s.updatedBy(), s.updatedAt()));
        when(qsos.select(reader, "a", null, qsoQuery, false)).thenReturn(Mono.just(List.of(qso)));
        assertThat(text(service.qsos(reader, "a", qsoQuery, false).block())).contains("\"2026-12-07\",\"\",\"BI1AAA/P\"");
    }

    @Test
    void receivedCsvUsesOneSummaryRowIncludingImageCountButNoDetailNotesOrMailContent() {
        when(received.selectForExport(reader, "a", receivedQuery, false, "DATE", "ASC"))
            .thenReturn(Mono.just(List.of(receivedRow())));
        String text = text(service.receivedItems(reader, "a", receivedQuery, false, "DATE", "ASC").block());
        assertThat(text).contains("\"R-000001\"", "\"QSL\"", "\"BG4ABC/P\"", "\"图片数量\"", "\"QSO\",\"2\"");
        assertThat(text).doesNotContain("收到实物备注", "邮件", "token", "imageHistory");
        verify(received).requireExportRead(reader, "a", false);
    }

    @Test
    void eyeballCsvKeepsOneRegistrationPerRowAndPreservesUnknownOfflineGiving() {
        var offline = new EyeballExchange.Offline("现场交流", EyeballExchange.Giving.GIVEN, EyeballExchange.Giving.UNKNOWN, "登记原文");
        var record = new EyeballModels.View("eye-a", "a", 1L, null,
            new EyeballFields("BI1AAA/P", "BG4ABC/MM", "2026-12-07", null, "北京", "留言"),
            "reader", time, "reader", time, false, EyeballExchange.Kind.OFFLINE, offline, null);
        when(eyeballs.selectForExport(reader, "a", EyeballExchange.Kind.OFFLINE, "ASC"))
            .thenReturn(Mono.just(List.of(record)));
        String text = text(service.eyeballExchanges(reader, "a", EyeballExchange.Kind.OFFLINE, "ASC").block());
        assertThat(text).contains("\"eye-a\",\"a\",\"OFFLINE\"", "\"2026-12-07\",\"\",\"北京\"",
            "\"现场交流\",\"GIVEN\",\"UNKNOWN\",\"登记原文\"");
        verify(eyeballs).requireExportRead(reader, "a");
    }

    @Test
    void allThreeExportsRefuseWhenAccessWasLostAfterSelection() {
        var denied = Mono.<Void>error(new ResponseStatusException(HttpStatus.FORBIDDEN, "授权已失效"));
        when(qsos.select(reader, "a", null, qsoQuery, false)).thenReturn(Mono.just(List.of(qso())));
        when(qsos.requireExportRead(reader, "a", false)).thenReturn(denied);
        status(403, () -> service.qsos(reader, "a", qsoQuery, false).block());
        when(received.selectForExport(reader, "a", receivedQuery, false, null, null)).thenReturn(Mono.just(List.of(receivedRow())));
        when(received.requireExportRead(reader, "a", false)).thenReturn(denied);
        status(403, () -> service.receivedItems(reader, "a", receivedQuery, false, null, null).block());
        when(eyeballs.selectForExport(reader, "a", null, null)).thenReturn(Mono.just(List.of()));
        when(eyeballs.requireExportRead(reader, "a")).thenReturn(denied);
        status(403, () -> service.eyeballExchanges(reader, "a", null, null).block());
        verifyNoInteractions(audit);
    }

    @Test
    void anAuditFailurePreventsReturningTheCsvFile() {
        when(qsos.select(reader, "a", null, qsoQuery, false)).thenReturn(Mono.just(List.of(qso())));
        var failure = new IllegalStateException("audit unavailable");
        when(audit.append(any())).thenReturn(Mono.error(failure));
        assertThatThrownBy(() -> service.qsos(reader, "a", qsoQuery, false).block()).isSameAs(failure);
    }

    private Qso qso() {
        var details = JsonMapper.builder().build().readValue("""
            {"comment":"普通中文","commentIntl":"Independent international","freqRx":7.05,"srx":123,"myAntennaLength":12.5}
            """, QsoDetails.class);
        var qso = new Qso();
        qso.setMetadata(RequestIdentity.metadata("qso-a"));
        qso.setActivityName("周末通联");
        qso.setCreationDigest("PRIVATE_RAW");
        qso.setSpec(new Qso.Spec("a", "activity-a", new QsoFields(LocalDate.of(2026, 12, 7), "12:30", "BI1AAA/P",
            "BG4ABC/MM", "FT8", "20m", new BigDecimal("14.074"), "北京", null, null, null, null,
            null, null, null, null, new BigDecimal("50"), null, null, null, null, details), "reader", time, "reader", time));
        return qso;
    }
    private ReceivedModels.Summary receivedRow() {
        return new ReceivedModels.Summary("received-a", "a", 1L, 1L, "R-000001", ReceivedItem.Kind.QSL,
            "BG4ABC/P", "2026-12-07", null, "reader", time, "reader", time, false, false, 2, "QSO", false);
    }
    private static String text(CsvExports.File file) { return new String(file.bytes(), StandardCharsets.UTF_8); }
    private static void status(int code, Runnable action) {
        assertThatThrownBy(action::run).isInstanceOfSatisfying(ResponseStatusException.class,
            error -> assertThat(error.getStatusCode().value()).isEqualTo(code));
    }
}
