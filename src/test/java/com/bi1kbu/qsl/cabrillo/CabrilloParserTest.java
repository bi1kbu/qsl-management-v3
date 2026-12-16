package com.bi1kbu.qsl.cabrillo;

import static org.assertj.core.api.Assertions.assertThat;

import com.bi1kbu.qsl.adif.AdifDocument;
import com.bi1kbu.qsl.adif.AdifMapper;
import com.bi1kbu.qsl.adif.AdifParser;
import com.bi1kbu.qsl.adif.AdifWriter;
import java.nio.charset.StandardCharsets;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

class CabrilloParserTest {
    private static final String RST_QSO = "QSO: 14025 CW 2026-12-07 0930 BI1KBU/P 599 0007 JA1ABC 579 0023 1";
    private final CabrilloParser parser = new CabrilloParser();

    @ParameterizedTest
    @ValueSource(strings = {"2.0", "3.0"})
    void mapsKnownFactsAndRetainsTextExchangesAndUnknownHeaders(String version) {
        var document = parse("START-OF-LOG: " + version + "\nCONTEST: MY-LOCAL-CONTEST\n"
                + "X-CUSTOM: first value\nX-CUSTOM: second value\n" + RST_QSO + "\nEND-OF-LOG:\n",
                CabrilloLayout.RST_EXCHANGE);
        var record = document.records().getFirst();

        assertThat(document.issues()).isEmpty();
        assertThat(record.issues()).isEmpty();
        assertThat(value(record, "FREQ")).isEqualTo("14.025");
        assertThat(value(record, "QSO_DATE")).isEqualTo("20261207");
        assertThat(value(record, "TIME_ON")).isEqualTo("0930");
        assertThat(value(record, "STATION_CALLSIGN")).isEqualTo("BI1KBU/P");
        assertThat(value(record, "CALL")).isEqualTo("JA1ABC");
        assertThat(value(record, "STX_STRING")).isEqualTo("0007");
        assertThat(value(record, "SRX_STRING")).isEqualTo("0023");
        assertThat(value(record, "CONTEST_ID")).isEqualTo("MY-LOCAL-CONTEST");
        assertThat(value(record, "STX")).isNull();
        assertThat(value(record, "SRX")).isNull();
        assertThat(value(record, CabrilloParser.APP_PREFIX + "QSO")).isEqualTo(RST_QSO);
        assertThat(value(record, CabrilloParser.APP_PREFIX + "TRANSMITTER")).isEqualTo("1");
        assertThat(document.headerFields()).filteredOn(field -> field.name().equals("X-CUSTOM"))
                .extracting(AdifDocument.Field::value).containsExactly("first value", "second value");
        assertThat(document.headerFields().get(2).attributes()).containsEntry("rawLine", "X-CUSTOM: first value");

        var mapping = new AdifMapper().map(document, record, AdifParser.Format.ADI);
        assertThat(mapping.valid()).isTrue();
        assertThat(mapping.fields().details().contestId()).isEqualTo("MY-LOCAL-CONTEST");
        var retained = new AdifMapper().retainedValues(document, record, AdifParser.Format.ADI);
        assertThat(retained).extracting(item -> item.field().name())
                .contains("STX_STRING", "SRX_STRING", CabrilloParser.APP_PREFIX + "QSO");
        // APP metadata remains a valid external ADX field, including the original Cabrillo mode.
        byte[] adx = new AdifWriter().write(AdifWriter.Format.ADX,
                new AdifDocument(List.of(), List.of(), List.of(record), List.of()));
        assertThat(new String(adx, StandardCharsets.UTF_8)).contains("PROGRAMID=\"QSLMANAGEMENT\"",
                "FIELDNAME=\"CABRILLO_MODE\"");
    }

    @ParameterizedTest
    @CsvSource({"CW,CW", "FM,FM", "RY,RTTY", "PH,", "DG,"})
    void genericPhoneAndDigitalModesRemainUnknownInsteadOfBeingInvented(String code, String expected) {
        var document = log(RST_QSO.replace(" CW ", " " + code + " "), CabrilloLayout.RST_EXCHANGE);
        var record = document.records().getFirst();
        var mapping = new AdifMapper().map(document, record);

        assertThat(value(record, "MODE")).isEqualTo(expected);
        assertThat(value(record, CabrilloParser.APP_PREFIX + "MODE")).isEqualTo(code);
        assertThat(mapping.valid()).isTrue();
        if (expected == null) {
            assertThat(mapping.fields().mode()).isNull();
            assertThat(mapping.missing()).contains("MODE");
        }
    }

