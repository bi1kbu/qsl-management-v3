package com.bi1kbu.qsl.importlog;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.bi1kbu.qsl.audit.AuditEvent;
import com.bi1kbu.qsl.audit.AuditWriter;
import com.bi1kbu.qsl.backup.BackupJson;
import com.bi1kbu.qsl.callsign.Activity;
import com.bi1kbu.qsl.callsign.ActivityModels;
import com.bi1kbu.qsl.callsign.ActivityService;
import com.bi1kbu.qsl.callsign.CallsignInstance;
import com.bi1kbu.qsl.callsign.CallsignService;
import com.bi1kbu.qsl.callsign.PermissionNode;
import com.bi1kbu.qsl.security.AccessControl;
import com.bi1kbu.qsl.security.AccessControl.Actor;
import com.bi1kbu.qsl.spi.QsoImportService;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Instant;
import java.time.LocalDate;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.core.io.buffer.DefaultDataBufferFactory;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.codec.multipart.FilePart;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import run.halo.app.core.extension.User;
import run.halo.app.extension.ListOptions;
import run.halo.app.extension.ListResult;
import run.halo.app.extension.PageRequest;
import run.halo.app.extension.ReactiveExtensionClient;

class ImportServiceTest {
    private static final String CALLSIGN_ID = "callsign-a";
    private static final String BATCH_ID = "import-batch-a";
    private static final String ACTIVITY_ID = "activity-default";
    private static final Instant ACCOUNT_CREATED = Instant.parse("2026-10-01T00:00:00Z");
    private static final byte[] SAMPLE_ADI = ("<CALL:3>ABC<QSO_DATE:8:D>20261023"
        + "<TIME_ON:4:T>0917<MODE:3:E>FT8<EOR>").getBytes(StandardCharsets.US_ASCII);

    private final ReactiveExtensionClient client = mock(ReactiveExtensionClient.class);
    private final CallsignService callsigns = mock(CallsignService.class);
    private final ActivityService activities = mock(ActivityService.class);
    private final AccessControl access = mock(AccessControl.class);
    private final ImportReviewService reviews = mock(ImportReviewService.class);
    private final ImportOriginals originals = mock(ImportOriginals.class);
    private final AuditWriter audit = mock(AuditWriter.class);
    private final ImportOperations operations = new ImportOperations(new com.bi1kbu.qsl.backup.QslMaintenance());
    private final Actor alice = new Actor("alice", false, true, true);
    private final Map<String, ImportBatch> batches = new HashMap<>();
    private final Map<String, ImportEntry> uploadedEntries = new HashMap<>();
    private final CallsignInstance instance = instance();
    private ImportService service;

    @BeforeEach
    void setUp() {
        service = new ImportService(client, callsigns, activities, access, reviews, originals,
            operations, audit);
        service.start();
        when(callsigns.requireAccessible(any(Actor.class), eq(CALLSIGN_ID)))
            .thenReturn(Mono.just(instance));
        when(callsigns.requireOperation(any(Actor.class), eq(CALLSIGN_ID), any(PermissionNode.class)))
            .thenReturn(Mono.just(instance));
        when(access.actorFor(anyString())).thenReturn(Mono.just(alice));
        when(audit.append(any(AuditEvent.class))).thenReturn(Mono.empty());
        when(client.fetch(eq(ImportBatch.class), anyString())).thenAnswer(invocation ->
            Mono.defer(() -> Mono.justOrEmpty(batches.get(invocation.getArgument(1)))));
        when(client.get(eq(ImportBatch.class), anyString())).thenAnswer(invocation ->
            Mono.defer(() -> Mono.justOrEmpty(batches.get(invocation.getArgument(1)))));
        when(client.listBy(eq(ImportEntry.class), any(ListOptions.class), any(PageRequest.class)))
            .thenReturn(Mono.just(new ListResult<>(1, 1, 0, List.of())));
        when(client.fetch(eq(User.class), anyString())).thenAnswer(invocation -> {
            var user = new User();
            user.setMetadata(com.bi1kbu.qsl.api.RequestIdentity.metadata(invocation.getArgument(1)));
            user.getMetadata().setCreationTimestamp(ACCOUNT_CREATED);
            user.setSpec(new User.UserSpec());
            return Mono.just(user);
        });
        when(client.create(any(ImportBatch.class))).thenAnswer(invocation -> Mono.fromSupplier(() ->
            persist(invocation.getArgument(0), true)));
        when(client.update(any(ImportBatch.class))).thenAnswer(invocation -> Mono.fromSupplier(() ->
            persist(invocation.getArgument(0), false)));
    }

    @AfterEach
    void stop() {
        service.stop();
    }

    @Test
    void structuredImportPreservesTheSelectedSourceAndUsesTheCurrentOperator() throws Exception {
        var completed = stubStructuredWorker();
        var adapter = new QsoImportServiceProvider(access, callsigns, activities, service);
        var input = submission(ACTIVITY_ID, "周五活动", false, sourceRow(17, "BI1KBU/P", "438.5"));
        var result = adapter.submitConfirmed(input).block();
        assertThat(result.reused()).isFalse();
        assertThat(completed.await(3, TimeUnit.SECONDS)).isTrue();

        var batch = service.get(alice, CALLSIGN_ID, result.batchId()).block();
        assertThat(batch.format()).isEqualTo(ImportFormat.STRUCTURED);
        assertThat(batch.state()).isEqualTo("COMPLETED");
        assertThat(batch.runner()).isEqualTo("alice");
        assertThat(batch.activityId()).isEqualTo(ACTIVITY_ID);
        assertThat(batch.attachmentName()).isNull();
        assertThat(batch.sourceMetadata()).anyMatch(field -> field.value().equals("本地时间转 UTC"));
        assertThat(uploadedEntries.values()).singleElement().satisfies(entry -> {
            var fields = entry.getSpec().mapping().fields();
            assertThat(fields.stationCallsign()).isEqualTo("BI1KBU/P");
            assertThat(fields.call()).isEqualTo("BG1ABC/MM");
            assertThat(fields.timeOn()).isEqualTo("16:45");
            assertThat(fields.qsoDate()).isEqualTo(LocalDate.of(2026, 11, 5));
            assertThat(fields.band()).isEqualTo("70cm");
            assertThat(fields.rxPowerText()).isEqualTo("H");
            assertThat(fields.rxPwr()).isNull();
            assertThat(fields.details().operator()).isEqualTo("BI1XYZ");
            assertThat(fields.details().propMode()).isEqualTo("RPT");
            assertThat(fields.details().freqRx()).isEqualByComparingTo("438.5");
            assertThat(entry.getSourceIdentity()).isNull();
            assertThat(entry.getRetainedValues()).isEmpty();
            var origin = ImportSources.origin(batches.get(result.batchId()), entry);
            assertThat(origin.recordNumber()).isEqualTo(1);
            assertThat(origin.sourceSoftware()).isEqualTo("日志工具 V1");
            assertThat(origin.fields()).extracting(field -> field.value())
                .contains("原表", "17", "009", " 海淀 ", "请复核时间");
        });
        var replay = adapter.submitConfirmed(input).block();
        assertThat(replay.reused()).isTrue();
        assertThat(replay.batchId()).isEqualTo(result.batchId());
        assertThatThrownBy(() -> adapter.submitConfirmed(submission(null, "周五活动", false,
            sourceRow(17, "BI1KBU/P", "438.6"))).block())
            .isInstanceOf(ResponseStatusException.class).hasMessageContaining("不能重传覆盖");
        verify(activities, never()).create(any(), anyString(), any());
        verify(client, times(1)).create(any(ImportEntry.class));
        verifyNoInteractions(originals);
    }

