package com.bi1kbu.qsl.cabrillo;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.bi1kbu.qsl.adif.AdifDocument;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class CabrilloWriterTest {
    private final CabrilloWriter writer = new CabrilloWriter();

    @Test
    void writesProjectedRstExchangeWithCrlfAndPreservesLeadingZerosAndPortableCallsigns() {
        var document = document(List.of(field("FREQ", "14025"), field("MODE", "CW"),
                field("RST_SENT", "599"), field("STX_STRING", "0007"), field("RST_RCVD", "579"),
                field("SRX_STRING", "0023"), field(CabrilloParser.APP_PREFIX + "TRANSMITTER", "0")));
        byte[] bytes = writer.write(document, CabrilloLayout.RST_EXCHANGE);

        assertThat(new String(bytes, StandardCharsets.US_ASCII)).isEqualTo("START-OF-LOG: 3.0\r\n"
                + "CONTEST: MY-CONTEST\r\nCALLSIGN: BI1KBU/P\r\n"
                + "QSO: 14025 CW 2026-12-07 0930 BI1KBU/P 599 0007 JA1ABC 579 0023 0\r\nEND-OF-LOG:\r\n");
        var parsed = new CabrilloParser().parse(bytes, CabrilloLayout.RST_EXCHANGE);
        assertThat(parsed.issues()).isEmpty();
        assertThat(parsed.records().getFirst().issues()).isEmpty();
        assertThat(parsed.records().getFirst().fields()).contains(field("STX_STRING", "0007"));
    }

    @Test
    void gridOutputHasNoReportsAndDoesNotInventTransmitterNumber() {
        var document = document(List.of(field("FREQ", "144"), field("MODE", "DG"),
                field("MY_GRIDSQUARE", "OM89"), field("GRIDSQUARE", "PM95")));
        byte[] bytes = writer.write(document, CabrilloLayout.GRID);
        assertThat(new String(bytes, StandardCharsets.US_ASCII))
                .contains("QSO: 144 DG 2026-12-07 0930 BI1KBU/P OM89 JA1ABC PM95\r\n");
        var parsed = new CabrilloParser().parse(bytes, CabrilloLayout.GRID);
        assertThat(parsed.records().getFirst().issues()).isEmpty();
        assertThat(parsed.records().getFirst().fields()).contains(field("BAND", "2m"));
        assertThat(parsed.records().getFirst().fields()).noneMatch(field -> field.name().equals("FREQ"));
    }

    @Test
    void writesExtendedGridWithoutTruncatingTheExchange() {
        var document = document(List.of(field("FREQ", "144"), field("MODE", "FM"),
                field("MY_GRIDSQUARE", "OM89QX12AB34"), field("GRIDSQUARE", "PM95AA12AB")));
        byte[] bytes = writer.write(document, CabrilloLayout.GRID);
        assertThat(new String(bytes, StandardCharsets.US_ASCII))
                .contains("BI1KBU/P OM89QX12AB34 JA1ABC PM95AA12AB\r\n");
        var parsed = new CabrilloParser().parse(bytes, CabrilloLayout.GRID);
        assertThat(parsed.records().getFirst().issues()).isEmpty();
        assertThat(parsed.records().getFirst().fields()).contains(field("MY_GRIDSQUARE_EXT", "AB34"),
                field("GRIDSQUARE_EXT", "AB"));
    }

    @Test
    void refusesMissingOrNonAsciiExchangeInsteadOfFillingDefaultsOrReplacingCharacters() {
        var base = List.of(field("FREQ", "14025"), field("MODE", "CW"), field("RST_SENT", "599"),
                field("RST_RCVD", "599"), field("SRX_STRING", "001"));
        assertThatThrownBy(() -> writer.write(document(base), CabrilloLayout.RST_EXCHANGE))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("STX_STRING");
        for (String invalid : List.of("中文", "two items", "001\r\nQSO: injected")) {
            var fields = new ArrayList<>(base);
            fields.add(field("STX_STRING", invalid));
            assertThatThrownBy(() -> writer.write(document(fields), CabrilloLayout.RST_EXCHANGE))
                    .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("STX_STRING");
        }
    }

    @Test
    void rejectsUnprojectedAdifValuesAndInvalidDates() {
        for (var fields : List.of(
                List.of(field("FREQ", "14.025"), field("MODE", "CW")),
                List.of(field("FREQ", "14025"), field("MODE", "FT8")))) {
            assertThatThrownBy(() -> writer.write(document(fields), CabrilloLayout.GRID))
                    .isInstanceOf(IllegalArgumentException.class);
        }
        var valid = document(List.of(field("FREQ", "144"), field("MODE", "FM"),
                field("MY_GRIDSQUARE", "OM89"), field("GRIDSQUARE", "PM95")));
        var fields = valid.records().getFirst().fields().stream()
                .map(field -> field.name().equals("QSO_DATE") ? field("QSO_DATE", "20260229") : field).toList();
        var invalidDate = new AdifDocument(valid.headerFields(), List.of(),
                List.of(new AdifDocument.Record(1, fields, List.of())), List.of());
        assertThatThrownBy(() -> writer.write(invalidDate, CabrilloLayout.GRID))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("QSO_DATE");
    }

    @Test
    void refusesSourceErrorsAndInjectedHeaders() {
        var issue = new AdifDocument.Issue("INVALID", "source error", null, null);
        var valid = document(List.of(field("FREQ", "144"), field("MODE", "FM"),
                field("MY_GRIDSQUARE", "OM89"), field("GRIDSQUARE", "PM95")));
        assertThatThrownBy(() -> writer.write(new AdifDocument(valid.headerFields(), List.of(),
                valid.records(), List.of(issue)), CabrilloLayout.GRID)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> writer.write(new AdifDocument(valid.headerFields(), List.of(),
                List.of(new AdifDocument.Record(1, valid.records().getFirst().fields(), List.of(issue))), List.of()),
                CabrilloLayout.GRID)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> writer.write(new AdifDocument(List.of(field("NAME", "hello\nEND-OF-LOG:")),
                List.of(), valid.records(), List.of()), CabrilloLayout.GRID)).isInstanceOf(IllegalArgumentException.class);
    }

    private static AdifDocument document(List<AdifDocument.Field> exchange) {
        var fields = new ArrayList<>(List.of(field("QSO_DATE", "20261207"), field("TIME_ON", "0930"),
                field("STATION_CALLSIGN", "BI1KBU/P"), field("CALL", "JA1ABC")));
        fields.addAll(exchange);
        return new AdifDocument(List.of(field("CONTEST", "MY-CONTEST"), field("CALLSIGN", "BI1KBU/P")),
                List.of(), List.of(new AdifDocument.Record(1, fields, List.of())), List.of());
    }

    private static AdifDocument.Field field(String name, String value) {
        return new AdifDocument.Field(name, value, null, Map.of());
    }
}
