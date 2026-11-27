package com.bi1kbu.qsl.eqsl.template;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.bi1kbu.qsl.eqsl.render.EqslTestFonts;
import com.bi1kbu.qsl.eqsl.render.EqslPngRenderer;
import com.bi1kbu.qsl.eqsl.render.EqslPngRenderer.Alignment;
import com.bi1kbu.qsl.eqsl.render.EqslPngRenderer.BackgroundFit;
import com.bi1kbu.qsl.eqsl.render.EqslPngRenderer.VerticalAlignment;
import java.awt.Color;
import java.awt.image.BufferedImage;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.json.JsonMapper;

class EqslTemplateLayoutTest {
    private final EqslTemplateLayout layouts = new EqslTemplateLayout();

    @Test
    void replacementIsLiteralPreservesChineseAndDoesNotGuessMissingFields() {
        assertThat(EqslTemplateText.replace("感谢 {{ call }}\n{{name}} {{freq}} MHz", Map.of("call", "BI1KBU", "name", "李明")))
            .isEqualTo("感谢 BI1KBU\n李明  MHz");
        assertThat(EqslTemplateText.replace("{{name}}", Map.of("name", "{{notes}} $1 \\ 原文")))
            .isEqualTo("{{notes}} $1 \\ 原文");
        assertThat(EqslTemplateText.replace("", Map.of())).isEmpty();
        assertThat(EqslTemplateText.FIELDS).extracting(EqslTemplateModels.Field::id)
            .doesNotContain("notes", "address", "email");
    }

    @ParameterizedTest
    @ValueSource(strings = {"{{notes}}", "{{address}}", "{{call.toUpperCase()}}", "{{call", "call}}", "{{}}", "{{${call}}}"})
    void rejectsUnknownOrMalformedPlaceholder(String text) {
        invalid(() -> layouts.validate(layout(element("a", text))));
    }

    @Test
    void sourceAndExpandedTextHaveIndependentPerBoxAndTotalLimits() {
        invalid(() -> layouts.validate(layout(element("a", "x".repeat(4001)))));
        invalid(() -> EqslTemplateText.replace("{{name}}{{name}}", Map.of("name", "中".repeat(2001))));
        var source = new ArrayList<EqslTemplateModels.Element>();
        for (int i = 0; i < 6; i++) { source.add(element("box" + i, "{{name}}")); }
        var accepted = layouts.validate(new EqslTemplateModels.Layout(400L, 250L, BackgroundFit.COVER, source));
        invalid(() -> layouts.resolve(accepted, Map.of("name", "中".repeat(3500)), EqslTestFonts.RENDER_FONTS));
        var oversized = source.stream().map(box -> element(box.id(), "x".repeat(3500))).toList();
        invalid(() -> layouts.validate(new EqslTemplateModels.Layout(400L, 250L, BackgroundFit.COVER, oversized)));
    }

    @Test
    void rejectsOutOfBoundsCoordinatesDuplicateIdsAndUnknownFonts() {
        invalid(() -> layouts.validate(new EqslTemplateModels.Layout(4097L, 1L, BackgroundFit.COVER, List.of())));
        invalid(() -> layouts.validate(new EqslTemplateModels.Layout(1L, 1L, BackgroundFit.COVER,
            List.of(new EqslTemplateModels.Element("a", "", Long.MAX_VALUE, 0L, 1L, 1L,
                "noto-sans-sc", 12d, "#000000", false, false, Alignment.LEFT, null)))));
        invalid(() -> layouts.validate(layout(element("a", ""), element("a", ""))));
        var unknownFont = layouts.validate(layout(new EqslTemplateModels.Element("a", "", 0L, 0L, 50L, 50L,
            "system-font", 12d, "#000000", false, false, Alignment.LEFT, null)));
        invalid(() -> layouts.resolve(unknownFont, Map.of(), EqslTestFonts.RENDER_FONTS));
        for (double size : new double[] {Double.NaN, Double.POSITIVE_INFINITY, 0, 513}) {
            invalid(() -> layouts.validate(layout(new EqslTemplateModels.Element("a", "", 0L, 0L, 50L, 50L,
                "noto-sans-sc", size, "#000000", false, false, Alignment.LEFT, null))));
        }
        assertThat(layouts.validate(new EqslTemplateModels.Layout(4096L, 4096L, BackgroundFit.CONTAIN, List.of())).width())
            .isEqualTo(4096L);
    }

