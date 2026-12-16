package com.bi1kbu.qsl.exportlog;

import com.bi1kbu.qsl.adif.AdifDocument;
import com.bi1kbu.qsl.adif.AdifExport;
import com.bi1kbu.qsl.adif.AdifWriter;
import com.bi1kbu.qsl.api.InputText;
import com.bi1kbu.qsl.audit.AuditEvent;
import com.bi1kbu.qsl.audit.AuditWriter;
import com.bi1kbu.qsl.cabrillo.CabrilloExport;
import com.bi1kbu.qsl.cabrillo.CabrilloLayout;
import com.bi1kbu.qsl.cabrillo.CabrilloWriter;
import com.bi1kbu.qsl.importlog.ImportSources;
import com.bi1kbu.qsl.qso.QsoSelection;
import com.bi1kbu.qsl.qso.QsoQuery;
import com.bi1kbu.qsl.security.AccessControl.Actor;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Mono;

/** Rebuilds each export from authorized current facts. The browser owns its temporary preview. */
@Component
public class ExportService {
    private static final DateTimeFormatter STAMP = DateTimeFormatter.ofPattern("uuuuMMdd HHmmss")
        .withZone(ZoneOffset.UTC);
    private static final DateTimeFormatter FILENAME = DateTimeFormatter.ofPattern("uuuuMMdd-HHmmss")
        .withZone(ZoneOffset.UTC);
    private final QsoSelection selection;
    private final ImportSources sources;
    private final AuditWriter audit;
    private final AdifWriter writer = new AdifWriter();
    private final CabrilloWriter cabrilloWriter = new CabrilloWriter();

    public ExportService(QsoSelection selection, ImportSources sources, AuditWriter audit) {
        this.selection = selection;
        this.sources = sources;
        this.audit = audit;
    }

    public Mono<ExportModels.Preview> preview(Actor actor, String callsignId, ExportModels.Request request) {
        return prepare(actor, callsignId, request).flatMap(result ->
            recordRead(actor, callsignId, request, result.preview(), "PREVIEW_QSO_EXPORT")
                .thenReturn(result.preview()));
    }

    public Mono<ExportModels.File> download(Actor actor, String callsignId, ExportModels.Request request) {
        return prepare(actor, callsignId, request).flatMap(result -> {
            var preview = result.preview();
            if (request.versions() == null || !request.versions().equals(preview.versions())) {
                return Mono.error(new ResponseStatusException(HttpStatus.CONFLICT,
                    "导出范围或通联版本已变化，请重新预览并核对"));
            }
            if (!preview.canDownload()) {
                return Mono.error(InputText.invalid("导出仍有未解决的问题，请核对预览"));
            }
            if (!request.acknowledgeOmissions() && preview.issues().stream().anyMatch(ExportModels.Issue::omitted)) {
                return Mono.error(InputText.invalid("请先核对并确认未输出字段报告"));
            }
            Instant now = Instant.now();
            var document = result.document();
            var header = List.of(field("ADIF_VER", "3.1.8"), field("PROGRAMID", "QSLMANAGEMENT"),
                field("CREATED_TIMESTAMP", STAMP.format(now)));
            final byte[] bytes;
            try {
                bytes = switch (request.format()) {
                    case ADI, ADX -> writer.write(AdifWriter.Format.valueOf(request.format().name()),
                        new AdifDocument(header, document.definitions(), document.records(), List.of()));
                    case CABRILLO_RST -> cabrilloWriter.write(document, CabrilloLayout.RST_EXCHANGE);
                    case CABRILLO_GRID -> cabrilloWriter.write(document, CabrilloLayout.GRID);
                };
            } catch (IllegalArgumentException invalid) {
                return Mono.error(InputText.invalid("无法生成合规文件：" + invalid.getMessage()));
            }
            String filename = "qsl-" + FILENAME.format(now) + "-utc."
                + switch (request.format()) {
                    case ADI -> "adi";
                    case ADX -> "adx";
                    case CABRILLO_RST, CABRILLO_GRID -> "log";
                };
            return recordRead(actor, callsignId, request, preview, "DOWNLOAD_QSO_EXPORT")
                .thenReturn(new ExportModels.File(filename, bytes));
        });
    }

