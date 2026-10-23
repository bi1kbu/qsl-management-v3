package com.bi1kbu.qsl.adif;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class AdifWriterTest {
    private final AdifWriter writer = new AdifWriter();
    private final AdifParser parser = new AdifParser();

    @Test
    void adiRecalculatesLengthsAndPreservesMinutesAndCrLf() {
        var document = document(List.of(), List.of(), List.of(
                field("TIME_ON", "0930", "T"),
                field("NOTES", "A\r\n<B>", "M")));

        byte[] bytes = writer.write(AdifWriter.Format.ADI, document);
        String output = new String(bytes, StandardCharsets.US_ASCII);
        var parsed = parser.parse(bytes, AdifParser.Format.ADI);

        assertThat(output).contains("<TIME_ON:4:T>0930", "<NOTES:6:M>A\r\n<B>", "<EOH>\r\n", "<EOR>\r\n");
        assertThat(parsed.issues()).isEmpty();
        assertThat(parsed.records().getFirst().fields()).extracting(AdifDocument.Field::value)
                .containsExactly("0930", "A\r\n<B>");
    }

    @Test
    void adxEscapesTextAndPreservesUtf8AndCrLfOnRoundTrip() {
        var document = document(List.of(), List.of(), List.of(
                field("TIME_ON", "0930", "T"),
                field("COMMENT_INTL", "北京 & <南> \"东\"", "I"),
                field("NOTES_INTL", "甲\r\n乙", "G")));

        byte[] bytes = writer.write(AdifWriter.Format.ADX, document);
        String output = new String(bytes, StandardCharsets.UTF_8);
        var parsed = parser.parse(bytes, AdifParser.Format.ADX);

        assertThat(output).startsWith("<?xml version=\"1.0\" encoding=\"UTF-8\"?>\r\n<ADX>");
        assertThat(output).contains("<COMMENT_INTL>北京 &amp; &lt;南&gt; &quot;东&quot;</COMMENT_INTL>");
        assertThat(output).contains("<NOTES_INTL>甲&#13;&#10;乙</NOTES_INTL>");
        assertThat(parsed.issues()).isEmpty();
        assertThat(parsed.records().getFirst().fields()).extracting(AdifDocument.Field::value)
                .containsExactly("0930", "北京 & <南> \"东\"", "甲\r\n乙");
    }

    @Test
    void userDefinitionsAreRenumberedAndConstraintsSurviveBothFormats() {
        var definitions = List.of(
                definition("9", "SIZE", "E", "{S,M}", null),
                definition("7", "LEVEL", "N", null, "{1:5}"));
        var document = document(List.of(field("USERDEF9", "stale", "S")), definitions,
                List.of(field("SIZE", "M", "E"), field("LEVEL", "3", "N")));

        byte[] adi = writer.write(AdifWriter.Format.ADI, document);
        byte[] adx = writer.write(AdifWriter.Format.ADX, document);
        String adiText = new String(adi, StandardCharsets.US_ASCII);
        String adxText = new String(adx, StandardCharsets.UTF_8);

        assertThat(adiText).contains("<USERDEF1:10:E>SIZE,{S,M}", "<USERDEF2:11:N>LEVEL,{1:5}");
        assertThat(adiText).doesNotContain("USERDEF9", "USERDEF7");
        assertThat(adxText).contains("<USERDEF FIELDID=\"1\" TYPE=\"E\" ENUM=\"{S,M}\">SIZE</USERDEF>");
        assertThat(adxText).contains("<USERDEF FIELDID=\"2\" TYPE=\"N\" RANGE=\"{1:5}\">LEVEL</USERDEF>");
        assertThat(adxText).contains("<USERDEF FIELDNAME=\"SIZE\">M</USERDEF>");
        assertThat(parser.parse(adi, AdifParser.Format.ADI).definitions())
                .extracting(AdifDocument.Definition::fieldId).containsExactly("1", "2");
        var parsedAdx = parser.parse(adx, AdifParser.Format.ADX);
        assertThat(parsedAdx.issues()).isEmpty();
        assertThat(new String(writer.write(AdifWriter.Format.ADI, parsedAdx), StandardCharsets.US_ASCII))
                .contains("<SIZE:1:E>M", "<LEVEL:1:N>3");
    }

    @Test
    void appAttributesKeepTheOriginalAdxSplitAndRequireUniqueFallback() {
        var app = new AdifDocument.Field("APP_LOG_TOOL_BIRTH_DAY", "19470726", "D",
                Map.of("PROGRAMID", "LOG_TOOL", "FIELDNAME", "BIRTH_DAY", "TYPE", "D"));
        String output = new String(writer.write(AdifWriter.Format.ADX,
                document(List.of(), List.of(), List.of(app))), StandardCharsets.UTF_8);

        assertThat(output).contains("<APP PROGRAMID=\"LOG_TOOL\" FIELDNAME=\"BIRTH_DAY\" TYPE=\"D\">19470726</APP>");
        assertThatThrownBy(() -> writer.write(AdifWriter.Format.ADX,
                document(List.of(), List.of(), List.of(field("APP_LOG_TOOL_BIRTH_DAY", "x", "S")))))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("APP PROGRAMID and FIELDNAME cannot be uniquely recovered for ADX");
        String unique = new String(writer.write(AdifWriter.Format.ADX,
                document(List.of(), List.of(), List.of(field("APP_LOG_BIRTHDAY", "x", "S")))),
                StandardCharsets.UTF_8);
        assertThat(unique).contains("<APP PROGRAMID=\"LOG\" FIELDNAME=\"BIRTHDAY\" TYPE=\"S\">x</APP>");
    }

    @Test
    void adiCanRetainAnUntypedUserDefinitionButAdxRequiresType() {
        var document = document(List.of(), List.of(definition("4", "LABEL", null, null, null)),
                List.of(field("LABEL", "A\r\nB", null)));

        String adi = new String(writer.write(AdifWriter.Format.ADI, document), StandardCharsets.US_ASCII);

        assertThat(adi).contains("<USERDEF1:5>LABEL", "<LABEL:4>A\r\nB");
        assertThatThrownBy(() -> writer.write(AdifWriter.Format.ADX, document))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("USERDEF TYPE is required for ADX");
    }

    @Test
    void adxAllowsInternationalExtensionTypesAndValidUserdefNamesWithSpaces() {
        var definition = definition("8", "NOTE LABEL", "I", null, null);
        var app = new AdifDocument.Field("APP_LOG_NOTE", "上海", "I",
                Map.of("PROGRAMID", "LOG", "FIELDNAME", "NOTE", "TYPE", "I"));
        var document = document(List.of(), List.of(definition),
                List.of(field("NOTE LABEL", "北京", "I"), app));

        byte[] adx = writer.write(AdifWriter.Format.ADX, document);
        String output = new String(adx, StandardCharsets.UTF_8);

        assertThat(output).contains("<USERDEF FIELDID=\"1\" TYPE=\"I\">NOTE LABEL</USERDEF>");
        assertThat(output).contains("<USERDEF FIELDNAME=\"NOTE LABEL\">北京</USERDEF>");
        assertThat(output).contains("<APP PROGRAMID=\"LOG\" FIELDNAME=\"NOTE\" TYPE=\"I\">上海</APP>");
        assertThat(parser.parse(adx, AdifParser.Format.ADX).issues()).isEmpty();
        assertThatThrownBy(() -> writer.write(AdifWriter.Format.ADI, document))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("cannot be used in ADI");
    }

    @Test
    void rejectsUnrepresentableTextAndConflictingDefinitions() {
        assertThatThrownBy(() -> writer.write(AdifWriter.Format.ADI,
                document(List.of(), List.of(), List.of(field("COMMENT", "北京", "S")))))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("ASCII");
        assertThatThrownBy(() -> writer.write(AdifWriter.Format.ADI,
                document(List.of(), List.of(), List.of(field("COMMENT_INTL", "北京", "I")))))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("international field");
        assertThatThrownBy(() -> writer.write(AdifWriter.Format.ADX,
                document(List.of(), List.of(), List.of(field("COMMENT_INTL", "bad\u0001", "I")))))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("illegal XML character");
        assertThatThrownBy(() -> writer.write(AdifWriter.Format.ADI,
                document(List.of(), List.of(definition("1", "SIZE", "E", "{S,M}", null),
                        definition("2", "size", "N", null, "{1:5}")), List.of(field("SIZE", "M", "E")))))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("duplicate USERDEF definition");
        assertThatThrownBy(() -> writer.write(AdifWriter.Format.ADX,
                document(List.of(), List.of(definition("1", "CALL", "S", null, null)),
                        List.of(field("CALL", "ABC", "S")))))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("collides with a reserved field");
        assertThatThrownBy(() -> writer.write(AdifWriter.Format.ADI,
                document(List.of(), List.of(definition("1", "LEVEL", "N", null, "{5:1}")),
                        List.of(field("LEVEL", "3", "N")))))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("upper bound must exceed lower bound");
    }

    @Test
    void rejectsAppTypeChangesAcrossRecordsAndInvalidFieldNames() {
        var records = List.of(
                new AdifDocument.Record(1, List.of(field("APP_LOG_FLAG", "Y", "B")), List.of()),
                new AdifDocument.Record(2, List.of(field("APP_LOG_FLAG", "N", "S")), List.of()));
        var changingType = new AdifDocument(List.of(), List.of(), records, List.of());

        assertThatThrownBy(() -> writer.write(AdifWriter.Format.ADI, changingType))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("APP definition conflicts with an earlier record");
        assertThatThrownBy(() -> writer.write(AdifWriter.Format.ADX,
                document(List.of(), List.of(), List.of(field("BAD:NAME", "x", "S")))))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("invalid ADIF field name");
    }

    @Test
    void publishedSyntheticSamplesRemainReproducible() throws Exception {
        var header = List.of(field("ADIF_VER", "3.1.8", null),
                field("PROGRAMID", "QSLMANAGEMENT", null),
                field("CREATED_TIMESTAMP", "20261023 120000", null));
        var adi = document(header, List.of(definition("8", "SAMPLE_LABEL", "E", "{A,B}", null)),
                List.of(field("CALL", "N0TEST", null), field("QSO_DATE", "20261023", null),
                        field("TIME_ON", "0930", null), field("BAND", "20M", null),
                        field("MODE", "SSB", null), field("QTH", "BEIJING", null),
                        field("NOTES", "Synthetic\r\nrecord", null),
                        field("APP_SAMPLE_NOTE", "demo", "S"), field("SAMPLE_LABEL", "A", "E")));
        var app = new AdifDocument.Field("APP_SAMPLE_NOTE", "示例", "I",
                Map.of("PROGRAMID", "SAMPLE", "FIELDNAME", "NOTE", "TYPE", "I"));
        var adx = document(header,
                List.of(definition("9", "SAMPLE_LABEL", "E", "{A,B}", null),
                        definition("4", "SAMPLE_TEXT", "I", null, null)),
                List.of(field("CALL", "N0TEST", null), field("QSO_DATE", "20261023", null),
                        field("TIME_ON", "0930", null), field("BAND", "20M", null),
                        field("MODE", "SSB", null), field("QTH", "Beijing", null),
                        field("QTH_INTL", "北京", null), field("NOTES_INTL", "合成\r\n样本", null),
                        app, field("SAMPLE_LABEL", "A", "E"), field("SAMPLE_TEXT", "资料", "I")));

        assertThat(writer.write(AdifWriter.Format.ADI, adi))
                .isEqualTo(Files.readAllBytes(Path.of("docs/samples/m3-04/synthetic.adi")));
        assertThat(writer.write(AdifWriter.Format.ADX, adx))
                .isEqualTo(Files.readAllBytes(Path.of("docs/samples/m3-04/synthetic.adx")));
    }

    private AdifDocument document(List<AdifDocument.Field> header, List<AdifDocument.Definition> definitions,
            List<AdifDocument.Field> fields) {
        return new AdifDocument(header, definitions, List.of(new AdifDocument.Record(1, fields, List.of())), List.of());
    }

    private AdifDocument.Field field(String name, String value, String type) {
        return new AdifDocument.Field(name, value, type, Map.of());
    }

    private AdifDocument.Definition definition(String id, String name, String type, String enumeration, String range) {
        return new AdifDocument.Definition(id, name, type, enumeration, range, Map.of(),
                field("USERDEF" + id, name, type));
    }
}