    @Test
    void structuredRetryRequiresTheExactSelectionAndReusesTheActivityRequestAfterInterruption(
            @TempDir Path directory) throws Exception {
        var completed = stubStructuredWorker();
        var activity = activity("新活动");
        var requestIds = new java.util.ArrayList<String>();
        when(activities.create(eq(alice), eq(CALLSIGN_ID), any())).thenAnswer(invocation -> {
            ActivityModels.Input input = invocation.getArgument(2);
            requestIds.add(input.requestId());
            return Mono.just(ActivityModels.View.from(activity));
        });
        var attempts = new AtomicInteger();
        when(client.create(any(ImportEntry.class))).thenAnswer(invocation -> {
            ImportEntry entry = invocation.getArgument(0);
            if (attempts.incrementAndGet() == 2) {
                return Mono.error(new org.springframework.dao.DuplicateKeyException("interrupted source upload"));
            }
            return Mono.fromSupplier(() -> storeUploadedEntry(entry));
        });
        var first = sourceRow(7, "BY1BJ", "438.5");
        var input = submission(null, "新活动", true, first, sourceRow(11, "BY1BJ", "438.5"));
        assertThatThrownBy(() -> service.submitStructured(alice, input).block())
            .isInstanceOf(ResponseStatusException.class);
        assertThat(batches.values()).singleElement().satisfies(batch -> {
            assertThat(batch.getState()).isEqualTo(ImportBatch.State.UPLOADING);
            assertThat(batch.getRunnerIdentity()).isEqualTo(ACCOUNT_CREATED);
        });
        assertThat(uploadedEntries).hasSize(1);
        service.stop();
        // Restore via the same bounded JSON files used in a standalone QSL backup.
        var interrupted = batches.values().iterator().next();
        var entry = uploadedEntries.values().iterator().next();
        Path batchFile = directory.resolve("batch.json");
        Path entryFile = directory.resolve("entry.json");
        BackupJson.write(batchFile, interrupted);
        BackupJson.write(entryFile, entry);
        var restored = BackupJson.read(batchFile, ImportBatch.class);
        var restoredEntry = BackupJson.read(entryFile, ImportEntry.class);
        assertThat(restored.getStructuredDigest()).isEqualTo(interrupted.getStructuredDigest());
        assertThat(restoredEntry.getRetainedValues()).isEmpty();
        assertThat(restoredEntry.getSpec().mapping().sourceFields())
            .extracting(field -> field.value()).contains(" 海淀 ", "请复核时间");
        batches.put(restored.getMetadata().getName(), restored);
        uploadedEntries.put(restoredEntry.getMetadata().getName(), restoredEntry);
        service = new ImportService(client, callsigns, activities, access, reviews, originals, operations, audit);
        service.start();
        assertThatThrownBy(() -> service.submitStructured(alice, submission(null, "新活动", true,
            first, sourceRow(12, "BY1BJ", "438.5"))).block())
            .isInstanceOf(ResponseStatusException.class).hasMessageContaining("不能重传覆盖");
        assertThat(uploadedEntries).hasSize(1);
        var result = service.submitStructured(alice, input).block();
        assertThat(result.reused()).isTrue();
        assertThat(completed.await(3, TimeUnit.SECONDS)).isTrue();
        assertThat(requestIds).hasSize(2).containsOnly(requestIds.getFirst());
        assertThat(attempts).hasValue(3);
        assertThat(uploadedEntries.values()).extracting(value -> value.getSpec().number())
            .containsExactlyInAnyOrder(1, 2);
        assertThat(batches.get(result.batchId()).getActivityId()).isEqualTo(ACTIVITY_ID);
        assertThat(uploadedEntries.values()).allMatch(row -> row.getSpec().mapping().fields()
            .stationCallsign().equals("BY1BJ"));
    }

    @Test
    void structuredRetryRechecksTheCurrentInstanceAfterCallsignCorrection() throws Exception {
        var completed = stubStructuredWorker();
        var row = sourceRow(17, "BI1KBU", "438.5");
        var initial = submission(ACTIVITY_ID, "周五活动", false, row);
        when(client.create(any(ImportEntry.class)))
            .thenReturn(Mono.error(new org.springframework.dao.DuplicateKeyException("interrupted")))
            .thenAnswer(call -> Mono.fromSupplier(() -> storeUploadedEntry(call.getArgument(0))));
        assertThatThrownBy(() -> service.submitStructured(alice, initial).block())
            .isInstanceOf(ResponseStatusException.class);
        assertThat(batches.values()).singleElement().satisfies(batch ->
            assertThat(batch.getState()).isEqualTo(ImportBatch.State.UPLOADING));

        instance.setSpec(new CallsignInstance.Spec("BY1BJ", "alice", ACTIVITY_ID, true, false,
            "alice", ACCOUNT_CREATED, "alice", ACCOUNT_CREATED, ACCOUNT_CREATED, 0));
        assertThatThrownBy(() -> service.submitStructured(alice, initial).block())
            .isInstanceOf(ResponseStatusException.class).hasMessageContaining("请再次确认");
        var confirmed = submission(ACTIVITY_ID, "周五活动", true, row);
        var result = service.submitStructured(alice, confirmed).block();
        assertThat(result.reused()).isTrue();
        assertThat(completed.await(3, TimeUnit.SECONDS)).isTrue();
        var batch = service.get(alice, CALLSIGN_ID, result.batchId()).block();
        assertThat(batch.sourceMetadata()).anyMatch(field ->
            field.name().equals("确认我方呼号不一致") && field.value().equals("是"));
        assertThat(uploadedEntries.values()).singleElement().satisfies(entry ->
            assertThat(entry.getSpec().mapping().fields().stationCallsign()).isEqualTo("BI1KBU"));
    }

