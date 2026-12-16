package com.bi1kbu.qsl.card;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.bi1kbu.qsl.api.RequestIdentity;
import com.bi1kbu.qsl.audit.AuditEvent;
import com.bi1kbu.qsl.audit.AuditWriter;
import com.bi1kbu.qsl.callsign.CallsignInstance;
import com.bi1kbu.qsl.callsign.CallsignService;
import com.bi1kbu.qsl.eqsl.card.EqslCard;
import com.bi1kbu.qsl.eqsl.send.EqslSendAttempt;
import com.bi1kbu.qsl.exportcsv.CsvExports;
import com.bi1kbu.qsl.eyeball.EyeballActivity;
import com.bi1kbu.qsl.eyeball.EyeballExchange;
import com.bi1kbu.qsl.eyeball.EyeballFields;
import com.bi1kbu.qsl.qso.QsoFields;
import com.bi1kbu.qsl.security.AccessControl.Actor;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Mono;

class CardCsvExportServiceTest {
    private final Actor actor = new Actor("reader", false, false, true);
    private final CardRecordsQuery records = mock(CardRecordsQuery.class);
    private final PreissuedCardService preissued = mock(PreissuedCardService.class);
    private final CardImageService images = mock(CardImageService.class);
    private final CallsignService callsigns = mock(CallsignService.class);
    private final AuditWriter audit = mock(AuditWriter.class);
    private final CardCsvExportService service = new CardCsvExportService(records, preissued, images, callsigns, new CsvExports(audit));
    private final CardQuery filter = CardQuery.page(1, 100);

    @BeforeEach void setup() {
        when(records.requireExportRead(eq(actor), eq("scope"), anyBoolean(), anyList())).thenReturn(Mono.empty());
        when(audit.append(any())).thenReturn(Mono.empty());
    }

    @Test void onePaperCardKeepsAllSnapshotAssociationsInOneRowAndDoesNotInventMissingDates() {
        var record = CardExportRecord.Paper.from(paper(), CardQuery.Delivery.RECEIVED);
        select(record, CardRecordsQuery.Form.PAPER);
        String csv = download(CardRecordsQuery.Form.PAPER);
        assertThat(csv.lines()).hasSize(2);
        assertThat(csv).contains("card", "scope", "BI1AAA/MM", "BG1ABC/P", "2026-10-01", "2026-12-01", "RECEIVED",
            "qso-1; qso-2; qso-3", "activity", "活动", "创建时间（UTC）", "卡面快照通联编号", "当前关联通联编号");
        assertThat(csv).doesNotContain("private-note", "private-address", "private mail");
        var event = ArgumentCaptor.forClass(AuditEvent.class);
        verify(audit).append(event.capture());
        assertThat(event.getValue().changes()).contains(new AuditEvent.Change("count", null, "1"),
            new AuditEvent.Change("recordIds", null, "card"));
        verify(records).requireExportRead(actor, "scope", false, List.of(record));
    }

    @Test void releasedPaperKeepsSnapshotIdsButEndsCurrentAssociationAndEyeballKeepsItsActivity() {
        var card = paper(); var old = card.getSpec();
        card.setSpec(new Card.Spec(old.callsignId(), old.cardDesignId(), old.designName(), old.qsoSnapshots(),
            Card.Stage.CREATION, true, false, null, null, old.createdBy(), old.createdAt(), old.updatedBy(), old.updatedAt()));
        var record = CardExportRecord.Paper.from(card, CardQuery.Delivery.UNPACKED);
        assertThat(record.snapshotQsoIds()).containsExactly("qso-1", "qso-2", "qso-3");
        assertThat(record.currentQsoIds()).isEmpty();
        card.setEyeball(new Card.EyeballSnapshot("exchange-original",
            new EyeballFields("BI1AAA/P", "BG1ABC/MM", "2026-12-07", "12:00:00", null, "private message"),
            EyeballExchange.Kind.OFFLINE, "交换场合", new EyeballActivity.Snapshot("eye-activity", "眼球活动")));
        record = CardExportRecord.Paper.from(card, CardQuery.Delivery.UNPACKED);
        assertThat(record.snapshotExchangeId()).isEqualTo("exchange-original");
        assertThat(record.currentExchangeId()).isNull();
        select(record, CardRecordsQuery.Form.PAPER);
        assertThat(download(CardRecordsQuery.Form.PAPER)).contains("眼球活动", "eye-activity", "交换场合", "exchange-original")
            .doesNotContain("private message");
    }

    @Test void electronicExportsSavedImageAddressAndPreservesFailedAttemptAlongsidePriorAcceptance() {
        var record = electronic();
        select(record, CardRecordsQuery.Form.ELECTRONIC);
        when(images.view(record.image().image())).thenReturn(Mono.just(new CardImageService.ImageView("png", "/files/old.png",
            "https://example.test/files/old.png", null)));
        String csv = download(CardRecordsQuery.Form.ELECTRONIC);
        assertThat(csv.lines()).hasSize(2);
        assertThat(csv).contains("ELECTRONIC", "电子模板", "FAILED", "1970-01-01T00:00:00Z", "qso-original",
            "https://example.test/files/old.png");
        assertThat(csv).doesNotContain("recipientAddress", "邮件标题", "邮件正文", "suggestedRecipientAddress");
    }

