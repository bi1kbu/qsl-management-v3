package com.bi1kbu.qsl.printing;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.Arrays;
import java.util.Base64;
import java.util.zip.CRC32;
import javax.imageio.ImageIO;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.web.server.ResponseStatusException;

class PrintTemplateCapabilitiesTest {
    private static final ObjectMapper JSON = new ObjectMapper();

    @Test
    void acceptsTheDesktopCatalogAndPreservesItsKeys() throws IOException {
        // qsl-print 3d72b4a 的 SYSTEM_FIELDS，以第一个通联位置生成。测试不依赖外部仓库。
        String catalog = """
            card.cardId card.type card.designName card.cardDesignId card.createdAt card.stage
            qsos[0].call qsos[0].qsoDate qsos[0].timeOn qsos[0].stationLocation qsos[0].freq qsos[0].mode
            qsos[0].rstSent qsos[0].rstRcvd qsos[0].band qsos[0].submode qsos[0].qsoDateOff qsos[0].timeOff
            qsos[0].freqRx qsos[0].bandRx qsos[0].propMode qsos[0].satMode qsos[0].satName qsos[0].activityName
            qsos[0].qslmsg qsos[0].qslmsgIntl qsos[0].qslVia qsos[0].contestId qsos[0].srx qsos[0].stx
            qsos[0].stationCallsign qsos[0].operator qsos[0].ownerCallsign qsos[0].myGridsquare qsos[0].myCity
            qsos[0].myCityIntl qsos[0].myRig qsos[0].myRigIntl qsos[0].myAntenna qsos[0].myAntennaIntl qsos[0].txPwr
            qsos[0].myFeedline qsos[0].myAntennaLength qsos[0].myFeedlineLength qsos[0].name qsos[0].nameIntl
            qsos[0].qth qsos[0].qthIntl qsos[0].gridsquare qsos[0].rig qsos[0].rigIntl qsos[0].antenna
            qsos[0].feedline qsos[0].antennaLength qsos[0].feedlineLength qsos[0].rxPwr qsos[0].arrlSect
            qsos[0].cnty qsos[0].cont qsos[0].cqz qsos[0].dxcc qsos[0].iota qsos[0].ituz qsos[0].pfx qsos[0].state
            qsos[0].tenTen
            eyeball.call eyeball.stationCallsign eyeball.exchangeDate eyeball.exchangeTime eyeball.location
            eyeball.message eyeball.myCity eyeball.myCityIntl eyeball.activityName eyeball.occasion
            recipient.recipient recipient.postalCode recipient.phone recipient.addressLine1 recipient.addressLine2
            recipient.country
            sender.recipient sender.postalCode sender.phone sender.addressLine1 sender.addressLine2 sender.country
            sender.callsign sender.recipientEn sender.postalCodeEn sender.phoneEn sender.addressLine1En
            sender.addressLine2En sender.countryEn
            parcel.parcelId parcel.route parcel.bureauName parcel.recipientCallsigns parcel.createdAt
            """;
        var template = template();
        for (String key : catalog.strip().split("\\s+")) {
            var field = field(template, "文本 " + template.get("fields").size()).put("systemKey", key);
            if (key.equals("qsos[0].stationLocation")) { field.putArray("qthPriority").add("myCityIntl"); }
        }
        assertThat(template.get("fields").size()).isEqualTo(100);
        assertThat(JSON.readTree(PrintDocument.template(template).json())).isEqualTo(template);
    }

    @Test
    void preservesCustomFieldNamesPriorityAndRepeatedBindingsWhileDiscardingWholeLocalProfile() throws IOException {
        var file = template();
        field(file, "自定义发射地点").putArray("qthPriority").add("myCity").add("myGridsquare");
        field(file, "同名标签").put("systemKey", "qsos[1].stationLocation")
            .putArray("qthPriority").add("myCityIntl").add("myGridsquare").add("myCity");
        field(file, "首条").put("systemKey", "qsos[0].call");
        field(file, "远端位置").put("systemKey", "qsos[999999].call");
        var elements = file.putArray("elements");
        for (String id : new String[]{"first", "second"}) {
            elements.addObject().put("id", id).put("type", "text").put("binding", "同名标签")
                .put("x", 12.5).put("y", id.equals("first") ? 10 : 25).put("width", 80).put("height", 12)
                .put("printable", id.equals("first")).putObject("font").put("family", "宋体").put("sizePt", 12);
        }
        file.putArray("elementOrder").add("second").add("first");
        var expected = file.deepCopy();
        file.putObject("printerProfile").put("id", "local-id").put("file", "local-file.printer.json")
            .putObject("embedded").put("name", "local-name").putObject("printer")
            .put("queueName", "local-queue").put("portName", "local-port").put("driverName", "local-driver");

        var document = PrintDocument.template(file);
        assertThat(document.json()).doesNotContain("printerProfile", "embedded", "local-");
        assertThat(JSON.readTree(document.json())).isEqualTo(expected);
        assertThat(file.at("/printerProfile/embedded/printer/portName").textValue()).isEqualTo("local-port");
        file.putObject("printerProfile").putObject("embedded").put("private", "local-value");
        assertThat(PrintDocument.template(file)).isEqualTo(document);
    }

