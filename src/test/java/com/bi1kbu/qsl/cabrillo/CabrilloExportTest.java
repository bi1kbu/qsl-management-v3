package com.bi1kbu.qsl.cabrillo;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.bi1kbu.qsl.adif.AdifDocument;
import com.bi1kbu.qsl.adif.AdifExport;
import com.bi1kbu.qsl.adif.AdifMapper;
import com.bi1kbu.qsl.adif.AdifParser;
import com.bi1kbu.qsl.exportlog.ExportModels;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

class CabrilloExportTest {
    @Test void rstLayoutUsesCurrentFactsAndPreservesExchangeLeadingZeros() {
        var input = input("q1", Map.of("STX_STRING", "001", "SRX_STRING", "005"));
        var result = project(ExportModels.Format.CABRILLO_RST, input);
        assertThat(result.preview().canDownload()).isTrue();
        assertThat(values(result.document().headerFields())).containsEntry("CONTEST", "CQ-WW-CW")
            .containsEntry("CALLSIGN", "BI1KBU");
        assertThat(values(result.document().records().getFirst().fields())).containsEntry("FREQ", "14025")
            .containsEntry("MODE", "CW").containsEntry("TIME_ON", "1234")
            .containsEntry("STX_STRING", "001").containsEntry("SRX_STRING", "005");
        assertThat(result.preview().versions()).containsExactly(new ExportModels.Version("q1", 4L));
        assertThat(input.fields().freq()).isEqualByComparingTo("14.025");
        assertThat(result.preview().issues()).anyMatch(issue -> issue.fieldName().equals("STX") && issue.omitted());
    }

    @Test void numericSerialsAreUsedOnlyWhenExchangeStringsAreAbsent() {
        var result = project(ExportModels.Format.CABRILLO_RST, input("q1", Map.of()));
        assertThat(result.preview().canDownload()).isTrue();
        assertThat(values(result.document().records().getFirst().fields()))
            .containsEntry("STX_STRING", "1").containsEntry("SRX_STRING", "2");
        assertThat(result.preview().issues()).noneMatch(issue -> "STX".equals(issue.fieldName()) || "SRX".equals(issue.fieldName()));
    }

    @Test void missingContestRstAndExchangeCanBeCorrectedForThisOutputOnly() {
        var input = inputWithout("q1", "CONTEST_ID", "RST_SENT", "STX");
        assertThat(project(ExportModels.Format.CABRILLO_RST, input).preview().canDownload()).isFalse();
        var corrected = CabrilloExport.project(ExportModels.Format.CABRILLO_RST, List.of(input), List.of(
            correction("CONTEST_ID", "LOCAL-CONTEST"), correction("RST_SENT", "599"), correction("STX_STRING", "001")));
        assertThat(corrected.preview().canDownload()).isTrue();
        assertThat(values(corrected.document().headerFields())).containsEntry("CONTEST", "LOCAL-CONTEST");
        assertThat(input.fields().details().contestId()).isNull();
        assertThat(input.fields().details().rstSent()).isNull();
        assertThat(input.fields().details().stx()).isNull();
    }

    @Test void mixedContestsAndStationCallsignsCannotShareOneFile() {
        var first = input("q1", Map.of());
        var second = input("q2", Map.of("CONTEST_ID", "CQ-WPX-CW", "STATION_CALLSIGN", "BI1KBU/P"));
        var preview = CabrilloExport.project(ExportModels.Format.CABRILLO_RST, List.of(first, second), List.of()).preview();
        assertThat(preview.canDownload()).isFalse();
        assertThat(preview.issues()).extracting(ExportModels.Issue::code).contains("MIXED_CONTESTS", "MIXED_STATIONS");
    }

