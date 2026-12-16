package com.bi1kbu.qsl.exportcsv;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.bi1kbu.qsl.audit.AuditEvent;
import com.bi1kbu.qsl.audit.AuditWriter;
import com.bi1kbu.qsl.security.AccessControl.Actor;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Mono;

class CsvExportsTest {
    private final AuditWriter audit = mock(AuditWriter.class);
    private final CsvExports exports = new CsvExports(audit);
    private final Actor actor = new Actor("reader", false, false, true);

    @Test void preservesChineseQuotesNewlinesAndUnknownValues() {
        var row = Arrays.asList("北京,海淀\n\"测试\"", null, "BG1ABC/P", "00123");
        byte[] bytes = CsvWriter.write(List.of("地点", "未知", "呼号", "编号"), List.of(row));
        assertThat(bytes).startsWith((byte) 0xef, (byte) 0xbb, (byte) 0xbf);
        assertThat(new String(bytes, StandardCharsets.UTF_8)).isEqualTo(
            "\uFEFF\"地点\",\"未知\",\"呼号\",\"编号\"\r\n"
                + "\"北京,海淀\n\"\"测试\"\"\",\"\",\"BG1ABC/P\",\"00123\"\r\n");
        assertThat(row.getFirst()).isEqualTo("北京,海淀\n\"测试\"");
    }

    @Test void guardsFormulaTextIncludingWhitespaceWithoutChangingNumericValues() {
        var values = List.of("=1+1", "+SUM(A1)", "-1+2", "@SUM(A1)", "  =1", "\tplain", "\n=1", "\u00a0=1");
        for (String value : values) {
            assertThat(new String(CsvWriter.write(List.of("值"), List.of(List.of(value))), StandardCharsets.UTF_8))
                .contains("\"'" + value + "\"\r\n");
        }
        assertThat(new String(CsvWriter.write(List.of("值"), List.of(List.of(-12))), StandardCharsets.UTF_8))
            .endsWith("\"-12\"\r\n");
        assertThat(new String(CsvWriter.write(List.of("功率"), List.of(List.of(new BigDecimal("5E+1")))), StandardCharsets.UTF_8))
            .endsWith("\"50\"\r\n");
    }

    @Test void auditsActualRangeBeforeReleasingFile() {
        var events = new ArrayList<AuditEvent>();
        when(audit.append(any())).thenAnswer(call -> Mono.fromRunnable(() -> events.add(call.getArgument(0))));
        var file = exports.create(actor, "instance-a", "cards", "deliveryForm=PAPER", List.of("card-a"),
            List.of("卡号"), List.of(List.of("card-a"))).block();
        assertThat(file.filename()).matches("qsl-cards-[0-9]{8}-[0-9]{6}-utc\\.csv");
        assertThat(events).singleElement().satisfies(event -> {
            assertThat(event.actor()).isEqualTo("reader");
            assertThat(event.callsignId()).isEqualTo("instance-a");
            assertThat(event.action()).isEqualTo("DOWNLOAD_RECORD_CSV");
            assertThat(event.changes()).contains(new AuditEvent.Change("recordIds", null, "card-a"),
                new AuditEvent.Change("count", null, "1"));
        });
    }

    @Test void auditFailureDoesNotReturnFile() {
        when(audit.append(any())).thenReturn(Mono.error(new IllegalStateException("audit unavailable")));
        assertThatThrownBy(() -> exports.create(actor, "instance-a", "cards", null, List.of("card-a"),
            List.of("卡号"), List.of(List.of("card-a"))).block()).hasMessage("audit unavailable");
    }

    @Test void countAndDuplicateFailuresNeverReturnPartialFiles() {
        CsvExports.requireCount(5000);
        assertThatThrownBy(() -> CsvExports.requireCount(5001)).isInstanceOf(ResponseStatusException.class)
            .hasMessageContaining("未截断");
        assertThatThrownBy(() -> CsvExports.requireCount(0)).isInstanceOf(ResponseStatusException.class);
        assertThatThrownBy(() -> exports.create(actor, "instance-a", "cards", null, List.of("a", "a"),
            List.of("卡号"), List.of(List.of("a"), List.of("a"))).block())
            .isInstanceOfSatisfying(ResponseStatusException.class, error -> assertThat(error.getStatusCode().value()).isEqualTo(409));
        verifyNoInteractions(audit);
    }
}
