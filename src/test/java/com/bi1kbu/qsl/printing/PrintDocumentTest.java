package com.bi1kbu.qsl.printing;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.Base64;
import java.util.function.Consumer;
import javax.imageio.ImageIO;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.web.server.ResponseStatusException;

class PrintDocumentTest {
    private static final ObjectMapper JSON = new ObjectMapper();

    @Test
    void boundsBothTheSharedDocumentAndItsEscapedBackupRepresentation() {
        PrintUpload.requireSize("a".repeat(PrintUpload.MAX_DOCUMENT_BYTES));
        assertThatThrownBy(() -> PrintUpload.requireSize("a".repeat(PrintUpload.MAX_DOCUMENT_BYTES + 1)))
            .isInstanceOf(ResponseStatusException.class).hasMessageContaining("413");
        assertThatThrownBy(() -> PrintUpload.requireSize("\\".repeat(PrintUpload.MAX_DOCUMENT_BYTES)))
            .isInstanceOf(ResponseStatusException.class).hasMessageContaining("413");
    }

    // qsl-print 9551ef6 的 examples/envelope-3.template.json，保留客户端原字段名。
    private static final String ENVELOPE = """
        {
          "format": "qsl-print-template",
          "version": 1,
          "id": "envelope-3-example",
          "name": "3号信封 · 地址套打示例",
          "unit": "mm",
          "page": {"width":175,"height":125},
          "fields": [
            {"name":"recipient_postcode","label":"收件邮编","type":"string","required":false},
            {"name":"recipient_address","label":"收件地址","type":"string","required":true},
            {"name":"recipient_name","label":"收件人","type":"string","required":true},
            {"name":"sender_address","label":"寄件地址","type":"string","required":false},
            {"name":"sender_postcode","label":"寄件邮编","type":"string","required":false}
          ],
          "assets": {},
          "background": null,
          "elements": [
            {"id":"recipient-postcode","name":"收件邮编","type":"text",
             "x":15,"y":15,"width":55,"height":10,"binding":"recipient_postcode",
             "font":{"family":"Microsoft YaHei","sizePt":14},"verticalAlign":"center"},
            {"id":"recipient-address","name":"收件地址","type":"text",
             "x":17,"y":46,"width":140,"height":10,"binding":"recipient_address",
             "font":{"family":"Microsoft YaHei","sizePt":13},"verticalAlign":"center"},
            {"id":"recipient-name","name":"收件人","type":"text",
             "x":17,"y":61,"width":140,"height":12,"binding":"recipient_name",
             "font":{"family":"Microsoft YaHei","sizePt":17,"bold":true},"align":"center","verticalAlign":"center"},
            {"id":"sender-address","name":"寄件地址","type":"text",
             "x":17,"y":92,"width":140,"height":9,"binding":"sender_address",
             "font":{"family":"Microsoft YaHei","sizePt":11},"align":"right","verticalAlign":"center"},
            {"id":"sender-postcode","name":"寄件邮编","type":"text",
             "x":103,"y":104,"width":54,"height":9,"binding":"sender_postcode",
             "font":{"family":"Microsoft YaHei","sizePt":12},"align":"right","verticalAlign":"center"}
          ]
        }
        """;

    // 按客户端 tests/test_fixed_print.py 中最小已验证配置构造，补上模拟的本机标识。
    private static final String LABEL = """
        {
          "format":"qsl-print-printer-profile","version":1,"backend":"qt-native",
          "name":"local-queue","id":"local-id",
          "printer":{"queueName":"local-queue","driverName":"Example 01","driverVersion":"local-version",
                     "portName":"local-port","deviceTag":"local-device"},
          "media":{"widthMm":40,"heightMm":100,"orientation":"portrait","feedMode":"manual-single",
                   "paperSource":"driver-default","insertionNote":"local-note"},
          "driverSnapshot":{"dpiX":300,"dpiY":300,"printableCommandRectMm":null},
          "calibration":{"model":"translation","safetyInsetMm":0.5,"correctionMm":{"x":0,"y":0},
                         "measuredPaperRectMm":{"x":4,"y":2,"width":32,"height":95},
                         "validatedAt":"2026-01-01T00:00:00+00:00"}
        }
        """;