    @Test void gridLayoutPreservesKnownPrecisionAndReportsTimeAndOtherOmissions() {
        var result = project(ExportModels.Format.CABRILLO_GRID, input("q1", Map.of(
            "MY_GRIDSQUARE", "OM89DW", "GRIDSQUARE", "FN31PR", "TIME_ON", "123456")));
        assertThat(result.preview().canDownload()).isTrue();
        assertThat(values(result.document().records().getFirst().fields()))
            .containsEntry("MY_GRIDSQUARE", "OM89DW").containsEntry("GRIDSQUARE", "FN31PR").containsEntry("TIME_ON", "1234")
            .doesNotContainKeys("RST_SENT", "RST_RCVD", "STX_STRING", "SRX_STRING");
        assertThat(result.preview().issues()).extracting(ExportModels.Issue::code)
            .contains("SECONDS_OMITTED", "CABRILLO_FIELD_OMITTED").doesNotContain("GRID_PRECISION_OMITTED");
    }

    @Test void bandOnlyVhfExportsWithoutInventingAnExactFrequency() {
        var fields = base();
        fields.remove("FREQ");
        fields.put("BAND", "70cm");
        var result = project(ExportModels.Format.CABRILLO_RST, from("q1", fields));
        assertThat(result.preview().canDownload()).isTrue();
        assertThat(values(result.document().records().getFirst().fields())).containsEntry("FREQ", "432");
        assertThat(result.preview().rows().getFirst().fields()).anySatisfy(field -> {
            assertThat(field.name()).isEqualTo("FREQ");
            assertThat(field.value()).isNull();
        });
        fields.put("BAND", "20m");
        var hfBand = project(ExportModels.Format.CABRILLO_RST, from("q1", fields));
        assertThat(hfBand.preview().canDownload()).isTrue();
        assertThat(values(hfBand.document().records().getFirst().fields())).containsEntry("FREQ", "14000");
        fields.put("BAND", "17m");
        assertThat(project(ExportModels.Format.CABRILLO_RST, from("q1", fields)).preview().canDownload()).isFalse();
    }

    @Test void exactVhfFrequencyIsReportedAsLostAndSubKhzHfIsBlocked() {
        var vhf = project(ExportModels.Format.CABRILLO_RST, input("q1", Map.of("FREQ", "144.174", "BAND", "2m")));
        assertThat(vhf.preview().canDownload()).isTrue();
        assertThat(values(vhf.document().records().getFirst().fields())).containsEntry("FREQ", "144");
        assertThat(vhf.preview().issues()).anyMatch(issue -> issue.code().equals("FREQUENCY_PRECISION_OMITTED") && issue.omitted());
        var hf = project(ExportModels.Format.CABRILLO_RST, input("q1", Map.of("FREQ", "14.0255")));
        assertThat(hf.preview().canDownload()).isFalse();
        assertThat(hf.preview().issues()).extracting(ExportModels.Issue::code).contains("SUB_KHZ_PRECISION");
    }

    @Test void temporaryFrequencyCannotConflictWithTheCurrentBand() {
        var result = CabrilloExport.project(ExportModels.Format.CABRILLO_RST, List.of(input("q1", Map.of())),
            List.of(correction("FREQ", "7.025")));
        assertThat(result.preview().canDownload()).isFalse();
        assertThat(result.preview().issues()).extracting(ExportModels.Issue::code).contains("FREQUENCY_BAND_CONFLICT");
    }

    @ParameterizedTest
    @CsvSource({ "CW,CW", "FM,FM", "RTTY,RY", "SSB,PH", "AM,PH", "FT8,DG", "MFSK,DG", "PSK,DG" })
    void mapsOnlyExplicitlySupportedCurrentModes(String mode, String expected) {
        var result = project(ExportModels.Format.CABRILLO_RST, input("q1", Map.of("MODE", mode)));
        assertThat(result.preview().canDownload()).isTrue();
        assertThat(values(result.document().records().getFirst().fields())).containsEntry("MODE", expected);
    }