    @Test
    void integerCoordinatesRejectJsonCoercionAndRoundTripChineseExactly() {
        var mapper = JsonMapper.builder().build();
        String json = mapper.writeValueAsString(layout(element("a", "中文 {{call}}\n第二行")));
        assertThat(mapper.readValue(json, EqslTemplateModels.Layout.class)).isEqualTo(layout(element("a", "中文 {{call}}\n第二行")));
        assertThatThrownBy(() -> mapper.readValue(json.replace("\"width\":400", "\"width\":400.5"), EqslTemplateModels.Layout.class))
            .isInstanceOf(RuntimeException.class);
        assertThatThrownBy(() -> mapper.readValue(json.replace("\"width\":400", "\"width\":\"400\""), EqslTemplateModels.Layout.class))
            .isInstanceOf(RuntimeException.class);
    }

    @ParameterizedTest
    @ValueSource(strings = {"noto-sans-mono-cjk-sc", "harmonyos-sans-sc"})
    void addedFontSelectionSurvivesStoredLayoutAndRendersTheSamePng(String fontId) throws Exception {
        var mapper = JsonMapper.builder().build();
        var source = layout(new EqslTemplateModels.Element("a", "中文 {{call}} 14.250 MHz", 10L, 10L, 380L, 230L,
            fontId, 22d, "#223344", true, false, Alignment.LEFT, VerticalAlignment.TOP));
        var json = mapper.writeValueAsString(source);
        var restored = layouts.validate(mapper.readValue(json, EqslTemplateModels.Layout.class));
        assertThat(restored.elements().getFirst().fontId()).isEqualTo(fontId);
        assertThat(mapper.writeValueAsString(restored)).isEqualTo(json);
        var background = new BufferedImage(1, 1, BufferedImage.TYPE_INT_RGB);
        background.setRGB(0, 0, Color.WHITE.getRGB());
        var renderer = new EqslPngRenderer();
        var values = Map.of("call", "BI1KBU");
        assertThat(renderer.render(400, 250, background, BackgroundFit.COVER, layouts.resolve(restored, values, EqslTestFonts.RENDER_FONTS)))
            .containsExactly(renderer.render(400, 250, background, BackgroundFit.COVER, layouts.resolve(source, values, EqslTestFonts.RENDER_FONTS)));
    }

    @Test
    void legacyLayoutKeepsItsJsonAndRendersExactlyAsExplicitTop() throws Exception {
        var mapper = JsonMapper.builder().build();
        String legacyJson = "{\"width\":400,\"height\":250,\"backgroundFit\":\"COVER\",\"elements\":["
            + "{\"id\":\"a\",\"content\":\"中文 QSL\\n第二行\",\"x\":10,\"y\":10,\"width\":380,\"height\":230,"
            + "\"fontId\":\"noto-sans-sc\",\"fontSize\":22.0,\"color\":\"#223344\",\"bold\":false,\"italic\":false,"
            + "\"alignment\":\"LEFT\"}]}";
        var legacy = layouts.validate(mapper.readValue(legacyJson, EqslTemplateModels.Layout.class));
        assertThat(mapper.writeValueAsString(legacy)).isEqualTo(legacyJson);
        assertThat(legacy.elements().getFirst().verticalAlignment()).isNull();
        var explicitTop = layouts.validate(mapper.readValue(
            legacyJson.replace("\"alignment\":\"LEFT\"", "\"alignment\":\"LEFT\",\"verticalAlignment\":\"TOP\""),
            EqslTemplateModels.Layout.class));
        var background = new BufferedImage(1, 1, BufferedImage.TYPE_INT_RGB);
        background.setRGB(0, 0, Color.WHITE.getRGB());
        var renderer = new EqslPngRenderer();
        assertThat(renderer.render(400, 250, background, BackgroundFit.COVER, layouts.resolve(legacy, Map.of(), EqslTestFonts.RENDER_FONTS)))
            .containsExactly(renderer.render(400, 250, background, BackgroundFit.COVER, layouts.resolve(explicitTop, Map.of(), EqslTestFonts.RENDER_FONTS)));
        assertThat(mapper.writeValueAsString(legacy)).isEqualTo(legacyJson);
    }

