package com.bi1kbu.qsl.printing;

import static com.bi1kbu.qsl.card.Card.Type.EYEBALL_OFFLINE;
import static com.bi1kbu.qsl.card.Card.Type.EYEBALL_ONLINE;
import static com.bi1kbu.qsl.card.Card.Type.QSL;
import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.node.ObjectNode;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.time.Instant;
import java.util.Base64;
import javax.imageio.ImageIO;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class PrintTemplateMetadataTest {
    private static ObjectNode layout(String... keys) {
        var root = (ObjectNode) PrintUpload.parseJson(PrintConfigurationFixtures.template().json());
        for (int i = 0; i < keys.length; i++) {
            var name = "field-" + i;
            root.withArray("/fields").addObject().put("name", name).put("type", "string").put("systemKey", keys[i]);
            root.withArray("/elements").addObject().put("id", "box-" + i).put("type", "text").put("binding", name)
                .put("x", 5).put("y", i * 10).put("width", 100).put("height", 10)
                .putObject("font").put("family", "Sample").put("sizePt", 12);
        }
        return root;
    }

    private static PrintTemplateMetadata metadata(ObjectNode root) {
        var item = new PrintConfiguration();
        item.setSpec(new PrintConfiguration.Spec("station", PrintConfiguration.Kind.TEMPLATE, PrintDocument.template(root),
            false, "creator", Instant.EPOCH, "editor", Instant.EPOCH));
        return PrintTemplateMetadata.of(item);
    }

    @Test
    void countsDistinctPrintedQsoIndicesIgnoringUnusedAndNonprintingFields() {
        var root = layout("qsos[1].call", "qsos[0].mode", "qsos[1].freq", "card.type", "eyeball.call", "sender.phone");
        root.withArray("/elements").remove(5);
        root.withObject("/elements/4").put("printable", false);
        root.withArray("/elements").add(root.withObject("/elements/0").deepCopy().put("id", "repeated"));
        var hints = metadata(root).bindingHints();
        assertThat(hints.supportedTypes()).containsExactly(QSL);
        assertThat(hints.qsoCapacity()).isEqualTo(2L);
    }

    @Test
    void cardFieldsSupportOneQsoAndBothEyeballTypesWhileEyeballFieldsExcludeQsl() {
        var card = metadata(layout("card.cardId")).bindingHints();
        assertThat(card.supportedTypes()).containsExactly(QSL, EYEBALL_ONLINE, EYEBALL_OFFLINE);
        assertThat(card.qsoCapacity()).isEqualTo(1L);
        var eyes = metadata(layout("card.type", "eyeball.exchangeDate")).bindingHints();
        assertThat(eyes.supportedTypes()).containsExactly(EYEBALL_ONLINE, EYEBALL_OFFLINE);
        assertThat(eyes.qsoCapacity()).isNull();
    }

    @ParameterizedTest
    @ValueSource(strings = {"recipient.recipient", "sender.addressLine1En", "parcel.parcelId", "eyeball.call",
        "qsos[2].call", "qsos[999999].call"})
    void incompatibleSourcesAndGapsCannotBeAutomaticallySelected(String key) {
        var hints = metadata(layout("qsos[0].call", key)).bindingHints();
        assertThat(hints.supportedTypes()).isEmpty();
        assertThat(hints.qsoCapacity()).isNull();
    }

    @Test
    void customNamesAndFixedTextAreNotSystemBindings() {
        var root = layout("qsos[0].call", "card.type");
        var custom = root.withObject("/fields/0");
        custom.remove("systemKey");
        custom.put("name", "qsos[0].call");
        root.withObject("/elements/0").put("binding", "qsos[0].call");
        var fixed = root.withObject("/elements/1");
        fixed.remove("binding");
        fixed.put("text", "card.type");
        assertThat(metadata(root).bindingHints().supportedTypes()).isEmpty();
        assertThat(metadata(layout("qsos[1].call")).bindingHints().supportedTypes()).isEmpty();
    }

    @Test
    void revisionIgnoresTopLevelNameLocalIdAndObjectPropertyOrderAtEveryDepth() {
        var expected = metadata(layout()).templateRevision();
        assertThat(expected).isEqualTo("tr1-7fd77bd8c04c262cbbbdd19a0cf1dc3f1764f2418a34e3b9b2031d6ba50cda95");
        var root = layout().put("name", "改名").put("id", "other-id");
        root.remove("page");
        root.putObject("page").put("height", 125).put("width", 175);
        assertThat(metadata(root).templateRevision()).isEqualTo(expected);
    }

    @Test
    void revisionIncludesArrayOrderFontGeometryPrintSwitchAndRotation() {
        var root = layout("qsos[0].call", "qsos[0].mode");
        root.putArray("elementOrder").add("box-0").add("box-1");
        var expected = metadata(root).templateRevision();
        var ordered = root.deepCopy();
        ordered.putArray("elementOrder").add("box-1").add("box-0");
        assertThat(metadata(ordered).templateRevision()).isNotEqualTo(expected);
        var changed = root.deepCopy();
        changed.withObject("/elements/0/font").put("sizePt", 13);
        assertThat(metadata(changed).templateRevision()).isNotEqualTo(expected);
        changed = root.deepCopy();
        changed.withObject("/elements/1").put("printable", false);
        assertThat(metadata(changed).templateRevision()).isNotEqualTo(expected);
        changed = root.deepCopy();
        changed.withObject("/elements/0").put("x", 6);
        assertThat(metadata(changed).templateRevision()).isNotEqualTo(expected);
        root.withObject("/page").put("printRotation", -90);
        assertThat(metadata(root).templateRevision()).isNotEqualTo(expected);
    }

    @Test
    void legacyBackgroundAndAssetBytesStillContributeToRevision() throws IOException {
        var root = layout("qsos[0].call");
        root.putObject("background").put("assetId", "paper").put("x", 0).put("y", 0)
            .put("width", 175).put("height", 125).put("printable", false);
        var asset = root.withObject("/assets").putObject("paper").put("mimeType", "image/png").put("encoding", "base64");
        var image = new BufferedImage(1, 1, BufferedImage.TYPE_INT_RGB);
        var bytes = new ByteArrayOutputStream();
        ImageIO.write(image, "png", bytes);
        asset.put("data", Base64.getEncoder().encodeToString(bytes.toByteArray()));
        var expected = metadata(root).templateRevision();
        image.setRGB(0, 0, 0xffffff);
        bytes.reset();
        ImageIO.write(image, "png", bytes);
        asset.put("data", Base64.getEncoder().encodeToString(bytes.toByteArray()));
        var other = metadata(root).templateRevision();
        assertThat(other).isNotEqualTo(expected);
        root.putNull("background");
        assertThat(metadata(root).templateRevision()).isNotEqualTo(other);
    }
}