    @Test
    void structuredSubmissionRejectsInvalidOrUnreviewedRequestsBeforeAnyWrites() {
        stubStructuredWorker();
        var valid = sourceRow(8, "BI1KBU", "438.5");
        assertThatThrownBy(() -> service.upload(alice, CALLSIGN_ID, filePart("a.adi", SAMPLE_ADI),
            ImportFormat.STRUCTURED).block()).isInstanceOf(ResponseStatusException.class)
            .hasMessageContaining("接入插件");
        assertThatThrownBy(() -> service.submitStructured(alice, submission(null, "新活动", false,
            valid, sourceRow(25, "BI1KBU", "0"))).block())
            .isInstanceOf(ResponseStatusException.class).hasMessageContaining("第 25 行").hasMessageContaining("频率");
        assertThatThrownBy(() -> service.submitStructured(alice, submission(null, "新活动", false,
            valid, valid)).block()).isInstanceOf(ResponseStatusException.class).hasMessageContaining("行号重复");
        assertThatThrownBy(() -> service.submitStructured(alice, submission(null, "新活动", false,
            sourceRow(5, "BY1BJ", "438.5"))).block())
            .isInstanceOf(ResponseStatusException.class).hasMessageContaining("请再次确认");
        assertThatThrownBy(() -> service.submitStructured(alice, submission(ACTIVITY_ID, "旧名称", false,
            valid)).block()).isInstanceOf(ResponseStatusException.class).hasMessageContaining("名称已变化");
        when(callsigns.requireOperation(alice, CALLSIGN_ID, PermissionNode.P02))
            .thenReturn(Mono.error(new ResponseStatusException(HttpStatus.FORBIDDEN)));
        assertThatThrownBy(() -> service.submitStructured(alice, submission(null, "新活动", false, valid)).block())
            .isInstanceOf(ResponseStatusException.class).hasMessageContaining("403");
        verify(activities, never()).create(any(), anyString(), any());
        verify(client, never()).create(any(ImportBatch.class));
        verify(client, never()).create(any(ImportEntry.class));
    }

    private CountDownLatch stubStructuredWorker() {
        stubUploadedEntries();
        when(access.currentActor()).thenReturn(Mono.just(alice));
        doAnswer(invocation -> {
            Function<Activity, Mono<ImportBatch>> action = invocation.getArgument(3);
            return action.apply(activity("周五活动"));
        }).when(activities).useForQso(eq(alice), eq(CALLSIGN_ID), eq(ACTIVITY_ID), any());
        when(client.get(eq(ImportEntry.class), anyString())).thenAnswer(call ->
            Mono.just(uploadedEntries.get(call.getArgument(1))));
        when(client.update(any(ImportEntry.class))).thenAnswer(call -> Mono.just(call.getArgument(0)));
        when(reviews.process(any(), eq(alice), any(ImportEntry.class)))
            .thenAnswer(call -> Mono.just(call.getArgument(2)));
        var completed = new CountDownLatch(1);
        when(client.update(any(ImportBatch.class))).thenAnswer(call -> Mono.fromSupplier(() -> {
            var saved = persist(call.getArgument(0), false);
            if (saved.getState() == ImportBatch.State.COMPLETED && saved.getPendingAudit() == null) completed.countDown();
            return saved;
        }));
        return completed;
    }

    private static Activity activity(String name) {
        var activity = new Activity();
        activity.setMetadata(com.bi1kbu.qsl.api.RequestIdentity.metadata(ACTIVITY_ID));
        activity.getMetadata().setVersion(1L);
        activity.setSpec(new Activity.Spec(CALLSIGN_ID, name, false, "alice", ACCOUNT_CREATED, "alice", ACCOUNT_CREATED));
        return activity;
    }

    private static QsoImportService.Row sourceRow(int number, String station, String frequency) {
        return new QsoImportService.Row(number, "009", LocalDate.of(2026, 11, 5), "16:45",
            station, "BG1ABC/MM", null, "BI1XYZ", frequency, frequency, "FM", "RPT", "海淀", "手台",
            "原配", "H", Map.of("地点", " 海淀 ", "APP_TEST_ID", "009"), List.of("请复核时间"));
    }

    private static QsoImportService.Submission submission(String id, String name, boolean acknowledged,
                                                          QsoImportService.Row... rows) {
        return new QsoImportService.Submission(CALLSIGN_ID, id, name, LocalDate.of(2026, 11, 6), acknowledged,
            "日志工具", "V1", "source.xlsx", ImportFiles.sha256(SAMPLE_ADI), "原表",
            Map.of("转换", "本地时间转 UTC"), List.of(rows));
    }

    @Test
    void uploadPersistsSourceRowsForPreviewAndReusesTheBatchOnRepeatedUpload() {
        stubUploadedEntries();
        FilePart file = filePart("contacts.adi", SAMPLE_ADI);
        String hash = ImportFiles.sha256(SAMPLE_ADI);

        var first = service.upload(alice, CALLSIGN_ID, file, ImportFormat.ADI).block();
        var preview = service.preview(alice, CALLSIGN_ID, first.id(), ImportFormat.ADI, 1, 20).block();
        var second = service.upload(alice, CALLSIGN_ID, file, ImportFormat.ADI_UTF8).block();

        assertThat(first.id()).isEqualTo(ImportFiles.name("import", CALLSIGN_ID + ":" + hash));
        assertThat(second.id()).isEqualTo(first.id());
        assertThat(second.format()).isEqualTo(ImportFormat.ADI);
        assertThat(first.attachmentName()).isNull();
        assertThat(first.state()).isEqualTo("DRAFT");
        assertThat(preview.items()).singleElement().satisfies(row -> {
            assertThat(row.mapping().fields()).containsEntry("call", "ABC");
            assertThat(row.mapping().sourceFields()).anyMatch(field -> field.name().equals("CALL")
                && field.value().equals("ABC"));
        });
        verify(client, times(1)).create(any(ImportBatch.class));
        verify(client, times(1)).create(any(ImportEntry.class));
        verifyNoInteractions(originals);
    }