    @Test void preservedGenericModeIsUsedOnlyWhenTheCurrentModeIsAbsent() {
        var fields = base();
        fields.remove("MODE");
        fields.put("APP_QSLMANAGEMENT_CABRILLO_MODE", "PH");
        assertThat(values(project(ExportModels.Format.CABRILLO_RST, from("q1", fields)).document().records().getFirst().fields()))
            .containsEntry("MODE", "PH");
        fields.put("MODE", "CW");
        assertThat(values(project(ExportModels.Format.CABRILLO_RST, from("q1", fields)).document().records().getFirst().fields()))
            .containsEntry("MODE", "CW");
        fields.put("MODE", "DIGITALVOICE");
        var unsupported = project(ExportModels.Format.CABRILLO_RST, from("q1", fields));
        assertThat(unsupported.preview().canDownload()).isFalse();
        assertThat(unsupported.preview().issues()).extracting(ExportModels.Issue::code).contains("UNSUPPORTED_CABRILLO_MODE");
    }

    @Test void invalidDatesTimesGridsAndInjectedLinesAreBlocked() {
        var input = input("q1", Map.of());
        for (var correction : List.of(correction("QSO_DATE", "20260230"), correction("TIME_ON", "1260"),
                correction("STX_STRING", "001 002"), correction("CONTEST_ID", "CQ-WW-CW\r\nCALLSIGN: OTHER"))) {
            assertThat(CabrilloExport.project(ExportModels.Format.CABRILLO_RST, List.of(input), List.of(correction))
                .preview().canDownload()).as(correction.fieldName()).isFalse();
        }
        var grid = CabrilloExport.project(ExportModels.Format.CABRILLO_GRID, List.of(input),
            List.of(correction("MY_GRIDSQUARE", "ZZ99"), correction("GRIDSQUARE", "FN31")));
        assertThat(grid.preview().issues()).extracting(ExportModels.Issue::code).contains("INVALID_CABRILLO_GRID");
    }

    @Test void invalidCorrectionsAndEmptySelectionsAreRejected() {
        var input = input("q1", Map.of());
        for (var corrections : List.of(List.of(correction("NOTES", "anything")),
                List.of(correction("STX_STRING", "001"), correction("STX_STRING", "002")),
                List.of(new ExportModels.Correction("another", "STX_STRING", "001")))) {
            assertThatThrownBy(() -> CabrilloExport.project(ExportModels.Format.CABRILLO_RST, List.of(input), corrections))
                .isInstanceOf(IllegalArgumentException.class);
        }
        assertThat(CabrilloExport.project(ExportModels.Format.CABRILLO_RST, List.of(), List.of()).preview().canDownload()).isFalse();
    }

    @Test void transmitterIsPreservedAndUnknownRetainedFieldsAreReported() {
        var result = project(ExportModels.Format.CABRILLO_RST, input("q1", Map.of(
            "APP_QSLMANAGEMENT_CABRILLO_TRANSMITTER", "1", "APP_OTHER_NOTE", "original")));
        assertThat(result.preview().canDownload()).isTrue();
        assertThat(values(result.document().records().getFirst().fields()))
            .containsEntry("APP_QSLMANAGEMENT_CABRILLO_TRANSMITTER", "1");
        assertThat(result.preview().issues()).anyMatch(issue -> "APP_OTHER_NOTE".equals(issue.fieldName()) && issue.omitted());
    }

    @Test void unchangedCabrilloLongGridsRoundTripWithoutCorrections() {
        var input = longGridSource();
        var result = project(ExportModels.Format.CABRILLO_GRID, input);
        assertThat(result.preview().canDownload()).isTrue();
        assertThat(values(result.document().records().getFirst().fields()))
            .containsEntry("MY_GRIDSQUARE", "OM89QX12AB").containsEntry("GRIDSQUARE", "FN31PR45CD34");
        var bytes = new CabrilloWriter().write(result.document(), CabrilloLayout.GRID);
        var parsed = new CabrilloParser().parse(bytes, CabrilloLayout.GRID);
        assertThat(parsed.issues()).isEmpty();
        assertThat(new AdifMapper().mapAll(parsed, AdifParser.Format.ADI).getFirst().issues()).isEmpty();
        assertThat(values(parsed.records().getFirst().fields())).containsEntry("STX_STRING", "OM89QX12AB")
            .containsEntry("SRX_STRING", "FN31PR45CD34");
    }