    @Test
    void envelopeRoundTripOnlyStripsLocalProfileReference() throws IOException {
        var original = read(ENVELOPE);
        var bound = original.deepCopy();
        bound.putObject("printerProfile").put("id", "local-id").put("file", "local-队列.printer.json");
        var doc = PrintDocument.template(bound);
        assertThat(doc.name()).isEqualTo("3号信封 · 地址套打示例");
        assertThat(doc.widthMm()).isEqualTo(175);
        assertThat(doc.heightMm()).isEqualTo(125);
        assertThat(doc.printerModel()).isNull();
        assertThat(read(doc.json())).isEqualTo(original);
        assertThat(doc.json()).doesNotContain("local-", "printerProfile");
        assertThat(bound.has("printerProfile")).isTrue();
        assertThat(PrintDocument.template(read(doc.json()))).isEqualTo(doc);
    }

    @ParameterizedTest
    @ValueSource(ints = {90, -90})
    void rotatedLabelStoresPhysicalSizeAndPreservesEmbeddedResourcesAndDrawOrder(int rotation) throws IOException {
        var label = read("""
            {
              "format":"qsl-print-template","version":1,"id":"label","name":"合成标签","unit":"mm",
              "page":{"width":100,"height":40},"fields":[],"assets":{},
              "background":{"assetId":"paper","x":0,"y":0,"width":100,"height":40,"opacity":0.2,"printable":false},
              "elements":[
                {"type":"line","id":"a","x1":-1,"x2":30,"y1":5,"y2":5,"strokeWidth":0.25},
                {"type":"rect","id":"b","x":1,"y":1,"width":98,"height":38,"strokeWidth":0.3,"locked":true},
                {"type":"image","id":"c","x":3,"y":3,"width":15,"height":15,"assetId":"logo","fit":"contain"},
                {"type":"text","id":"d","x":19,"y":3,"width":70,"height":15,"text":"  固定  文字 ",
                 "font":{"family":"宋体","sizePt":12,"italic":true},"align":"distributed","overflow":"error"}
              ],
              "elementOrder":["b","a","d","c"]
            }
            """);
        at(label, "/page").put("printRotation", rotation);
        at(label, "/assets").set("paper", image("jpeg"));
        at(label, "/assets").set("logo", image("png"));
        var doc = PrintDocument.template(label);
        assertThat(doc.widthMm()).isEqualTo(40);
        assertThat(doc.heightMm()).isEqualTo(100);
        assertThat(read(doc.json())).isEqualTo(label);
        at(label, "/assets/logo").put("mimeType", "image/jpeg");
        invalid(() -> PrintDocument.template(label));
    }

    @Test
    void rejectsInvalidGeometryBindingsFlagsReferencesAndData() throws IOException {
        invalidTemplate(t -> t.remove("background"));
        invalidTemplate(t -> t.put("format", "qsl-print-printer-profile"));
        invalidTemplate(t -> t.put("version", 1.0));
        invalidTemplate(t -> t.put("unit", "inch"));
        invalidTemplate(t -> t.put("name", "a".repeat(201)));
        invalidTemplate(t -> at(t, "/page").put("width", 0));
        invalidTemplate(t -> at(t, "/page").put("height", Double.NaN));
        invalidTemplate(t -> at(t, "/page").put("printRotation", 180));
        invalidTemplate(t -> at(t, "/fields/1").put("name", "recipient_postcode"));
        invalidTemplate(t -> at(t, "/fields/1").put("required", 1));
        invalidTemplate(t -> at(t, "/elements/0").put("id", "recipient-address"));
        invalidTemplate(t -> at(t, "/elements/0").put("binding", "unknown"));
        invalidTemplate(t -> at(t, "/elements/0").put("text", "重复"));
        invalidTemplate(t -> at(t, "/elements/0").put("overflow", "shrink"));
        invalidTemplate(t -> at(t, "/elements/0").put("y", -10001));
        invalidTemplate(t -> at(t, "/elements/0/font").put("sizePt", 1001));
        invalidTemplate(t -> t.putArray("elementOrder").add("recipient-name").add("recipient-name"));
        invalidTemplate(t -> t.putArray("elementOrder").add("recipient-name"));
        invalidTemplate(t -> t.putObject("printerProfile").put("id", "x").put("file", "../x.printer.json"));
        invalidTemplate(t -> t.putObject("background").put("assetId", "missing").put("x", 0)
            .put("y", 0).put("width", 1).put("height", 1));
        invalidTemplate(t -> at(t, "/assets").putObject("bad").put("mimeType", "image/png")
            .put("encoding", "base64").put("data", "dGVzdA=="));
        invalidTemplate(t -> at(t, "/assets").putObject("bad").put("mimeType", "image/png")
            .put("encoding", "base64").put("data", "!!!!"));
    }