    @Test
    void interruptedUploadRequiresOriginalFileAndFillsOnlyMissingRows() {
        stubUploadedEntries();
        var attempts = new AtomicInteger();
        when(client.create(any(ImportEntry.class))).thenAnswer(invocation -> {
            ImportEntry entry = invocation.getArgument(0);
            if (attempts.incrementAndGet() == 2) {
                return Mono.error(new org.springframework.dao.DuplicateKeyException("interrupted test write"));
            }
            return Mono.fromSupplier(() -> storeUploadedEntry(entry));
        });
        byte[] bytes = (new String(SAMPLE_ADI, StandardCharsets.US_ASCII) + "<CALL:3>DEF<EOR>")
            .getBytes(StandardCharsets.US_ASCII);
        FilePart file = filePart("contacts.adi", bytes);
        String id = ImportFiles.name("import", CALLSIGN_ID + ":" + ImportFiles.sha256(bytes));
        assertThatThrownBy(() -> service.upload(alice, CALLSIGN_ID, file, ImportFormat.ADI).block())
            .isInstanceOf(ResponseStatusException.class);
        assertThat(service.get(alice, CALLSIGN_ID, id).block().state()).isEqualTo("UPLOADING");
        assertThatThrownBy(() -> service.preview(alice, CALLSIGN_ID, id, ImportFormat.ADI, 1, 20).block())
            .isInstanceOf(ResponseStatusException.class);
        assertThat(uploadedEntries).hasSize(1);

        var result = service.upload(alice, CALLSIGN_ID, file, ImportFormat.ADI).block();

        assertThat(result.state()).isEqualTo("DRAFT");
        assertThat(result.total()).isEqualTo(2);
        assertThat(uploadedEntries).hasSize(2);
        assertThat(attempts).hasValue(3);
        verifyNoInteractions(originals);
    }

    @ParameterizedTest
    @EnumSource(value = ImportFormat.class, names = {"CABRILLO_RST", "CABRILLO_GRID"})
    void cabrilloUploadKeepsExchangeSourcesAndCanPreviewAfterRestart(ImportFormat format) {
        stubUploadedEntries();
        boolean grid = format == ImportFormat.CABRILLO_GRID;
        String line = grid ? "QSO: 144 DG 2026-12-07 0917 BI1KBU/P OM89 W1AW FN31"
            : "QSO: 14025 CW 2026-12-07 0917 BI1KBU/P 599 001 W1AW 599 007";
        byte[] bytes = ("START-OF-LOG: 3.0\nCALLSIGN: BI1KBU/P\nCONTEST: TEST-CONTEST\n"
            + "SOAPBOX: original header\n" + line + "\nEND-OF-LOG:\n").getBytes(StandardCharsets.US_ASCII);
        var uploaded = service.upload(alice, CALLSIGN_ID, filePart("contest.log", bytes), format).block();
        service.stop();
        service = new ImportService(client, callsigns, activities, access, reviews, originals, operations, audit);
        service.start();

        var preview = service.preview(alice, CALLSIGN_ID, uploaded.id(), format, 1, 20).block();

        assertThat(uploaded.sha256()).isEqualTo(ImportFiles.sha256(bytes));
        assertThat(uploaded.format()).isEqualTo(format);
        assertThat(preview.invalid()).isZero();
        assertThat(preview.headerFields()).anyMatch(field -> field.name().equals("SOAPBOX")
            && field.value().equals("original header"));
        assertThat(preview.items()).singleElement().satisfies(row -> {
            assertThat(row.mapping().fields()).containsEntry("call", "W1AW")
                .containsEntry("stationCallsign", "BI1KBU/P");
            assertThat(row.mapping().sourceFields()).anyMatch(field -> field.value().equals(line));
        });
        assertThat(uploadedEntries.values()).singleElement().satisfies(entry -> {
            assertThat(entry.getRetainedValues()).anyMatch(value -> value.name().equals("STX_STRING")
                && value.field().value().equals(grid ? "OM89" : "001"));
            assertThat(entry.getRetainedValues()).anyMatch(value -> value.name().equals("SRX_STRING")
                && value.field().value().equals(grid ? "FN31" : "007"));
            assertThat(entry.getSpec().mapping().fields().details().stx()).isNull();
            if (grid) {
                assertThat(entry.getSpec().mapping().fields().freq()).isNull();
                assertThat(entry.getSpec().mapping().fields().band()).isEqualTo("2m");
                assertThat(entry.getSpec().mapping().fields().mode()).isNull();
            }
        });
        verifyNoInteractions(originals);
    }

    @Test
    void reuploadWithCorrectCabrilloLayoutCreatesSeparateFixedLayoutBatch() {
        stubUploadedEntries();
        byte[] bytes = ("START-OF-LOG: 3.0\nCALLSIGN: BI1KBU\nCONTEST: TEST\n"
            + "QSO: 14025 CW 2026-12-07 0917 BI1KBU 599 001 W1AW 599 007\nEND-OF-LOG:\n")
            .getBytes(StandardCharsets.US_ASCII);
        FilePart file = filePart("contest.log", bytes);
        var wrong = service.upload(alice, CALLSIGN_ID, file, ImportFormat.CABRILLO_GRID).block();
        assertThat(service.preview(alice, CALLSIGN_ID, wrong.id(), ImportFormat.CABRILLO_GRID, 1, 20)
            .block().invalid()).isEqualTo(1);
        var corrected = service.upload(alice, CALLSIGN_ID, file, ImportFormat.CABRILLO_RST).block();
        var repeated = service.upload(alice, CALLSIGN_ID, file, ImportFormat.CABRILLO_RST).block();

        assertThat(corrected.id()).isNotEqualTo(wrong.id());
        assertThat(repeated.id()).isEqualTo(corrected.id());
        assertThat(batches).hasSize(2);
        assertThat(uploadedEntries).hasSize(2);
        assertThatThrownBy(() -> service.preview(alice, CALLSIGN_ID, wrong.id(),
            ImportFormat.CABRILLO_RST, 1, 20).block()).isInstanceOf(ResponseStatusException.class)
            .hasMessageContaining("按上传时所选格式");
    }

