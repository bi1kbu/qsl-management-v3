package com.bi1kbu.qsl.exportlog;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.bi1kbu.qsl.adif.AdifMapper;
import com.bi1kbu.qsl.adif.AdifParser;
import com.bi1kbu.qsl.api.RequestIdentity;
import com.bi1kbu.qsl.audit.AuditEvent;
import com.bi1kbu.qsl.audit.AuditWriter;
import com.bi1kbu.qsl.importlog.ImportSources;
import com.bi1kbu.qsl.qso.Qso;
import com.bi1kbu.qsl.qso.QsoQuery;
import com.bi1kbu.qsl.qso.QsoSelection;
import com.bi1kbu.qsl.security.AccessControl.Actor;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Mono;

class ExportServiceTest {
    private final QsoSelection selection = mock(QsoSelection.class);
    private final ImportSources sources = mock(ImportSources.class);
    private final AuditWriter audit = mock(AuditWriter.class);
    private final ExportService service = new ExportService(selection, sources, audit);
    private final Actor reader = new Actor("reader", false, false, true);
    private final List<AuditEvent> events = new ArrayList<>();
    private Qso qso;

    @BeforeEach void setup() {
        var document = new AdifParser().parse(("<CALL:6>BG1ABC<QSO_DATE:8>20261023<TIME_ON:4>1234"
            + "<MODE:2>CW<QTH:2>北京<EOR>").getBytes(StandardCharsets.UTF_8), AdifParser.Format.ADI_UTF8);
        var fields = new AdifMapper().mapAll(document, AdifParser.Format.ADI_UTF8).getFirst().fields();
        qso = new Qso();
        qso.setMetadata(RequestIdentity.metadata("qso-a"));
        qso.getMetadata().setVersion(3L);
        Instant old = Instant.parse("2026-10-22T00:00:00Z");
        qso.setSpec(new Qso.Spec("instance-a", "activity-a", fields, "creator", old, "editor", old));
        when(selection.select(eq(reader), eq("instance-a"), isNull(), any(), anyBoolean()))
            .thenAnswer(ignored -> Mono.just(List.of(qso)));
        when(sources.valuesAll(any())).thenReturn(Mono.just(Map.of("qso-a", List.of())));
        when(audit.append(any())).thenAnswer(call -> Mono.fromRunnable(() -> events.add(call.getArgument(0))));
    }

    @Test void previewAndDownloadPreserveCurrentFactsAndAuditActualRange() {
        Qso.Spec before = qso.getSpec();
        var preview = service.preview(reader, "instance-a", request(ExportModels.Format.ADI, null, false)).block();
        var file = service.download(reader, "instance-a", request(ExportModels.Format.ADI, preview.versions(), false)).block();
        assertThat(new String(file.bytes(), StandardCharsets.US_ASCII)).contains("BEIJING", "<TIME_ON:4>1234");
        assertThat(qso.getSpec()).isSameAs(before);
        assertThat(qso.getMetadata().getVersion()).isEqualTo(3L);
        assertThat(events).extracting(AuditEvent::action).containsExactly("PREVIEW_QSO_EXPORT", "DOWNLOAD_QSO_EXPORT");
        assertThat(events).allSatisfy(event -> {
            assertThat(event.actor()).isEqualTo("reader");
            assertThat(event.callsignId()).isEqualTo("instance-a");
            assertThat(event.changes()).contains(new AuditEvent.Change("qsoIds", null, "qso-a"));
        });
    }

    @Test void changedRecordVersionRequiresAnotherPreviewBeforeDownload() {
        var preview = service.preview(reader, "instance-a", request(ExportModels.Format.ADI, null, false)).block();
        qso.getMetadata().setVersion(4L);
        status(() -> service.download(reader, "instance-a",
            request(ExportModels.Format.ADI, preview.versions(), false)).block(), HttpStatus.CONFLICT);
        assertThat(events).hasSize(1);
    }

    @Test void changedFilterMembershipCannotReuseOldPreview() {
        status(() -> service.download(reader, "instance-a", request(ExportModels.Format.ADI,
            List.of(new ExportModels.Version("another-record", 3L)), false)).block(), HttpStatus.CONFLICT);
        assertThat(events).isEmpty();
    }

