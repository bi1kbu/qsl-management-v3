package com.bi1kbu.qsl.adif;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.bi1kbu.qsl.exportlog.ExportModels;
import com.bi1kbu.qsl.qso.QsoFields;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class AdifExportTest {
    @Test
    void adiPrefersCurrentOrdinaryTextAndReportsSeparateIntlSource() {
        var result = AdifExport.project(AdifWriter.Format.ADI,
                List.of(input("q1", "北京", List.of(retained("QTH_INTL", "上海", "I")))), List.of());
        assertEquals("BEIJING", value(result, "QTH"));
        assertEquals(1, result.document().records().getFirst().fields().stream()
                .filter(field -> field.name().equals("QTH")).count());
        assertTrue(result.preview().issues().stream().anyMatch(issue -> issue.code().equals("INTL_OMITTED")
                && issue.fieldName().equals("QTH_INTL") && issue.omitted()));
    }

    @Test
    void intlOnlyIsTransliteratedForAdiAndPreservedForAdx() {
        var input = input("q1", null, List.of(retained("QTH_INTL", "北京", "I")));
        var adi = AdifExport.project(AdifWriter.Format.ADI, List.of(input), List.of());
        var adx = AdifExport.project(AdifWriter.Format.ADX, List.of(input), List.of());
        assertEquals("BEIJING", value(adi, "QTH"));
        assertEquals("北京", value(adx, "QTH_INTL"));
        assertFalse(adx.document().records().getFirst().fields().stream()
                .anyMatch(field -> field.name().equals("QTH")));
    }

    @Test
    void phraseAndMixedAsciiCanBeReviewedAndCorrectedWithoutChangingSource() {
        var input = input("q1", "CQ 重庆女台", List.of());
        var automatic = AdifExport.project(AdifWriter.Format.ADI, List.of(input), List.of());
        assertEquals("CQ CHONGQINGNVTAI", value(automatic, "QTH"));
        var corrected = AdifExport.project(AdifWriter.Format.ADI, List.of(input),
                List.of(new ExportModels.Correction("q1", "QTH", "CQ CHONGQING")));
        assertEquals("CQ CHONGQING", value(corrected, "QTH"));
        assertEquals("CQ 重庆女台", corrected.preview().rows().getFirst().fields().stream()
                .filter(field -> field.name().equals("QTH")).findFirst().orElseThrow().original());
        assertThrows(IllegalArgumentException.class, () -> AdifExport.project(AdifWriter.Format.ADI,
                List.of(input), List.of(new ExportModels.Correction("q1", "MYSTERY", "X"))));
    }

    @Test
    void unconvertibleCharacterBlocksUntilAsciiCorrection() {
        var input = input("q1", "北京🙂", List.of());
        var blocked = AdifExport.project(AdifWriter.Format.ADI, List.of(input), List.of());
        assertFalse(blocked.preview().canDownload());
        assertTrue(blocked.preview().issues().stream().anyMatch(issue -> issue.code().equals("UNCONVERTIBLE_TEXT")
                && issue.fieldName().equals("QTH") && issue.blocking()));
        var corrected = AdifExport.project(AdifWriter.Format.ADI, List.of(input),
                List.of(new ExportModels.Correction("q1", "QTH", "BEIJING")));
        assertTrue(corrected.preview().canDownload());
        assertEquals("BEIJING", value(corrected, "QTH"));
    }

    @Test
    void fileWideUserdefAndAppTypeConflictsBlockButPreserveFields() {
        var one = definition("1", "MY_TAG", "S");
        var two = definition("8", "MY_TAG", "N");
        var first = input("q1", null, List.of(value("MY_TAG", "A", "S", one),
                retained("APP_LOG_FIELD", "A", "S")));
        var second = input("q2", null, List.of(value("MY_TAG", "2", "N", two),
                retained("APP_LOG_FIELD", "2", "N")));
        var result = AdifExport.project(AdifWriter.Format.ADI, List.of(first, second), List.of());
        assertFalse(result.preview().canDownload());
        assertTrue(result.preview().issues().stream().anyMatch(issue -> issue.code().equals("USERDEF_CONFLICT")));
        assertTrue(result.preview().issues().stream().anyMatch(issue -> issue.code().equals("APP_TYPE_CONFLICT")));
        assertEquals(2, result.document().records().size());
        assertEquals(1, result.document().definitions().size());
    }

    @Test
    void sameUserdefSemanticsWithDifferentSourceNumbersAreOneDefinition() {
        var first = input("q1", null, List.of(value("MY_TAG", "A", "S",
                definition("1", "MY_TAG", "S"))));
        var second = input("q2", null, List.of(value("MY_TAG", "B", "S",
                definition("19", "MY_TAG", "S"))));
        var result = AdifExport.project(AdifWriter.Format.ADI, List.of(first, second), List.of());
        assertTrue(result.preview().canDownload());
        assertEquals(1, result.document().definitions().size());
    }

    @Test
    void adxMovesChineseOrdinaryToIntlAndReportsUnmappedLocalFacts() {
        var input = input("q1", "北京", List.of());
        var result = AdifExport.project(AdifWriter.Format.ADX, List.of(input), List.of());
        assertEquals("北京", value(result, "QTH_INTL"));
        assertFalse(result.document().records().getFirst().fields().stream()
                .anyMatch(field -> field.name().equals("QTH")));
        assertTrue(result.preview().canDownload());
    }

    @Test
    void adxAsciiOrdinaryFieldCanBeCorrectedAlongsideIndependentIntl() {
        var input = input("q1", "Beijing", List.of(retained("QTH_INTL", "北京", "I")));
        var result = AdifExport.project(AdifWriter.Format.ADX, List.of(input),
                List.of(new ExportModels.Correction("q1", "QTH", "Beijing city")));
        assertEquals("Beijing city", value(result, "QTH"));
        assertEquals("北京", value(result, "QTH_INTL"));
        assertTrue(result.preview().rows().getFirst().fields().stream()
                .filter(field -> field.name().equals("QTH")).findFirst().orElseThrow().editable());
    }

    @Test
    void adxDifferentChineseSourcesBlockOnBothFields() {
        var input = input("q1", "北京", List.of(retained("QTH_INTL", "上海", "I")));
        var result = AdifExport.project(AdifWriter.Format.ADX, List.of(input), List.of());
        assertFalse(result.preview().canDownload());
        assertTrue(result.preview().issues().stream().anyMatch(issue -> issue.blocking()
                && issue.fieldName().equals("QTH")));
        assertTrue(result.preview().issues().stream().anyMatch(issue -> issue.blocking()
                && issue.fieldName().equals("QTH_INTL")));
        assertThrows(IllegalArgumentException.class, () -> AdifExport.project(AdifWriter.Format.ADX,
                List.of(input), List.of(new ExportModels.Correction("q1", "QTH", "BEIJING"))));
    }

    @Test
    void adxAmbiguousAppNameIsReportedAsOmitted() {
        var input = input("q1", null, List.of(retained("APP_LOG_FIELD_PART", "A", "S")));
        var result = AdifExport.project(AdifWriter.Format.ADX, List.of(input), List.of());
        assertTrue(result.preview().issues().stream().anyMatch(issue -> issue.code().equals("AMBIGUOUS_APP_OMITTED")
                && issue.omitted() && issue.fieldName().equals("APP_LOG_FIELD_PART")));
        assertFalse(result.document().records().getFirst().fields().stream()
                .anyMatch(field -> field.name().equals("APP_LOG_FIELD_PART")));
    }

    @Test
    void adxUnsupportedOrdinaryCharacterCanReceiveAsciiCorrection() {
        var input = input("q1", "Beijing🙂", List.of());
        var blocked = AdifExport.project(AdifWriter.Format.ADX, List.of(input), List.of());
        assertFalse(blocked.preview().canDownload());
        assertTrue(blocked.preview().issues().stream().anyMatch(issue -> issue.code().equals("UNCONVERTIBLE_TEXT")));
        var corrected = AdifExport.project(AdifWriter.Format.ADX, List.of(input),
                List.of(new ExportModels.Correction("q1", "QTH", "Beijing")));
        assertTrue(corrected.preview().canDownload());
        assertEquals("Beijing", value(corrected, "QTH"));
    }

    @Test
    void officialImportOnlyFieldAndModeRulesAreAppliedWithoutGuessing() {
        var input = input("q1", null, List.of(retained("GUEST_OP", "BI1KBU", "S"),
                retained("VE_PROV", "ON", "S")), "C4FM");
        var result = AdifExport.project(AdifWriter.Format.ADI, List.of(input), List.of());
        assertEquals("BI1KBU", value(result, "OPERATOR"));
        assertEquals("ON", value(result, "STATE"));
        assertEquals("DIGITALVOICE", value(result, "MODE"));
        assertEquals("C4FM", value(result, "SUBMODE"));
        assertTrue(result.preview().issues().stream().anyMatch(issue -> issue.code().equals("IMPORT_ONLY_MODE_CONVERTED")));
    }

    @Test
    void longGridIsSplitAccordingToAdifAndEmptyScopeCannotDownload() {
        QsoFields fields = new QsoFields(LocalDate.of(2026, 10, 23), "12:34", "BI1KBU", "K1ABC",
                "SSB", "20m", null, null, null, null, null, "FN01MH42BQ",
                null, null, null, null, null, null, null, null, null);
        var result = AdifExport.project(AdifWriter.Format.ADI,
                List.of(new AdifExport.Input("q1", 1L, fields, List.of())), List.of());
        assertEquals("FN01MH42", value(result, "GRIDSQUARE"));
        assertEquals("BQ", value(result, "GRIDSQUARE_EXT"));
        assertFalse(AdifExport.project(AdifWriter.Format.ADI, List.of(), List.of()).preview().canDownload());
    }

    @Test
    void selectedHistoricalRecordWithoutExportableValuesBlocksDownload() {
        QsoFields empty = new QsoFields(null, null, null, null, null, null, null,
                null, null, null, null, null, null, null, null, null, null, null, null, null, null);
        var result = AdifExport.project(AdifWriter.Format.ADI,
                List.of(new AdifExport.Input("q-empty", 1L, empty, List.of())), List.of());
        assertFalse(result.preview().canDownload());
        assertTrue(result.preview().issues().stream().anyMatch(issue -> issue.blocking()
                && issue.qsoId().equals("q-empty") && issue.code().equals("EMPTY_RECORD")));
    }

    @Test
    void identifiersCannotBeCorrectedOrTransliteratedInExportPreview() {
        var input = input("q1", null, List.of(retained("OPERATOR", "BI1KBU", "S")));
        var preview = AdifExport.project(AdifWriter.Format.ADI, List.of(input), List.of()).preview();
        for (String name : List.of("CALL", "STATION_CALLSIGN", "OPERATOR")) {
            assertFalse(preview.rows().getFirst().fields().stream()
                    .filter(field -> field.name().equals(name)).findFirst().orElseThrow().editable());
            assertThrows(IllegalArgumentException.class, () -> AdifExport.project(AdifWriter.Format.ADI,
                    List.of(input), List.of(new ExportModels.Correction("q1", name, "K2ABC"))));
        }

        QsoFields invalid = new QsoFields(LocalDate.of(2026, 10, 23), "12:34", "台站", "对方",
                "SSB", "20m", null, null, null, null, null, null,
                null, null, null, null, null, null, null, null, null);
        var blocked = AdifExport.project(AdifWriter.Format.ADI,
                List.of(new AdifExport.Input("bad-id", 1L, invalid, List.of())), List.of()).preview();
        assertFalse(blocked.canDownload());
        assertTrue(blocked.issues().stream().anyMatch(issue -> issue.fieldName().equals("CALL")
                && issue.code().equals("INVALID_STANDARD_VALUE") && issue.blocking()));
        assertTrue(blocked.issues().stream().anyMatch(issue -> issue.fieldName().equals("STATION_CALLSIGN")
                && issue.code().equals("INVALID_STANDARD_VALUE") && issue.blocking()));
        assertFalse(blocked.issues().stream().anyMatch(issue -> issue.code().equals("TRANSLITERATED")));
    }

    @Test
    void importOnlyOutOfRangeAnglesAreNormalizedForOutput() {
        var input = input("q1", null, List.of(retained("ANT_AZ", "370", "N"),
                retained("ANT_EL", "100", "N")));
        var result = AdifExport.project(AdifWriter.Format.ADI, List.of(input), List.of());
        assertEquals("10", value(result, "ANT_AZ"));
        assertEquals("80", value(result, "ANT_EL"));
        assertTrue(result.preview().issues().stream()
                .anyMatch(issue -> issue.code().equals("IMPORT_ONLY_ANGLE_NORMALIZED")));
    }

    private static AdifExport.Input input(String id, String qth, List<AdifRetainedValues.Value> retained) {
        return input(id, qth, retained, "SSB");
    }

    private static AdifExport.Input input(String id, String qth, List<AdifRetainedValues.Value> retained,
            String mode) {
        QsoFields fields = new QsoFields(LocalDate.of(2026, 10, 23), "12:34", "BI1KBU", "K1ABC",
                mode, "20m", null, null, null, qth, null, null,
                null, null, null, null, null, null, null, null, null);
        return new AdifExport.Input(id, 1L, fields, retained);
    }

    private static AdifRetainedValues.Value retained(String name, String text, String type) {
        return value(name, text, type, null);
    }

    private static AdifRetainedValues.Value value(String name, String text, String type,
            AdifDocument.Definition definition) {
        return new AdifRetainedValues.Value(new AdifDocument.Field(name, text, type, Map.of()),
                definition, type);
    }

    private static AdifDocument.Definition definition(String id, String name, String type) {
        return new AdifDocument.Definition(id, name, type, null, null, Map.of(),
                new AdifDocument.Field("USERDEF" + id, name + "," + type, null, Map.of()));
    }

    private static String value(AdifExport.Result result, String name) {
        return result.document().records().getFirst().fields().stream()
                .filter(field -> field.name().equals(name)).findFirst().orElseThrow().value();
    }
}