    @Test
    void parserRejectsInvalidInputBeforeCreatingBatchOrEntry() {
        var bytes = "<CALL:32>ABC<EOR>".getBytes(StandardCharsets.US_ASCII);
        assertThatThrownBy(() -> service.upload(alice, CALLSIGN_ID, filePart("bad.adi", bytes),
            ImportFormat.ADI).block()).isInstanceOf(ResponseStatusException.class)
            .hasMessageContaining("文件无法按所选格式解析");
        verify(client, never()).create(any(ImportBatch.class));
        verify(client, never()).create(any(ImportEntry.class));
        verifyNoInteractions(originals);
    }

    @Test
    void confirmedUploadResumesFromSavedRowsWithTheOriginalSourceIdentity() throws Exception {
        stubUploadedEntries();
        byte[] bytes = (new String(SAMPLE_ADI, StandardCharsets.US_ASCII).replace("<EOR>", "<APP_TEST_ID:3>one<EOR>"))
            .getBytes(StandardCharsets.US_ASCII);
        var uploaded = service.upload(alice, CALLSIGN_ID, filePart("contacts.adi", bytes), ImportFormat.ADI).block();
        var paused = new CountDownLatch(1);
        var completed = new CountDownLatch(1);
        when(client.update(any(ImportBatch.class))).thenAnswer(call -> Mono.fromSupplier(() -> {
            ImportBatch value = persist(call.getArgument(0), false);
            if (value.getState() == ImportBatch.State.PAUSED && value.getPendingAudit() == null) paused.countDown();
            if (value.getState() == ImportBatch.State.COMPLETED && value.getPendingAudit() == null) completed.countDown();
            return value;
        }));
        when(client.get(eq(ImportEntry.class), anyString())).thenAnswer(call ->
            Mono.justOrEmpty(uploadedEntries.get(call.getArgument(1))));
        when(client.update(any(ImportEntry.class))).thenAnswer(call -> Mono.just(call.getArgument(0)));
        doAnswer(call -> {
            Function<Activity, Mono<ImportModels.Batch>> action = call.getArgument(3);
            return action.apply(null);
        }).when(activities).useForQso(eq(alice), eq(CALLSIGN_ID), eq(ACTIVITY_ID), any());
        when(reviews.process(any(), eq(alice), any(ImportEntry.class)))
            .thenReturn(Mono.error(new IllegalStateException("interrupted test import")))
            .thenAnswer(call -> {
                ImportEntry entry = call.getArgument(2);
                assertThat(entry.getSourceIdentity()).isEqualTo(
                    new com.bi1kbu.qsl.qso.SourceIdentity("Main log", "APP_TEST_ID", "one"));
                entry.setState(ImportEntry.State.IMPORTED);
                return Mono.just(entry);
            });

        service.confirm(alice, CALLSIGN_ID, uploaded.id(), new ImportModels.Confirm(uploaded.version(),
            ImportFormat.ADI, null, null, true, "Main log", "APP_TEST_ID")).block();
        assertThat(paused.await(3, TimeUnit.SECONDS)).isTrue();
        service.stop();
        service = new ImportService(client, callsigns, activities, access, reviews, originals, operations, audit);
        service.start();
        var restored = service.get(alice, CALLSIGN_ID, uploaded.id()).block();
        assertThat(restored.state()).isEqualTo("PAUSED");
        assertThat(restored.prepared()).isTrue();

        service.resume(alice, CALLSIGN_ID, uploaded.id(), restored.version()).block();

        assertThat(completed.await(3, TimeUnit.SECONDS)).isTrue();
        assertThat(uploadedEntries.values()).singleElement().satisfies(entry -> {
            assertThat(entry.getState()).isEqualTo(ImportEntry.State.IMPORTED);
            assertThat(entry.getRetainedValues()).hasSize(1);
        });
        verify(client, times(1)).create(any(ImportEntry.class));
        verifyNoInteractions(originals);
    }

    @Test
    void uploadAcceptsExactlySixteenMiBWithoutChangingSourceHash() {
        stubUploadedEntries();
        byte[] bytes = new byte[16 * 1024 * 1024];
        java.util.Arrays.fill(bytes, (byte) ' ');
        System.arraycopy(SAMPLE_ADI, 0, bytes, 0, SAMPLE_ADI.length);

        var result = service.upload(alice, CALLSIGN_ID, filePart("boundary.adi", bytes),
            ImportFormat.ADI).block();

        assertThat(result.sha256()).isEqualTo(ImportFiles.sha256(bytes));
        assertThat(result.total()).isEqualTo(1);
        verifyNoInteractions(originals);
    }

    private void stubUploadedEntries() {
        when(client.fetch(eq(ImportEntry.class), anyString())).thenAnswer(invocation ->
            Mono.defer(() -> Mono.justOrEmpty(uploadedEntries.get(invocation.getArgument(1)))));
        when(client.create(any(ImportEntry.class))).thenAnswer(invocation -> Mono.fromSupplier(() ->
            storeUploadedEntry(invocation.getArgument(0))));
        when(client.listAll(eq(ImportEntry.class), any(ListOptions.class), any(org.springframework.data.domain.Sort.class)))
            .thenAnswer(invocation -> Flux.fromIterable(uploadedEntries.values()).sort(
                java.util.Comparator.comparingInt(entry -> entry.getSpec().number())));
    }

    private ImportEntry storeUploadedEntry(ImportEntry entry) {
        uploadedEntries.put(entry.getMetadata().getName(), entry);
        return entry;
    }