    @Test void previewAndDownloadUseKeywordEvenForHiddenFilteredRecords() {
        var filters = new ExportModels.Filters(null, null, null, "20m", null, null, "no match", true);
        var query = QsoQuery.of(null, null, null, "20m", null, null, "no match", 1, 100);
        when(selection.select(reader, "instance-a", null, query, true))
            .thenReturn(Mono.error(new ResponseStatusException(HttpStatus.BAD_REQUEST, "筛选范围为空")));
        var request = new ExportModels.Request(ExportModels.Scope.FILTERED, null, filters,
            ExportModels.Format.ADI, List.of(), List.of(new ExportModels.Version("qso-a", 3L)), false);

        status(() -> service.preview(reader, "instance-a", request).block(), HttpStatus.BAD_REQUEST);
        status(() -> service.download(reader, "instance-a", request).block(), HttpStatus.BAD_REQUEST);
        assertThat(events).isEmpty();
    }

    @Test void revokedAccessPreventsPreviewAndDownload() {
        when(selection.select(eq(reader), eq("instance-a"), isNull(), any(), anyBoolean()))
            .thenReturn(Mono.error(new ResponseStatusException(HttpStatus.FORBIDDEN, "失权")));
        status(() -> service.preview(reader, "instance-a", request(ExportModels.Format.ADI, null, false)).block(), HttpStatus.FORBIDDEN);
        status(() -> service.download(reader, "instance-a", request(ExportModels.Format.ADI,
            List.of(new ExportModels.Version("qso-a", 3L)), false)).block(), HttpStatus.FORBIDDEN);
        assertThat(events).isEmpty();
    }