    @Test void changedCurrentGridDoesNotSilentlyAcquireTheOldRetainedSuffix() {
        var imported = longGridSource();
        for (String current : List.of("PM95AA34", "PM95")) {
            var input = withMyGrid(imported, current);
            var result = project(ExportModels.Format.CABRILLO_GRID, input);
            assertThat(result.preview().canDownload()).isFalse();
            assertThat(result.preview().issues()).anyMatch(issue -> issue.code().equals("GRID_EXTENSION_REVIEW_REQUIRED")
                && issue.fieldName().equals("MY_GRIDSQUARE") && issue.blocking());
            assertThat(values(result.document().records().getFirst().fields())).doesNotContainKey("MY_GRIDSQUARE");
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"PM95", "PM95AA", "PM95AA34", "PM95AA34CD", "PM95AA34CD56"})
    void completeGridCorrectionOverridesTheOldSuffixWithoutChangingSourceFacts(String completeGrid) {
        var input = withMyGrid(longGridSource(), "PM95AA34");
        var originalFields = input.fields();
        var originalRetained = input.retained();
        var result = CabrilloExport.project(ExportModels.Format.CABRILLO_GRID, List.of(input),
            List.of(correction("MY_GRIDSQUARE", completeGrid)));
        assertThat(result.preview().canDownload()).isTrue();
        assertThat(values(result.document().records().getFirst().fields())).containsEntry("MY_GRIDSQUARE", completeGrid);
        assertThat(result.preview().issues()).anyMatch(issue -> issue.code().equals("GRID_EXTENSION_OMITTED")
            && issue.fieldName().equals("MY_GRIDSQUARE_EXT") && issue.omitted());
        assertThat(input.fields()).isSameAs(originalFields);
        assertThat(input.retained()).isSameAs(originalRetained);
        assertThat(input.fields().myGridsquare()).isEqualTo("PM95AA34");
        assertThat(input.retained()).anyMatch(value -> value.name().equals("MY_GRIDSQUARE_EXT") && value.field().value().equals("AB"));
    }

    @Test void adifGridExtensionWithoutAnUnchangedCabrilloSourceRequiresFullGridReview() {
        var input = input("q1", Map.of("MY_GRIDSQUARE", "OM89QX12", "MY_GRIDSQUARE_EXT", "AB",
            "GRIDSQUARE", "FN31", "STX_STRING", "OM89QX12AB"));
        var result = project(ExportModels.Format.CABRILLO_GRID, input);
        assertThat(result.preview().canDownload()).isFalse();
        assertThat(result.preview().issues()).extracting(ExportModels.Issue::code).contains("GRID_EXTENSION_REVIEW_REQUIRED");
    }

    @ParameterizedTest
    @CsvSource({ "ph,PH", "dg,DG" })
    void lowercaseGenericModesRoundTripThroughImportProjectionAndWriter(String originalMode, String wireMode) {
        String file = "START-OF-LOG: 3.0\r\nCONTEST: LOCAL-CONTEST\r\nCALLSIGN: BI1KBU\r\n"
            + "QSO: 14025 " + originalMode + " 2026-12-07 1234 BI1KBU 599 001 K1ABC 599 002\r\nEND-OF-LOG:\r\n";
        var parser = new CabrilloParser();
        var imported = parser.parse(file.getBytes(StandardCharsets.US_ASCII), CabrilloLayout.RST_EXCHANGE);
        var mapper = new AdifMapper();
        var mapping = mapper.mapAll(imported, AdifParser.Format.ADI).getFirst();
        assertThat(mapping.issues()).isEmpty();
        assertThat(mapping.fields().mode()).isNull();
        var source = new AdifExport.Input("q1", 4L, mapping.fields(), mapper.retainedValuesAll(imported, AdifParser.Format.ADI).getFirst());
        var result = project(ExportModels.Format.CABRILLO_RST, source);
        assertThat(result.preview().canDownload()).isTrue();
        var bytes = new CabrilloWriter().write(result.document(), CabrilloLayout.RST_EXCHANGE);
        assertThat(new String(bytes, StandardCharsets.US_ASCII)).contains("QSO: 14025 " + wireMode + " ");
        var reimported = parser.parse(bytes, CabrilloLayout.RST_EXCHANGE);
        assertThat(reimported.issues()).isEmpty();
        assertThat(mapper.mapAll(reimported, AdifParser.Format.ADI).getFirst().issues()).isEmpty();
    }