    @Test
    void modelPriorityAndReimportNeverUseLocalQueueName() throws IOException {
        var file = read(LABEL);
        var doc = PrintDocument.calibration(file, null);
        assertThat(doc.name()).isEqualTo("Example 01 40 × 100 mm");
        assertThat(doc.printerModel()).isEqualTo("Example 01");
        assertThat(doc.json()).doesNotContain("local-", "queueName", "driverName", "portName", "driverVersion",
            "deviceTag", "insertionNote", "\"id\"", "\"name\"");
        assertThat(file.at("/printer/queueName").textValue()).isEqualTo("local-queue");
        var normalized = read(doc.json());
        assertThat(normalized.size()).isEqualTo(7);
        assertThat(PrintDocument.calibration(normalized, null)).isEqualTo(doc);
        normalized.remove("printerModel");
        assertThat(PrintDocument.calibration(normalized, " Example 01 ")).isEqualTo(doc);
        invalid(() -> PrintDocument.calibration(normalized, null));

        file.put("printerModel", "Shared Model");
        assertThat(PrintDocument.calibration(file, "  ").printerModel()).isEqualTo("Shared Model");
        var renamed = PrintDocument.calibration(file, " 型号修订 ");
        assertThat(renamed.printerModel()).isEqualTo("型号修订");
        assertThat(renamed.json()).doesNotContain("Example 01", "Shared Model", "local-");
        assertThat(PrintDocument.calibration(read(renamed.json()), null)).isEqualTo(renamed);
        invalid(() -> PrintDocument.calibration(file, "a".repeat(201)));
        invalid(() -> PrintDocument.calibration(file, "型号\n队列"));
        invalidCalibration(c -> at(c, "/printer").putNull("driverName"));
        invalidCalibration(c -> c.put("printerModel", 123));
    }

    @Test
    void scaleCalibrationKeepsTypedResultsAndRechecksResidualsAndRepeatability() throws IOException {
        var file = read(LABEL).put("version", 2);
        file.set("driverSnapshot", read("""
            {"dpiX":300,"dpiY":300,"printableCommandRectMm":{"x":2.032,"y":0,"width":36.018,"height":100},
             "reportedOriginMm":{"x":2.032,"y":0},"effectivePaperSource":"Auto","source":"qt-minimum-margins+win32-dc"}
            """));
        var calibration = at(file, "/calibration");
        calibration.put("model", "translation-scale-y").put("scaleY", 76.0 / 75);
        at(calibration, "/correctionMm").put("y", 0.3466666666666667);
        calibration.set("measurements", JSON.readTree("""
            [{"commandMm":[10,12],"actualMm":[10,11.5]}, {"commandMm":[31,12],"actualMm":[31,11.5]},
             {"commandMm":[10,88],"actualMm":[10,86.5]}]
            """));
        var sheet = JSON.readTree("""
            [{"targetMm":[13,20],"actualMm":[13.5,20],"residualMm":[0.5,0]},
             {"targetMm":[28,20],"actualMm":[28,20],"residualMm":[0,0]},
             {"targetMm":[13,76],"actualMm":[13,76],"residualMm":[0,0]}]
            """);
        var sheets = calibration.putObject("verification").put("toleranceMm", 0.5).putArray("sheets");
        JsonNode secondSheet = sheet.deepCopy();
        sheets.add(sheet).add(secondSheet);
        var result = PrintDocument.calibration(file, "Model 02");
        assertThat(result.formatVersion()).isEqualTo(2);
        assertThat(read(result.json()).at("/calibration")).isEqualTo(calibration);
        assertThat(PrintDocument.calibration(read(result.json()), null)).isEqualTo(result);

        var second = at(sheets, "/1/0");
        second.putArray("actualMm").add(12.5).add(20);
        second.putArray("residualMm").add(-0.5).add(0);
        invalid(() -> PrintDocument.calibration(file, null));
        sheets.remove(1);
        at(sheet, "/0").put("queue", "hidden");
        invalid(() -> PrintDocument.calibration(file, null));
        at(sheet, "/0").remove("queue");
        at(sheet, "/0").putArray("residualMm").add(0).add(0);
        invalid(() -> PrintDocument.calibration(file, null));
    }