    @Test
    void chunkedUploadOverSixteenMiBRejectsBeforeSavingAttachmentOrBatch() {
        var file = mock(FilePart.class);
        when(file.content()).thenReturn(Flux.just(
            DefaultDataBufferFactory.sharedInstance.wrap(new byte[16 * 1024 * 1024]),
            DefaultDataBufferFactory.sharedInstance.wrap(new byte[] {1})));

        assertThatThrownBy(() -> service.upload(alice, CALLSIGN_ID, file, ImportFormat.ADI).block())
            .isInstanceOfSatisfying(ResponseStatusException.class, error -> {
                assertThat(error.getStatusCode()).isEqualTo(HttpStatus.PAYLOAD_TOO_LARGE);
                assertThat(error.getReason()).contains("16 MiB", "拆分");
            });
        assertThat(batches).isEmpty();
        verifyNoInteractions(originals);
        verify(client, never()).create(any(ImportBatch.class));
    }

    @Test
    void confirmRequiresAcknowledgementWhenDuplicateIdentityIsMissing() {
        ImportBatch batch = draftBatch(BATCH_ID, SAMPLE_ADI);
        batches.put(BATCH_ID, batch);
        when(originals.read(batch.getSpec().attachmentName())).thenReturn(Mono.just(SAMPLE_ADI));
        var activity = new Activity();
        activity.setMetadata(com.bi1kbu.qsl.api.RequestIdentity.metadata(ACTIVITY_ID));
        activity.setSpec(new Activity.Spec(CALLSIGN_ID, "默认活动", true, "alice", ACCOUNT_CREATED,
            "alice", ACCOUNT_CREATED));
        doAnswer(invocation -> {
            Function<Activity, Mono<ImportModels.Batch>> action = invocation.getArgument(3);
            return action.apply(activity);
        }).when(activities).useForQso(eq(alice), eq(CALLSIGN_ID), eq(ACTIVITY_ID), any());

        assertThatThrownBy(() -> service.confirm(alice, CALLSIGN_ID, BATCH_ID,
            new ImportModels.Confirm(1L, ImportFormat.ADI, null, null, false)).block())
            .isInstanceOf(ResponseStatusException.class)
            .satisfies(error -> assertThat(((ResponseStatusException) error).getStatusCode())
                .isEqualTo(HttpStatus.BAD_REQUEST));

        assertThat(batch.getState()).isEqualTo(ImportBatch.State.DRAFT);
        verify(client, never()).update(any(ImportBatch.class));
        verify(reviews, never()).process(any(), any(), any());
    }

    @Test
    void previewOffersAllCanonicalRecordFieldsForSourceIdSelection() {
        byte[] bytes = ("<CALL:3>ABC<app_test_id:3>one<EOR>"
            + "<CALL:3>DEF<APP_OTHER_ID:3>two<EOR>").getBytes(StandardCharsets.US_ASCII);
        ImportBatch batch = draftBatch(BATCH_ID, bytes);
        batches.put(BATCH_ID, batch);
        when(originals.read(batch.getSpec().attachmentName())).thenReturn(Mono.just(bytes));

        var preview = service.preview(alice, CALLSIGN_ID, BATCH_ID, ImportFormat.ADI, 1, 20).block();

        assertThat(preview.sourceFieldNames()).contains("APP_TEST_ID", "APP_OTHER_ID", "CALL");
    }