    @Test void auditFailureDoesNotReturnPreviewOrFile() {
        when(audit.append(any())).thenReturn(Mono.error(new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "审计失败")));
        status(() -> service.preview(reader, "instance-a", request(ExportModels.Format.ADI, null, false)).block(), HttpStatus.SERVICE_UNAVAILABLE);
        status(() -> service.download(reader, "instance-a", request(ExportModels.Format.ADX,
            List.of(new ExportModels.Version("qso-a", 3L)), false)).block(), HttpStatus.SERVICE_UNAVAILABLE);
    }

    @Test void temporaryCorrectionChangesOnlyThisOutput() {
        var input = new ExportModels.Request(ExportModels.Scope.FILTERED, null, null, ExportModels.Format.ADI,
            List.of(new ExportModels.Correction("qso-a", "QTH", "PEKING")),
            List.of(new ExportModels.Version("qso-a", 3L)), false);
        var file = service.download(reader, "instance-a", input).block();
        assertThat(new String(file.bytes(), StandardCharsets.US_ASCII)).contains("PEKING");
        assertThat(qso.getSpec().fields().qth()).isEqualTo("北京");
    }

    @Test void omissionAcknowledgementIsRequiredForRetainedInternationalExtensionInAdi() {
        var retained = new com.bi1kbu.qsl.adif.AdifRetainedValues.Value(
            new com.bi1kbu.qsl.adif.AdifDocument.Field("APP_OTHER_TEXT", "原文", "I", Map.of()), null, "I");
        when(sources.valuesAll(any())).thenReturn(Mono.just(Map.of("qso-a", List.of(retained))));
        var preview = service.preview(reader, "instance-a", request(ExportModels.Format.ADI, null, false)).block();
        assertThat(preview.issues()).anyMatch(ExportModels.Issue::omitted);
        status(() -> service.download(reader, "instance-a", request(ExportModels.Format.ADI,
            preview.versions(), false)).block(), HttpStatus.BAD_REQUEST);
        assertThat(service.download(reader, "instance-a", request(ExportModels.Format.ADI,
            preview.versions(), true)).block().bytes()).isNotEmpty();
    }

    @ParameterizedTest
    @EnumSource(value = ExportModels.Format.class, names = {"CABRILLO_RST", "CABRILLO_GRID"})
    void cabrilloPreviewDownloadAndOmissionsUseTheExistingAuditAndVersionChecks(ExportModels.Format format) {
        prepareCabrilloQso();
        var before = qso.getSpec();
        var preview = service.preview(reader, "instance-a", request(format, null, false)).block();
        assertThat(preview.canDownload()).isTrue();
        assertThat(preview.issues()).anyMatch(ExportModels.Issue::omitted);
        status(() -> service.download(reader, "instance-a", request(format, preview.versions(), false)).block(),
            HttpStatus.BAD_REQUEST);
        var file = service.download(reader, "instance-a", request(format, preview.versions(), true)).block();
        assertThat(file.filename()).endsWith("-utc.log");
        assertThat(new String(file.bytes(), StandardCharsets.US_ASCII))
            .contains("START-OF-LOG: 3.0", "CALLSIGN: BI1KBU", "CONTEST: CQ-WW-CW", "QSO:", "END-OF-LOG:");
        assertThat(qso.getSpec()).isSameAs(before);
        assertThat(events).extracting(AuditEvent::action).containsExactly("PREVIEW_QSO_EXPORT", "DOWNLOAD_QSO_EXPORT");
        assertThat(events.getLast().changes()).contains(new AuditEvent.Change("format", null, format.name()));
        qso.getMetadata().setVersion(4L);
        status(() -> service.download(reader, "instance-a", request(format, preview.versions(), true)).block(),
            HttpStatus.CONFLICT);
        assertThat(events).hasSize(2);
    }

    @Test void cabrilloCorrectionsAreTemporaryAndCannotBypassSourcePermissionOrAuditFailure() {
        prepareCabrilloQso();
        var input = new ExportModels.Request(ExportModels.Scope.FILTERED, null, null, ExportModels.Format.CABRILLO_RST,
            List.of(new ExportModels.Correction("qso-a", "STX_STRING", "007")),
            List.of(new ExportModels.Version("qso-a", 3L)), true);
        var file = service.download(reader, "instance-a", input).block();
        assertThat(new String(file.bytes(), StandardCharsets.US_ASCII)).contains("007");
        assertThat(qso.getSpec().fields().details().stx()).isEqualTo(java.math.BigInteger.ONE);
        when(audit.append(any())).thenReturn(Mono.error(new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "审计失败")));
        status(() -> service.download(reader, "instance-a", input).block(), HttpStatus.SERVICE_UNAVAILABLE);
        when(selection.select(eq(reader), eq("instance-a"), isNull(), any(), anyBoolean()))
            .thenReturn(Mono.error(new ResponseStatusException(HttpStatus.FORBIDDEN, "失权")));
        status(() -> service.preview(reader, "instance-a", input).block(), HttpStatus.FORBIDDEN);
        status(() -> service.download(reader, "instance-a", input).block(), HttpStatus.FORBIDDEN);
        assertThat(events).hasSize(1);
    }

    private void prepareCabrilloQso() {
        var document = new AdifParser().parse(("<CALL:5>K1ABC<QSO_DATE:8>20261207<TIME_ON:6>123456"
            + "<STATION_CALLSIGN:6>BI1KBU<CONTEST_ID:8>CQ-WW-CW<MODE:2>CW<FREQ:6>14.025<BAND:3>20m"
            + "<RST_SENT:3>599<RST_RCVD:3>599<STX:1>1<SRX:1>2<MY_GRIDSQUARE:6>OM89DW<GRIDSQUARE:6>FN31PR<EOR>")
            .getBytes(StandardCharsets.US_ASCII), AdifParser.Format.ADI);
        var mapping = new AdifMapper().mapAll(document, AdifParser.Format.ADI).getFirst();
        assertThat(mapping.issues()).isEmpty();
        var prior = qso.getSpec();
        qso.setSpec(new Qso.Spec(prior.callsignId(), prior.activityId(), mapping.fields(), prior.createdBy(),
            prior.createdAt(), prior.updatedBy(), prior.updatedAt()));
    }

    private static ExportModels.Request request(ExportModels.Format format, List<ExportModels.Version> versions,
                                                 boolean acknowledge) {
        return new ExportModels.Request(ExportModels.Scope.FILTERED, null, null, format, List.of(), versions, acknowledge);
    }

    private static void status(Runnable action, HttpStatus status) {
        assertThatThrownBy(action::run).isInstanceOfSatisfying(ResponseStatusException.class,
            error -> assertThat(error.getStatusCode()).isEqualTo(status));
    }
}