    private Mono<AdifExport.Result> prepare(Actor actor, String callsignId, ExportModels.Request request) {
        return Mono.defer(() -> {
            if (request == null || request.scope() == null || request.format() == null) {
                return Mono.error(InputText.invalid("请选择导出范围和文件格式"));
            }
            var filter = request.filters() == null
                ? new ExportModels.Filters(null, null, null, null, null, null, null, false) : request.filters();
            var query = QsoQuery.of(filter.from(), filter.to(), filter.activityId(), filter.band(),
                filter.mode(), filter.call(), filter.keyword(), 1, 100).withTag(filter.tag());
            List<String> ids = request.scope() == ExportModels.Scope.SELECTED ? request.qsoIds() : null;
            if (request.scope() == ExportModels.Scope.SELECTED && ids == null) {
                return Mono.error(InputText.invalid("请选择要导出的通联记录"));
            }
            if (request.scope() == ExportModels.Scope.FILTERED && request.qsoIds() != null
                && !request.qsoIds().isEmpty()) {
                return Mono.error(InputText.invalid("按全部筛选结果导出时不能同时指定勾选记录"));
            }
            List<ExportModels.Correction> corrections = request.corrections() == null
                ? List.of() : request.corrections();
            for (var correction : corrections) {
                if (correction == null || correction.value() == null || correction.value().isBlank()
                    || correction.value().length() > 32000) {
                    return Mono.error(InputText.invalid("本次修正须为非空文本，最多 32000 个字符"));
                }
                InputText.required(correction.qsoId(), "修正记录编号", 100);
                InputText.required(correction.fieldName(), "修正字段", 100);
            }
            return selection.select(actor, callsignId, ids, query, filter.deleted()).flatMap(qsos ->
                sources.valuesAll(qsos).map(retained -> {
                    var rows = qsos.stream().map(qso -> new AdifExport.Input(qso.getMetadata().getName(),
                        qso.getMetadata().getVersion(), qso.getSpec().fields(),
                        retained.get(qso.getMetadata().getName()))).toList();
                    try {
                        return switch (request.format()) {
                            case ADI, ADX -> AdifExport.project(AdifWriter.Format.valueOf(request.format().name()),
                                rows, corrections);
                            case CABRILLO_RST, CABRILLO_GRID -> CabrilloExport.project(request.format(), rows, corrections);
                        };
                    } catch (IllegalArgumentException invalid) {
                        throw InputText.invalid("本次导出修正无效：" + invalid.getMessage());
                    }
                }));
        });
    }

    private Mono<Void> recordRead(Actor actor, String callsignId, ExportModels.Request request,
                                  ExportModels.Preview preview, String action) {
        var changes = new ArrayList<AuditEvent.Change>();
        changes.add(new AuditEvent.Change("scope", null, request.scope().name()));
        changes.add(new AuditEvent.Change("format", null, request.format().name()));
        changes.add(new AuditEvent.Change("qsoIds", null, String.join(",",
            preview.versions().stream().map(ExportModels.Version::qsoId).toList())));
        changes.add(new AuditEvent.Change("count", null, Integer.toString(preview.versions().size())));
        if (request.filters() != null) {
            changes.add(new AuditEvent.Change("filters", null, request.filters().toString()));
        }
        if (request.corrections() != null && !request.corrections().isEmpty()) {
            changes.add(new AuditEvent.Change("correctedFields", null, String.join(",",
                request.corrections().stream().map(value -> value.qsoId() + ":" + value.fieldName()).toList())));
        }
        return audit.append(new AuditEvent(UUID.randomUUID().toString(), Instant.now(), actor.username(),
            callsignId, "QsoExport", callsignId, action, changes));
    }

    private static AdifDocument.Field field(String name, String value) {
        return new AdifDocument.Field(name, value, null, Map.of());
    }
}