    @Test void unavailableImageKeepsTheCardRowAndAnExplicitReasonWithoutReconstructingTheStoredPath() {
        var record = electronic();
        select(record, CardRecordsQuery.Form.ELECTRONIC);
        when(images.view(record.image().image())).thenReturn(Mono.just(new CardImageService.ImageView("png", "/files/old.png",
            null, "原图片附件已删除")));
        String csv = download(CardRecordsQuery.Form.ELECTRONIC);
        assertThat(csv.lines()).hasSize(2);
        assertThat(csv).contains("electronic", "原图片附件已删除").doesNotContain("/files/old.png");
    }

    @Test void revokedAccessAfterProjectionOrImageReadFailureCannotProduceAFileOrSuccessfulExportAudit() {
        var record = electronic();
        select(record, CardRecordsQuery.Form.ELECTRONIC);
        when(images.view(record.image().image())).thenReturn(Mono.just(new CardImageService.ImageView("png", "/files/old.png", "/files/old.png", null)));
        when(records.requireExportRead(eq(actor), eq("scope"), anyBoolean(), anyList()))
            .thenReturn(Mono.error(new ResponseStatusException(HttpStatus.FORBIDDEN)));
        assertThatThrownBy(() -> download(CardRecordsQuery.Form.ELECTRONIC))
            .isInstanceOfSatisfying(ResponseStatusException.class, error -> assertThat(error.getStatusCode().value()).isEqualTo(403));
        var failed = new IllegalStateException("attachment storage unavailable");
        when(images.view(record.image().image())).thenReturn(Mono.error(failed));
        assertThatThrownBy(() -> download(CardRecordsQuery.Form.ELECTRONIC)).isSameAs(failed);
        verify(audit, never()).append(any());
    }

    @Test void exportAuditFailureIsNotReportedAsASuccessfulDownload() {
        select(CardExportRecord.Paper.from(paper(), CardQuery.Delivery.UNPACKED), CardRecordsQuery.Form.PAPER);
        var failed = new IllegalStateException("audit unavailable");
        when(audit.append(any())).thenReturn(Mono.error(failed));
        assertThatThrownBy(() -> download(CardRecordsQuery.Form.PAPER)).isSameAs(failed);
    }

    @Test void preissuedExportRequiresItsExistingContinuationPermissionAgainAfterSelection() {
        var selected = CardModels.CardView.from(paper(), null);
        when(preissued.exportPending(actor, "scope")).thenReturn(Mono.just(List.of(selected)));
        when(callsigns.requireCardContinuation(actor, "scope")).thenReturn(Mono.just(new CallsignInstance()));
        assertThat(csv(service.preissued(actor, "scope").block())).contains("待发放", "card", "创建时间（UTC）", "1970-01-01T00:00:00Z");
        when(callsigns.requireCardContinuation(actor, "scope")).thenReturn(Mono.error(new ResponseStatusException(HttpStatus.FORBIDDEN)));
        assertThatThrownBy(() -> service.preissued(actor, "scope").block()).isInstanceOf(ResponseStatusException.class);
    }

    private void select(CardExportRecord record, CardRecordsQuery.Form form) {
        when(records.exportRecords(actor, "scope", filter, form, false, false, false)).thenReturn(Mono.just(List.of(record)));
    }

    private String download(CardRecordsQuery.Form form) { return csv(service.cards(actor, "scope", filter, form, false, false, false).block()); }

    private static Card paper() {
        var card = new Card(); card.setMetadata(RequestIdentity.metadata("card"));
        card.setSpec(new Card.Spec("scope", "design", "卡款", List.of(snapshot("qso-1", "2026-10-01"),
            snapshot("qso-2", "2026-12-01"), snapshot("qso-3", null)), Card.Stage.MADE, false, false,
            null, null, "actor", Instant.EPOCH, "actor", Instant.EPOCH));
        card.setNote(new Card.Note("private-note", "actor", Instant.EPOCH));
        return card;
    }

    private static Card.QsoSnapshot snapshot(String id, String date) {
        var fields = mock(QsoFields.class);
        when(fields.call()).thenReturn("BG1ABC/P"); when(fields.callSubject()).thenReturn("BG1ABC");
        when(fields.stationCallsign()).thenReturn("BI1AAA/MM");
        when(fields.qsoDate()).thenReturn(date == null ? null : LocalDate.parse(date));
        return new Card.QsoSnapshot(id, "activity", fields, "活动");
    }

    private static CardExportRecord.Electronic electronic() {
        var identity = new CardModels.CardIdentity(List.of("BG1ABC/P"), List.of("BI1AAA/MM"), List.of(), null,
            new CardModels.SingleQso("2026-12-01", "12:00:00", "20m", "SSB"), null, null);
        return new CardExportRecord.Electronic(new CardRecordsQuery.ElectronicRecord("electronic", "scope", "qso-original", "actor", Instant.EPOCH,
            false, new CardRecordsQuery.Electronic(true, EqslSendAttempt.State.FAILED, Instant.EPOCH, false, "电子模板"), identity),
            "qso-original", "qso-original", new EqslCard.Png(new CardImage("png", "/files/old.png"), "sha", 100));
    }

    private static String csv(CsvExports.File file) { return new String(file.bytes(), StandardCharsets.UTF_8); }
}
