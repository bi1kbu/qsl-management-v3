package com.bi1kbu.qsl.importlog;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.bi1kbu.qsl.adif.AdifDocument;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

class SourceIdConfigTest {
    @Test
    void exposesCanonicalFieldsAndPreservesOpaqueSourceIds() {
        var document = document(record(1, "app_log_id", " A-7 "), record(2, "APP_LOG_ID", "A-7"),
            record(3, "APP_LOG_ID", "  "), record(4, "CALL", "JA1ABC"));

        assertThat(SourceIdConfig.fieldNames(document)).containsExactly("APP_LOG_ID", "CALL");
        var selected = SourceIdConfig.validate(" Main log ", "app_log_id", document);
        assertThat(selected.library()).isEqualTo("Main log");
        assertThat(selected.field()).isEqualTo("APP_LOG_ID");
        var batch = new ImportBatch();
        batch.setSourceLibrary(selected.library());
        batch.setSourceIdField(selected.field());
        assertThat(SourceIdConfig.identity(batch, document.records().get(0)).recordId()).isEqualTo(" A-7 ");
        assertThat(SourceIdConfig.identity(batch, document.records().get(2))).isNull();
        assertThat(SourceIdConfig.identity(batch, document.records().get(3))).isNull();
    }

    @Test
    void rejectsUnpairedOrAbsentSelectionAndDuplicateNonblankIds() {
        var document = document(record(2, "APP_LOG_ID", "same"), record(9, "app_log_id", "same"));

        assertBad(() -> SourceIdConfig.validate("log", null, document), "同时选择");
        assertBad(() -> SourceIdConfig.validate(null, "APP_LOG_ID", document), "同时选择");
        assertBad(() -> SourceIdConfig.validate("log", "MISSING", document), "不在文件");
        assertBad(() -> SourceIdConfig.validate("log", "APP_LOG_ID", document), "第 2、9 行重复");
    }

    @Test
    void rejectsAmbiguousRepeatedFieldWithinOneRecord() {
        var record = new AdifDocument.Record(7, List.of(field("APP_LOG_ID", "a"),
            field("app_log_id", "b")), List.of());
        assertBad(() -> SourceIdConfig.validate("log", "APP_LOG_ID", document(record)), "第 7 行");
    }

    private static AdifDocument document(AdifDocument.Record... records) {
        return new AdifDocument(List.of(), List.of(), List.of(records), List.of());
    }

    private static AdifDocument.Record record(int number, String name, String value) {
        return new AdifDocument.Record(number, List.of(field(name, value)), List.of());
    }

    private static AdifDocument.Field field(String name, String value) {
        return new AdifDocument.Field(name, value, null, Map.of());
    }

    private static void assertBad(Runnable operation, String message) {
        assertThatThrownBy(operation::run).isInstanceOfSatisfying(ResponseStatusException.class,
            error -> {
                assertThat(error.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
                assertThat(error.getReason()).contains(message);
            });
    }
}