    @ParameterizedTest
    @EnumSource(VerticalAlignment.class)
    void verticalAlignmentSurvivesJsonValidationAndTextResolution(VerticalAlignment vertical) {
        var mapper = JsonMapper.builder().build();
        var box = new EqslTemplateModels.Element("a", "中文 {{call}}", 10L, 10L, 380L, 230L,
            "noto-sans-sc", 22d, "#223344", false, false, Alignment.RIGHT, vertical);
        var source = layout(box);
        var json = mapper.writeValueAsString(source);
        assertThat(json).contains("\"verticalAlignment\":\"" + vertical + "\"");
        var accepted = layouts.validate(mapper.readValue(json, EqslTemplateModels.Layout.class));
        assertThat(accepted).isEqualTo(source);
        var resolved = layouts.resolve(accepted, Map.of("call", "BI1KBU"), EqslTestFonts.RENDER_FONTS).getFirst();
        assertThat(resolved.text()).isEqualTo("中文 BI1KBU");
        assertThat(resolved.alignment()).isEqualTo(Alignment.RIGHT);
        assertThat(resolved.verticalAlignment()).isEqualTo(vertical);
    }

    @ParameterizedTest
    @ValueSource(strings = {"\"SIDEWAYS\"", "\"top\"", "\"\"", "\" TOP \"", "\"1\"", "0", "1", "2", "1.0", "true", "{}", "[]"})
    void invalidVerticalAlignmentIsNotReinterpretedAsLegacyTop(String value) {
        var mapper = JsonMapper.builder().build();
        String json = mapper.writeValueAsString(layout(element("a", "文字")))
            .replace("\"alignment\":\"LEFT\"", "\"alignment\":\"LEFT\",\"verticalAlignment\":" + value);
        assertThatThrownBy(() -> mapper.readValue(json, EqslTemplateModels.Layout.class)).isInstanceOf(RuntimeException.class);
    }

    @Test
    void rejectsUnpairedUnicodeBeforePersistenceWithoutChangingValidSupplementaryCharacters() {
        invalid(() -> layouts.validate(layout(element("a", "\uD800"))));
        invalid(() -> layouts.validate(layout(element("a", "\uDC00"))));
        assertThat(layouts.validate(layout(element("a", "\uD842\uDFB7"))).elements().getFirst().content())
            .isEqualTo("\uD842\uDFB7");
    }

    static EqslTemplateModels.Layout layout(EqslTemplateModels.Element... boxes) {
        return new EqslTemplateModels.Layout(400L, 250L, BackgroundFit.COVER, List.of(boxes));
    }

    static EqslTemplateModels.Element element(String id, String text) {
        return new EqslTemplateModels.Element(id, text, 10L, 10L, 380L, 230L,
            "noto-sans-sc", 22d, "#223344", false, false, Alignment.LEFT, null);
    }

    private static void invalid(org.assertj.core.api.ThrowableAssert.ThrowingCallable action) {
        assertThatThrownBy(action).isInstanceOfSatisfying(ResponseStatusException.class,
            error -> assertThat(error.getStatusCode().value()).isEqualTo(400));
    }
}
