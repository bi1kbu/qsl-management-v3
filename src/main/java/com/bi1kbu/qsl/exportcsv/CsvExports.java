package com.bi1kbu.qsl.exportcsv;

import com.bi1kbu.qsl.api.InputText;
import com.bi1kbu.qsl.audit.AuditEvent;
import com.bi1kbu.qsl.audit.AuditWriter;
import com.bi1kbu.qsl.security.AccessControl.Actor;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Mono;

/** Shared file encoding and important-read audit for authorized record exports. */
@Component
public class CsvExports {
    public static final int LIMIT = 5000;
    private static final DateTimeFormatter STAMP = DateTimeFormatter.ofPattern("uuuuMMdd-HHmmss")
        .withZone(ZoneOffset.UTC);
    private final AuditWriter audit;

    public record File(String filename, byte[] bytes) { }

    public CsvExports(AuditWriter audit) { this.audit = audit; }

    public static void requireCount(long count) {
        if (count == 0) { throw InputText.invalid("当前筛选没有可导出的记录"); }
        if (count > LIMIT) { throw InputText.invalid("当前筛选超过 5000 条，请缩小范围；系统未截断结果"); }
    }

    public Mono<File> create(Actor actor, String scope, String kind, String filters,
                             List<String> ids, List<String> headers, List<? extends List<?>> rows) {
        return Mono.defer(() -> {
            requireCount(rows.size());
            if (ids.size() != rows.size() || new HashSet<>(ids).size() != ids.size()) {
                return Mono.error(new ResponseStatusException(HttpStatus.CONFLICT,
                    "导出范围在读取期间发生变化，请刷新后重试"));
            }
            byte[] bytes = CsvWriter.write(headers, rows);
            Instant now = Instant.now();
            var changes = new ArrayList<AuditEvent.Change>();
            changes.add(new AuditEvent.Change("kind", null, kind));
            changes.add(new AuditEvent.Change("scope", null, "FILTERED"));
            changes.add(new AuditEvent.Change("format", null, "CSV"));
            changes.add(new AuditEvent.Change("count", null, Integer.toString(ids.size())));
            changes.add(new AuditEvent.Change("recordIds", null, String.join(",", ids)));
            if (filters != null && !filters.isBlank()) {
                changes.add(new AuditEvent.Change("filters", null, filters));
            }
            var event = new AuditEvent(UUID.randomUUID().toString(), now, actor.username(), scope,
                "RecordCsvExport", scope, "DOWNLOAD_RECORD_CSV", changes);
            return audit.append(event).thenReturn(new File("qsl-" + kind + "-" + STAMP.format(now) + "-utc.csv", bytes));
        });
    }
}