    @ParameterizedTest
    @CsvSource({"1800,160m", "3500,80m", "7000,40m", "14000,20m", "21000,15m", "28000,10m",
            "50,6m", "70,4m", "144,2m", "222,1.25m", "432,70cm", "902,33cm", "1.2G,23cm",
            "2.3G,13cm", "3.4G,9cm", "5.7G,6cm", "10G,3cm", "24G,1.25cm", "47G,6mm",
            "75G,4mm", "122G,2.5mm", "134G,2mm", "241G,1mm", "LIGHT,submm"})
    void bandMarkersDoNotInventExactFrequencies(String token, String band) {
        var document = log(RST_QSO.replace("14025", token), CabrilloLayout.RST_EXCHANGE);
        var record = document.records().getFirst();
        assertThat(record.issues()).isEmpty();
        assertThat(value(record, "BAND")).isEqualTo(band);
        assertThat(value(record, "FREQ")).isNull();
        assertThat(value(record, CabrilloParser.APP_PREFIX + "FREQ")).isEqualTo(token);
        assertThat(new AdifMapper().map(document, record).valid()).isTrue();
    }

    @ParameterizedTest
    @CsvSource({"1,0.001", "137,0.137", "475,0.475", "14025,14.025", "40000,40", "49999,49.999"})
    void integerKilohertzOutsideBandMarkersIsAnExactFrequency(String token, String mhz) {
        var record = log(RST_QSO.replace("14025", token), CabrilloLayout.RST_EXCHANGE).records().getFirst();
        assertThat(record.issues()).isEmpty();
        assertThat(value(record, "FREQ")).isEqualTo(mhz);
    }

    @Test
    void gridLayoutPreservesExchangeAndMapsBothGridsWithoutAddingReports() {
        var document = log("QSO: 144 FM 2026-12-07 2359 BI1KBU/P om89qx JA1ABC pm95 0", CabrilloLayout.GRID);
        var record = document.records().getFirst();
        assertThat(record.issues()).isEmpty();
        assertThat(value(record, "MY_GRIDSQUARE")).isEqualTo("OM89QX");
        assertThat(value(record, "GRIDSQUARE")).isEqualTo("PM95");
        assertThat(value(record, "STX_STRING")).isEqualTo("om89qx");
        assertThat(value(record, "SRX_STRING")).isEqualTo("pm95");
        assertThat(value(record, "RST_SENT")).isNull();
        assertThat(value(record, "RST_RCVD")).isNull();
        assertThat(new AdifMapper().map(document, record).valid()).isTrue();
    }

    @ParameterizedTest
    @ValueSource(strings = {"OM89QX12AB", "OM89QX12AB34"})
    void extendedGridsUseAdifExtensionsAndPreserveTheCompleteExchange(String grid) {
        var document = log("QSO: 144 FM 2026-12-07 2359 BI1KBU " + grid + " JA1ABC " + grid,
                CabrilloLayout.GRID);
        var record = document.records().getFirst();
        var mapper = new AdifMapper();
        var mapping = mapper.map(document, record);
        assertThat(mapping.valid()).isTrue();
        assertThat(mapping.fields().myGridsquare()).isEqualTo("OM89QX12");
        assertThat(mapping.fields().gridsquare()).isEqualTo("OM89QX12");
        assertThat(value(record, "MY_GRIDSQUARE_EXT")).isEqualTo(grid.substring(8));
        assertThat(value(record, "GRIDSQUARE_EXT")).isEqualTo(grid.substring(8));
        assertThat(value(record, "STX_STRING")).isEqualTo(grid);
        assertThat(value(record, "SRX_STRING")).isEqualTo(grid);
        assertThat(mapper.retainedValues(document, record, AdifParser.Format.ADI))
                .extracting(item -> item.field().name()).contains("MY_GRIDSQUARE_EXT", "GRIDSQUARE_EXT");
    }

    @Test
    void malformedAndExcludedRowsDoNotPreventOtherRowsFromMapping() {
        var document = log(RST_QSO + "\n"
                + RST_QSO.replace("QSO:", "X-QSO:") + "\n"
                + "QSO: 14025 CW 2026-12-07 0930 BI1KBU 599 EXTRA 0007 JA1ABC 599 EXTRA 0023\n"
                + RST_QSO.replace("2026-12-07", "2026-02-29") + "\n"
                + RST_QSO, CabrilloLayout.RST_EXCHANGE);
        var mappings = new AdifMapper().mapAll(document, AdifParser.Format.ADI);
        assertThat(document.issues()).isEmpty();
        assertThat(mappings).extracting(AdifMapper.Mapping::valid).containsExactly(true, false, false, false, true);
        assertThat(document.records().get(1).issues()).extracting(AdifDocument.Issue::code)
                .contains("EXCLUDED_CABRILLO_QSO");
        assertThat(value(document.records().get(1), CabrilloParser.APP_PREFIX + "QSO")).startsWith("X-QSO:");
        assertThat(document.records().get(2).issues()).extracting(AdifDocument.Issue::code)
                .contains("INVALID_CABRILLO_COLUMNS");
    }