    @Test
    void confirmRejectsDuplicateSourceIdsBeforePersistingBatch() {
        byte[] bytes = ("<CALL:3>ABC<QSO_DATE:8>20261023<TIME_ON:4>0917<MODE:3>FT8"
            + "<APP_TEST_ID:4>same<EOR>"
            + "<CALL:3>DEF<QSO_DATE:8>20261023<TIME_ON:4>0918<MODE:3>FT8"
            + "<APP_TEST_ID:4>same<EOR>").getBytes(StandardCharsets.US_ASCII);
        ImportBatch batch = draftBatch(BATCH_ID, bytes);
        batches.put(BATCH_ID, batch);
        when(originals.read(batch.getSpec().attachmentName())).thenReturn(Mono.just(bytes));
        var activity = new Activity();
        activity.setMetadata(com.bi1kbu.qsl.api.RequestIdentity.metadata(ACTIVITY_ID));
        activity.setSpec(new Activity.Spec(CALLSIGN_ID, "默认活动", true, "alice", ACCOUNT_CREATED,
            "alice", ACCOUNT_CREATED));
        doAnswer(invocation -> {
            Function<Activity, Mono<ImportModels.Batch>> action = invocation.getArgument(3);
            return action.apply(activity);
        }).when(activities).useForQso(eq(alice), eq(CALLSIGN_ID), eq(ACTIVITY_ID), any());

        assertThatThrownBy(() -> service.confirm(alice, CALLSIGN_ID, BATCH_ID,
            new ImportModels.Confirm(1L, ImportFormat.ADI, null, null, true,
                "Main log", "app_test_id")).block())
            .isInstanceOfSatisfying(ResponseStatusException.class, error -> {
                assertThat(error.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
                assertThat(error.getReason()).contains("第 1、2 行重复");
            });
        assertThat(batch.getState()).isEqualTo(ImportBatch.State.DRAFT);
        verify(client, never()).update(any(ImportBatch.class));
    }

    @Test
    void confirmRejectsSourceIdFieldMissingFromEveryRecord() {
        byte[] bytes = ("<CALL:3>ABC<QSO_DATE:8>20261023<TIME_ON:4>0917<MODE:3>FT8<EOR>")
            .getBytes(StandardCharsets.US_ASCII);
        ImportBatch batch = draftBatch(BATCH_ID, bytes);
        batches.put(BATCH_ID, batch);
        when(originals.read(batch.getSpec().attachmentName())).thenReturn(Mono.just(bytes));
        var activity = new Activity();
        activity.setMetadata(com.bi1kbu.qsl.api.RequestIdentity.metadata(ACTIVITY_ID));
        activity.setSpec(new Activity.Spec(CALLSIGN_ID, "默认活动", true, "alice", ACCOUNT_CREATED,
            "alice", ACCOUNT_CREATED));
        doAnswer(invocation -> {
            Function<Activity, Mono<ImportModels.Batch>> action = invocation.getArgument(3);
            return action.apply(activity);
        }).when(activities).useForQso(eq(alice), eq(CALLSIGN_ID), eq(ACTIVITY_ID), any());

        assertThatThrownBy(() -> service.confirm(alice, CALLSIGN_ID, BATCH_ID,
            new ImportModels.Confirm(1L, ImportFormat.ADI, null, null, true,
                "Main log", "APP_TEST_ID")).block())
            .isInstanceOfSatisfying(ResponseStatusException.class, error -> {
                assertThat(error.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
                assertThat(error.getReason()).contains("不在文件通联条目中");
            });
        assertThat(batch.getState()).isEqualTo(ImportBatch.State.DRAFT);
        verify(client, never()).update(any(ImportBatch.class));
    }

    @Test
    void restartShowsPersistedRunningBatchAsPausedWithoutSchedulingIt() {
        ImportBatch batch = draftBatch(BATCH_ID, SAMPLE_ADI);
        batch.setState(ImportBatch.State.RUNNING);
        batch.setSession("previous-process");
        batch.setPrepared(false);
        batches.put(BATCH_ID, batch);

        var view = service.get(alice, CALLSIGN_ID, BATCH_ID).block();

        assertThat(view.state()).isEqualTo("PAUSED");
        assertThat(view.reason()).contains("手动继续");
        assertThat(batch.getState()).isEqualTo(ImportBatch.State.RUNNING);
        verify(client, never()).get(ImportBatch.class, BATCH_ID);
        verify(originals, never()).read(anyString());
        verify(reviews, never()).process(any(), any(), any());
    }

    @Test
    void resumedWorkerPausesWhenItsRunnerLosesInstanceOperationPermission() throws Exception {
        ImportBatch batch = draftBatch(BATCH_ID, SAMPLE_ADI);
        batch.setState(ImportBatch.State.PAUSED);
        batch.setRunner("alice");
        batch.setRunnerIdentity(ACCOUNT_CREATED);
        batch.setPrepared(true);
        batch.setTotal(1);
        batches.put(BATCH_ID, batch);
        var permissionChecks = new AtomicInteger();
        when(callsigns.requireOperation(any(Actor.class), eq(CALLSIGN_ID), any(PermissionNode.class)))
            .thenAnswer(invocation -> permissionChecks.incrementAndGet() <= 2
                ? Mono.just(instance)
                : Mono.error(new ResponseStatusException(HttpStatus.FORBIDDEN, "呼号权限已撤销")));
        var paused = new CountDownLatch(1);
        when(client.update(any(ImportBatch.class))).thenAnswer(invocation -> Mono.fromSupplier(() -> {
            ImportBatch updated = persist(invocation.getArgument(0), false);
            if (updated.getState() == ImportBatch.State.PAUSED) {
                paused.countDown();
            }
            return updated;
        }));

        service.resume(alice, CALLSIGN_ID, BATCH_ID, 1L).block();

        assertThat(paused.await(3, TimeUnit.SECONDS)).isTrue();
        assertThat(batches.get(BATCH_ID).getState()).isEqualTo(ImportBatch.State.PAUSED);
        assertThat(batches.get(BATCH_ID).getReason()).contains("原执行者恢复权限后继续");
    }

    @Test
    void anotherAuthorizedCallerResumesWithoutReplacingConfirmedRunner() throws Exception {
        ImportBatch batch = pausedBatch();
        var bob = new Actor("bob", false, true, true);
        var completed = new CountDownLatch(1);
        when(client.update(any(ImportBatch.class))).thenAnswer(invocation -> Mono.fromSupplier(() -> {
            ImportBatch updated = persist(invocation.getArgument(0), false);
            if (updated.getState() == ImportBatch.State.COMPLETED) { completed.countDown(); }
            return updated;
        }));

        service.resume(bob, CALLSIGN_ID, BATCH_ID, 1L).block();

        assertThat(completed.await(3, TimeUnit.SECONDS)).isTrue();
        assertThat(batch.getRunner()).isEqualTo("alice");
        assertThat(batch.getRunnerIdentity()).isEqualTo(ACCOUNT_CREATED);
        verify(access, org.mockito.Mockito.atLeastOnce()).actorFor("alice");
        verify(client, never()).fetch(User.class, "bob");
    }

    @Test
    void resumeRejectsOriginalRunnerPermissionLossAndAllowsRestoredPermission() throws Exception {
        ImportBatch batch = pausedBatch();
        var bob = new Actor("bob", false, true, true);
        when(callsigns.requireOperation(eq(alice), eq(CALLSIGN_ID), eq(PermissionNode.P02)))
            .thenReturn(Mono.error(new ResponseStatusException(HttpStatus.FORBIDDEN, "呼号权限已撤销")));

        assertThatThrownBy(() -> service.resume(bob, CALLSIGN_ID, BATCH_ID, 1L).block())
            .isInstanceOf(ResponseStatusException.class)
            .satisfies(error -> assertThat(((ResponseStatusException) error).getStatusCode())
                .isEqualTo(HttpStatus.FORBIDDEN));
        assertThat(batch.getState()).isEqualTo(ImportBatch.State.PAUSED);
        verify(client, never()).update(any(ImportBatch.class));

        when(callsigns.requireOperation(eq(alice), eq(CALLSIGN_ID), eq(PermissionNode.P02)))
            .thenReturn(Mono.just(instance));
        service.resume(bob, CALLSIGN_ID, BATCH_ID, 1L).block();
        assertThat(batch.getRunner()).isEqualTo("alice");
        assertThat(batch.getRunnerIdentity()).isEqualTo(ACCOUNT_CREATED);
    }

    @Test
    void resumeRejectsRecreatedOriginalAccountWithoutChangingRunnerOrTask() {
        ImportBatch batch = pausedBatch();
        var recreated = new User();
        recreated.setMetadata(com.bi1kbu.qsl.api.RequestIdentity.metadata("alice"));
        recreated.getMetadata().setCreationTimestamp(ACCOUNT_CREATED.plusSeconds(1));
        recreated.setSpec(new User.UserSpec());
        when(client.fetch(User.class, "alice")).thenReturn(Mono.just(recreated));

        assertThatThrownBy(() -> service.resume(new Actor("bob", false, true, true),
            CALLSIGN_ID, BATCH_ID, 1L).block())
            .isInstanceOf(ResponseStatusException.class)
            .satisfies(error -> assertThat(((ResponseStatusException) error).getStatusCode())
                .isEqualTo(HttpStatus.FORBIDDEN));
        assertThat(batch.getState()).isEqualTo(ImportBatch.State.PAUSED);
        assertThat(batch.getRunnerIdentity()).isEqualTo(ACCOUNT_CREATED);
        verify(client, never()).update(any(ImportBatch.class));
    }

    @Test
    void firstConfirmationLocksConfirmingAccountIdentity() throws Exception {
        byte[] source = ("<CALL:3>ABC<QSO_DATE:8:D>20261023"
            + "<TIME_ON:4:T>0917<MODE:3:E>FT8<FREQ:5>438.5"
            + "<MY_CITY:7>Beijing<MY_GRIDSQUARE:6>OM89dc<QTH:8>Shanghai<GRIDSQUARE:4>PM01<EOR>")
            .getBytes(StandardCharsets.US_ASCII);
        ImportBatch batch = draftBatch(BATCH_ID, source);
        batches.put(BATCH_ID, batch);
        when(originals.read(batch.getSpec().attachmentName())).thenReturn(Mono.just(source));
        doAnswer(invocation -> {
            Function<Activity, Mono<ImportModels.Batch>> action = invocation.getArgument(3);
            return action.apply(null);
        }).when(activities).useForQso(eq(alice), eq(CALLSIGN_ID), eq(ACTIVITY_ID), any());
        var entries = new HashMap<String, ImportEntry>();
        when(client.fetch(eq(ImportEntry.class), anyString())).thenReturn(Mono.empty());
        when(client.create(any(ImportEntry.class))).thenAnswer(invocation -> {
            ImportEntry entry = invocation.getArgument(0);
            entries.put(entry.getMetadata().getName(), entry);
            return Mono.just(entry);
        });
        when(client.get(eq(ImportEntry.class), anyString())).thenAnswer(invocation ->
            Mono.defer(() -> Mono.just(entries.get(invocation.getArgument(1)))));
        when(client.update(any(ImportEntry.class))).thenAnswer(invocation -> Mono.just(invocation.getArgument(0)));
        when(reviews.process(eq(batch), eq(alice), any(ImportEntry.class)))
            .thenAnswer(invocation -> Mono.just(invocation.getArgument(2)));
        var completed = new CountDownLatch(1);
        when(client.update(any(ImportBatch.class))).thenAnswer(invocation -> Mono.fromSupplier(() -> {
            ImportBatch updated = persist(invocation.getArgument(0), false);
            if (updated.getState() == ImportBatch.State.COMPLETED) { completed.countDown(); }
            return updated;
        }));

        var preview = service.preview(alice, CALLSIGN_ID, BATCH_ID, ImportFormat.ADI, 1, 20).block();
        assertThat(preview.items()).singleElement().satisfies(row -> assertThat(row.mapping().fields())
            .containsEntry("myCity", "Beijing").containsEntry("myGridsquare", "OM89dc")
            .containsEntry("qth", "Shanghai").containsEntry("gridsquare", "PM01"));

        service.confirm(alice, CALLSIGN_ID, BATCH_ID,
            new ImportModels.Confirm(1L, ImportFormat.ADI, null, null, true)).block();

        assertThat(batch.getRunner()).isEqualTo("alice");
        assertThat(batch.getRunnerIdentity()).isEqualTo(ACCOUNT_CREATED);
        assertThat(batch.getConfirmedAt()).isNotNull();
        assertThat(completed.await(3, TimeUnit.SECONDS)).isTrue();
        assertThat(entries.values()).singleElement().satisfies(entry -> {
            assertThat(entry.getSpec().mapping().valid()).isTrue();
            var fields = entry.getSpec().mapping().fields();
            assertThat(fields.band()).isEqualTo("70cm");
            assertThat(fields.myCity()).isEqualTo("Beijing");
            assertThat(fields.myGridsquare()).isEqualTo("OM89dc");
            assertThat(fields.qth()).isEqualTo("Shanghai");
            assertThat(fields.gridsquare()).isEqualTo("PM01");
            assertThat(entry.getSpec().mapping().sourceFields()).extracting(field -> field.name())
                .doesNotContain("BAND");
        });
    }

    private ImportBatch pausedBatch() {
        ImportBatch batch = draftBatch(BATCH_ID, SAMPLE_ADI);
        batch.setState(ImportBatch.State.PAUSED);
        batch.setRunner("alice");
        batch.setRunnerIdentity(ACCOUNT_CREATED);
        batch.setPrepared(true);
        batch.setTotal(0);
        batches.put(BATCH_ID, batch);
        return batch;
    }

    private ImportBatch persist(ImportBatch batch, boolean create) {
        Long version = batch.getMetadata().getVersion();
        batch.getMetadata().setVersion(create || version == null ? 1L : version + 1L);
        batches.put(batch.getMetadata().getName(), batch);
        return batch;
    }

    private static ImportBatch draftBatch(String id, byte[] bytes) {
        var batch = new ImportBatch();
        batch.setMetadata(com.bi1kbu.qsl.api.RequestIdentity.metadata(id));
        batch.getMetadata().setVersion(1L);
        batch.setSpec(new ImportBatch.Spec(CALLSIGN_ID, "source-original", ImportFiles.sha256(bytes),
            "contacts.adi", "alice", ACCOUNT_CREATED));
        batch.setState(ImportBatch.State.DRAFT);
        return batch;
    }

    private static CallsignInstance instance() {
        var instance = new CallsignInstance();
        instance.setMetadata(com.bi1kbu.qsl.api.RequestIdentity.metadata(CALLSIGN_ID));
        instance.setSpec(new CallsignInstance.Spec("BI1KBU", "alice", ACTIVITY_ID, true, false,
            "alice", ACCOUNT_CREATED, "alice", ACCOUNT_CREATED, ACCOUNT_CREATED, 0));
        return instance;
    }

    private static FilePart filePart(String filename, byte[] bytes) {
        return new FilePart() {
            @Override public String filename() { return filename; }
            @Override public String name() { return "file"; }
            @Override public HttpHeaders headers() { return new HttpHeaders(); }
            @Override public Flux<org.springframework.core.io.buffer.DataBuffer> content() {
                return Flux.defer(() -> Flux.just(DefaultDataBufferFactory.sharedInstance.wrap(bytes)));
            }
            @Override public Mono<Void> transferTo(java.nio.file.Path destination) {
                return Mono.empty();
            }
        };
    }
}