    private static AdifExport.Result project(ExportModels.Format format, AdifExport.Input input) {
        return CabrilloExport.project(format, List.of(input), List.of());
    }

    private static AdifExport.Input longGridSource() {
        String file = "START-OF-LOG: 3.0\r\nCONTEST: LOCAL-CONTEST\r\nCALLSIGN: BI1KBU\r\n"
            + "QSO: 14025 CW 2026-12-07 1234 BI1KBU OM89QX12AB K1ABC FN31PR45CD34\r\nEND-OF-LOG:\r\n";
        var document = new CabrilloParser().parse(file.getBytes(StandardCharsets.US_ASCII), CabrilloLayout.GRID);
        var mapper = new AdifMapper();
        var mapping = mapper.mapAll(document, AdifParser.Format.ADI).getFirst();
        assertThat(mapping.issues()).isEmpty();
        return new AdifExport.Input("q1", 4L, mapping.fields(), mapper.retainedValuesAll(document, AdifParser.Format.ADI).getFirst());
    }

    private static AdifExport.Input withMyGrid(AdifExport.Input input, String grid) {
        var fields = AdifExport.sourceFields(input.fields());
        fields.keySet().removeIf(name -> !AdifMapper.isMappedField(name));
        fields.put("MY_GRIDSQUARE", grid);
        return new AdifExport.Input(input.qsoId(), input.version(), from(input.qsoId(), fields).fields(), input.retained());
    }

    private static ExportModels.Correction correction(String name, String value) {
        return new ExportModels.Correction("q1", name, value);
    }

    private static AdifExport.Input input(String id, Map<String, String> changes) {
        var fields = base();
        fields.putAll(changes);
        return from(id, fields);
    }

    private static AdifExport.Input inputWithout(String id, String... names) {
        var fields = base();
        for (var name : names) fields.remove(name);
        return from(id, fields);
    }

    private static Map<String, String> base() {
        var fields = new LinkedHashMap<String, String>();
        fields.putAll(Map.of("QSO_DATE", "20261207", "TIME_ON", "1234", "STATION_CALLSIGN", "BI1KBU",
            "CALL", "K1ABC", "MODE", "CW", "FREQ", "14.025", "BAND", "20m", "CONTEST_ID", "CQ-WW-CW"));
        fields.putAll(Map.of("RST_SENT", "599", "RST_RCVD", "599", "STX", "1", "SRX", "2"));
        return fields;
    }

    private static AdifExport.Input from(String id, Map<String, String> fields) {
        var record = new AdifDocument.Record(1, fields.entrySet().stream()
            .map(entry -> new AdifDocument.Field(entry.getKey(), entry.getValue(), null, Map.of())).toList(), List.of());
        var document = new AdifDocument(List.of(), List.of(), List.of(record), List.of());
        var mapper = new AdifMapper();
        var mapping = mapper.map(document, record, AdifParser.Format.ADI);
        assertThat(mapping.issues()).isEmpty();
        return new AdifExport.Input(id, 4L, mapping.fields(), mapper.retainedValues(document, record, AdifParser.Format.ADI));
    }

    private static Map<String, String> values(List<AdifDocument.Field> fields) {
        return fields.stream().collect(Collectors.toMap(AdifDocument.Field::name, AdifDocument.Field::value));
    }
}