    @ParameterizedTest
    @ValueSource(strings = {"qsos[].call", "qsos[00].call", "qsos[01].call", "qsos[-1].call", "qsos[+1].call",
        "qsos[１].call", "qsos[1000000].call", "qsos[1][2].call", "qsos[0].call ", "qsos[0].CALL",
        "qsos[0].notes", "qsos[0].address", "card.email", "card[0].cardId", "eyeball.qth",
        "recipient.addressLines", "sender.addressEn", "sender.token", "parcel.phone", "parcel.createdAt.extra", ""})
    void rejectsUnknownKeysAndNonCanonicalIndices(String key) {
        var file = template();
        field(file, "字段").put("systemKey", key);
        invalid(file);
    }

    @Test
    void rejectsDuplicateKeysAndMisplacedOrMissingPriority() {
        var file = template();
        var first = field(file, "一").put("systemKey", "sender.country");
        field(file, "二").put("systemKey", "sender.country");
        invalid(file);
        first.putNull("systemKey");
        invalid(file);
        first.put("systemKey", "qsos[0].stationLocation");
        invalid(file);
        first.put("systemKey", "qsos[0].myCity").putArray("qthPriority").add("myCity");
        invalid(file);
        first.put("systemKey", "sender.addressLine1");
        invalid(file);
    }

    @Test
    void validatesPriorityOnLegacyCustomFieldsToo() {
        var file = template();
        var field = field(file, "上次导入的字段");
        field.put("qthPriority", "myCity");
        invalid(file);
        field.putArray("qthPriority");
        invalid(file);
        field.putArray("qthPriority").add("myCity").add("myCity");
        invalid(file);
        field.putArray("qthPriority").add("myCity").addNull();
        invalid(file);
        field.putArray("qthPriority").add("gridsquare");
        invalid(file);
    }

    @ParameterizedTest
    @CsvSource({"3538,5170", "5000,5000"})
    void decodesLargeActualPngIncludingTheLimit(int width, int height) throws IOException {
        var file = template();
        attach(file, "png", image("png", width, height));
        assertThat(JSON.readTree(PrintDocument.template(file).json())).isEqualTo(file);
    }

    @ParameterizedTest
    @CsvSource({"1923077,13", "65537,65537"})
    void checksHeaderBeforeDecodingWhenOnePixelOverLimitOrIntProductOverflows(int width, int height) throws IOException {
        // 只改小图的 PNG IHDR，避免为超限样本分配位图。若先尝试解码会得到不同的错误。
        byte[] data = image("png", 2, 2);
        var header = ByteBuffer.wrap(data);
        header.putInt(16, width).putInt(20, height);
        var crc = new CRC32();
        crc.update(data, 12, 17);
        header.putInt(29, (int) crc.getValue());
        var file = template();
        attach(file, "png", data);
        assertThatThrownBy(() -> PrintDocument.template(file)).isInstanceOf(ResponseStatusException.class)
            .hasMessageContaining("总像素");
    }

    @Test
    void rejectsUndecodablePixelsEvenWithValidImageHeader() throws IOException {
        var file = template();
        byte[] png = image("png", 4, 4);
        attach(file, "png", Arrays.copyOf(png, 33));
        invalid(file);
        byte[] jpeg = image("jpeg", 10, 10);
        attach(file, "jpeg", jpeg);
        assertThat(JSON.readTree(PrintDocument.template(file).json())).isEqualTo(file);
        attach(file, "jpeg", Arrays.copyOf(jpeg, jpeg.length / 2));
        invalid(file);
    }

    private static ObjectNode template() {
        var file = JSON.createObjectNode().put("format", "qsl-print-template").put("version", 1)
            .put("unit", "mm").put("id", "test").put("name", "合成模板").putNull("background");
        file.putObject("page").put("width", 175).put("height", 125);
        file.putObject("assets");
        file.putArray("fields");
        file.putArray("elements");
        return file;
    }

    private static ObjectNode field(ObjectNode file, String name) {
        return ((ArrayNode) file.get("fields")).addObject().put("name", name).put("type", "string");
    }

    private static byte[] image(String format, int width, int height) throws IOException {
        int type = format.equals("png") ? BufferedImage.TYPE_BYTE_BINARY : BufferedImage.TYPE_BYTE_GRAY;
        var output = new ByteArrayOutputStream();
        ImageIO.write(new BufferedImage(width, height, type), format, output);
        return output.toByteArray();
    }

    private static void attach(ObjectNode file, String format, byte[] bytes) {
        file.putObject("assets").putObject("background").put("mimeType", "image/" + format)
            .put("encoding", "base64").put("data", Base64.getEncoder().encodeToString(bytes));
        file.putObject("background").put("assetId", "background").put("x", 0).put("y", 0)
            .put("width", 175).put("height", 125);
    }

    private static void invalid(ObjectNode file) {
        assertThatThrownBy(() -> PrintDocument.template(file)).isInstanceOfSatisfying(ResponseStatusException.class,
            failure -> assertThat(failure.getStatusCode().value()).isEqualTo(400));
    }
}