    @ParameterizedTest
    @ValueSource(strings = {"0", "50000", "144.3", "7MHz", "UNKNOWN"})
    void rejectsUnspecifiedFrequencyUnitsAndOutOfRangeValues(String token) {
        var record = log(RST_QSO.replace("14025", token), CabrilloLayout.RST_EXCHANGE).records().getFirst();
        assertThat(record.issues()).anyMatch(issue -> "FREQ".equals(issue.fieldName()));
        assertThat(value(record, "FREQ")).isNull();
    }

    @Test
    void rejectsInvalidModeTimeTransmitterAndGridWithoutInventingDefaults() {
        for (String invalid : List.of(RST_QSO.replace(" CW ", " FT8 "), RST_QSO.replace("0930", "2400"),
                RST_QSO.substring(0, RST_QSO.length() - 1) + "2", RST_QSO.replace("599", "---"))) {
            assertThat(log(invalid, CabrilloLayout.RST_EXCHANGE).records().getFirst().issues()).isNotEmpty();
        }
        assertThat(log("QSO: 144 FM 2026-12-07 0930 BI1KBU ZZ99 JA1ABC PM95", CabrilloLayout.GRID)
                .records().getFirst().issues()).anyMatch(issue -> "MY_GRIDSQUARE".equals(issue.fieldName()));
        assertThat(log(RST_QSO, CabrilloLayout.GRID).records().getFirst().issues())
                .anyMatch(issue -> issue.code().equals("INVALID_CABRILLO_COLUMNS"));
    }

    @Test
    void incompleteOrInvalidEnvelopeBlocksEveryRecordEvenThroughExistingMapper() {
        for (String invalid : List.of(RST_QSO + "\nEND-OF-LOG:", "START-OF-LOG: 3.0\n" + RST_QSO,
                "START-OF-LOG: 1.0\n" + RST_QSO + "\nEND-OF-LOG:",
                "START-OF-LOG: 3.0\n" + RST_QSO + "\nEND-OF-LOG:\nNAME: after end",
                "START-OF-LOG: 3.0\nCONTEST: FIRST\nCONTEST: SECOND\n" + RST_QSO + "\nEND-OF-LOG:")) {
            var document = parse(invalid, CabrilloLayout.RST_EXCHANGE);
            assertThat(document.issues()).isNotEmpty();
            assertThat(new AdifMapper().mapAll(document, AdifParser.Format.ADI))
                    .allMatch(mapping -> !mapping.valid());
        }
    }

    @Test
    void rejectsNonAsciiBytesWithoutReplacementOrEncodingGuessing() {
        byte[] bytes = "START-OF-LOG: 3.0\nNAME: 中文\nEND-OF-LOG:".getBytes(StandardCharsets.UTF_8);
        var document = parser.parse(bytes, CabrilloLayout.RST_EXCHANGE);
        assertThat(document.records()).isEmpty();
        assertThat(document.issues()).extracting(AdifDocument.Issue::code).containsExactly("INVALID_CABRILLO_ENCODING");
    }

    @Test
    void appliesTheSameExchangeAndCallsignLimitsAsExport() {
        var boundary = log(RST_QSO.replace("0007", "X".repeat(CabrilloValues.MAX_EXCHANGE_LENGTH)),
                CabrilloLayout.RST_EXCHANGE).records().getFirst();
        assertThat(boundary.issues()).isEmpty();
        for (String invalid : List.of(RST_QSO.replace("0007", "X".repeat(CabrilloValues.MAX_EXCHANGE_LENGTH + 1)),
                RST_QSO.replace("BI1KBU/P", "A".repeat(CabrilloValues.MAX_CALLSIGN_LENGTH + 1)),
                RST_QSO.replace("BI1KBU/P", "BI1KBU//P"), RST_QSO.replace("599", "699"))) {
            assertThat(log(invalid, CabrilloLayout.RST_EXCHANGE).records().getFirst().issues()).isNotEmpty();
        }
    }

    private AdifDocument log(String rows, CabrilloLayout layout) {
        return parse("START-OF-LOG: 3.0\r\n" + rows + "\r\nEND-OF-LOG:\r\n", layout);
    }

    private AdifDocument parse(String text, CabrilloLayout layout) {
        return parser.parse(text.getBytes(StandardCharsets.US_ASCII), layout);
    }

    private static String value(AdifDocument.Record record, String name) {
        return record.fields().stream().filter(field -> field.name().equals(name))
                .map(AdifDocument.Field::value).findFirst().orElse(null);
    }
}