    @ParameterizedTest
    @ValueSource(strings = {"0", "256", "65535", "Auto", "OnlyOne"})
    void keepsCanonicalPaperSourceCodesOnlyInDriverSnapshot(String value) throws IOException {
        var file = read(LABEL);
        at(file, "/driverSnapshot").put("effectivePaperSource", value);
        var result = PrintDocument.calibration(file, null);
        assertThat(result.paperSource()).isEqualTo("driver-default");
        assertThat(read(result.json()).at("/driverSnapshot/effectivePaperSource").textValue()).isEqualTo(value);
        assertThat(PrintDocument.calibration(read(result.json()), null)).isEqualTo(result);
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "-1", "+256", "0256", "00", "２５６", "256 ", "256.0", "65536", "100000", "../256"})
    void rejectsNonCanonicalDriverSources(String value) throws IOException {
        invalidCalibration(c -> at(c, "/driverSnapshot").put("effectivePaperSource", value));
    }

    @Test
    void doesNotTreatNumericSnapshotCodesAsMediaOrAllowEstimatedBounds() throws IOException {
        invalidCalibration(c -> at(c, "/media").put("paperSource", "256"));
        invalidCalibration(c -> at(c, "/driverSnapshot").put("effectivePaperSource", 256));
        invalidCalibration(c -> {
            var data = at(c, "/calibration");
            data.set("estimatedPaperRectMm", data.remove("measuredPaperRectMm"));
        });
        var derived = read(LABEL).put("version", 3);
        var data = at(derived, "/calibration");
        data.set("estimatedPaperRectMm", data.remove("measuredPaperRectMm"));
        assertThatThrownBy(() -> PrintDocument.calibration(derived, null))
            .isInstanceOf(ResponseStatusException.class).hasMessageContaining("完整重标");
    }

    private static ObjectNode verifiedProfile(int count) throws IOException {
        var profile = read(LABEL);
        var sheets = at(profile, "/calibration").putObject("verification").put("toleranceMm", 0.5)
            .putArray("sheets");
        for (int i = 0; i < count; i++) {
            sheets.add(JSON.readTree("""
                [{"targetMm":[8,20],"actualMm":[8,20],"residualMm":[0,0]},
                 {"targetMm":[32,20],"actualMm":[32,20],"residualMm":[0,0]},
                 {"targetMm":[8,80],"actualMm":[8,80],"residualMm":[0,0]}]
                """));
        }
        return profile;
    }

    @ParameterizedTest
    @ValueSource(ints = {1, 3, 10})
    void retainsEveryVerifiedSheetInOrder(int count) throws IOException {
        var profile = verifiedProfile(count);
        var last = at(profile, "/calibration/verification/sheets/" + (count - 1) + "/2");
        last.putArray("actualMm").add(8).add(80.5);
        last.putArray("residualMm").add(0).add(0.5);
        var result = PrintDocument.calibration(profile, null);
        assertThat(read(result.json()).at("/calibration")).isEqualTo(profile.at("/calibration"));
        assertThat(PrintDocument.calibration(read(result.json()), null)).isEqualTo(result);
    }

    @Test
    void checksAllSheetsAndFullSpreadEvenWhenEachReadingIsCloseToTheFirst() throws IOException {
        var profile = verifiedProfile(10);
        var low = at(profile, "/calibration/verification/sheets/1/2");
        low.putArray("actualMm").add(8).add(79.7);
        low.putArray("residualMm").add(0).add(-0.3);
        var high = at(profile, "/calibration/verification/sheets/5/2");
        high.putArray("actualMm").add(8).add(80.3);
        high.putArray("residualMm").add(0).add(0.3);
        invalid(() -> PrintDocument.calibration(profile, null));
        high.putArray("actualMm").add(8).add(80);
        invalid(() -> PrintDocument.calibration(profile, null));
        high.putArray("residualMm").add(0).add(0);
        PrintDocument.calibration(profile, null);
        var sheets = profile.at("/calibration/verification/sheets");
        ((ArrayNode) sheets.get(2)).remove(1);
        invalid(() -> PrintDocument.calibration(profile, null));
    }

    @ParameterizedTest
    @ValueSource(ints = {0, 11})
    void rejectsVerificationOutsideTheAllowedSheetCount(int count) throws IOException {
        var profile = verifiedProfile(count);
        invalid(() -> PrintDocument.calibration(profile, null));
    }

    @Test
    void rejectsUnverifiedUnsupportedOrUnusableCalibrationAndExtraIdentityFields() throws IOException {
        invalidCalibration(c -> c.put("version", 3));
        invalidCalibration(c -> c.put("backend", "pdf"));
        invalidCalibration(c -> c.put("version", 2));
        invalidCalibration(c -> at(c, "/media").put("orientation", "other"));
        invalidCalibration(c -> at(c, "/media").put("feedMode", "auto"));
        invalidCalibration(c -> at(c, "/media").put("paperSource", "hidden"));
        invalidCalibration(c -> at(c, "/media").put("widthMm", "40"));
        invalidCalibration(c -> at(c, "/driverSnapshot").put("dpiY", 0));
        invalidCalibration(c -> at(c, "/calibration").putNull("validatedAt"));
        invalidCalibration(c -> at(c, "/calibration").put("validatedAt", "2026-01-01T00:00:00"));
        invalidCalibration(c -> at(c, "/calibration").putNull("measuredPaperRectMm"));
        invalidCalibration(c -> at(c, "/calibration/measuredPaperRectMm").put("x", 9));
        invalidCalibration(c -> at(c, "/calibration").put("safetyInsetMm", 16));
        invalidCalibration(c -> {
            at(c, "/driverSnapshot").set("printableCommandRectMm", c.at("/calibration/measuredPaperRectMm"));
            at(c, "/calibration/correctionMm").put("x", 40);
        });
        invalidCalibration(c -> at(c, "/calibration").put("scaleY", 0.98));
        invalidCalibration(c -> c.put("printerId", "hidden"));
        invalidCalibration(c -> at(c, "/media").put("portName", "hidden"));
        invalidCalibration(c -> at(c, "/driverSnapshot").put("effectivePaperSource", "hidden"));
        invalidCalibration(c -> at(c, "/driverSnapshot").put("source", "hidden"));
        invalidCalibration(c -> at(c, "/calibration/correctionMm").put("queueName", "hidden"));
        invalidCalibration(c -> at(c, "/calibration").putArray("measurements").add("hidden"));
        invalidCalibration(c -> at(c, "/calibration").putObject("verification").put("private", "hidden"));
    }

    private static ObjectNode image(String format) throws IOException {
        var data = new ByteArrayOutputStream();
        ImageIO.write(new BufferedImage(2, 2, BufferedImage.TYPE_INT_RGB), format, data);
        return JSON.createObjectNode().put("mimeType", "image/" + format)
            .put("encoding", "base64").put("data", Base64.getEncoder().encodeToString(data.toByteArray()));
    }

    private static ObjectNode read(String json) throws IOException {
        return (ObjectNode) JSON.readTree(json);
    }

    private static ObjectNode at(JsonNode root, String pointer) {
        return (ObjectNode) root.at(pointer);
    }

    private static void invalidTemplate(Consumer<ObjectNode> change) throws IOException {
        var template = read(ENVELOPE);
        change.accept(template);
        invalid(() -> PrintDocument.template(template));
    }

    private static void invalidCalibration(Consumer<ObjectNode> change) throws IOException {
        var file = read(LABEL);
        change.accept(file);
        invalid(() -> PrintDocument.calibration(file, null));
    }

    private static void invalid(Runnable parse) {
        assertThatThrownBy(parse::run).isInstanceOfSatisfying(ResponseStatusException.class,
            failure -> assertThat(failure.getStatusCode().value()).isEqualTo(400));
    }
}
