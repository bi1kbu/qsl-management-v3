package com.bi1kbu.qsl.eqsl.template;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.bi1kbu.qsl.eqsl.render.EqslFonts;
import com.bi1kbu.qsl.eqsl.render.EqslPngRenderer.Alignment;
import com.bi1kbu.qsl.eqsl.render.EqslPngRenderer.BackgroundFit;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.json.JsonMapper;

class EqslTemplateLayoutTest {
    private static final EqslFonts FONTS = new EqslFonts();
    private final EqslTemplateLayout layouts = new EqslTemplateLayout(FONTS);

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
        invalid(() -> layouts.resolve(accepted, Map.of("name", "中".repeat(3500))));
        var oversized = source.stream().map(box -> element(box.id(), "x".repeat(3500))).toList();
        invalid(() -> layouts.validate(new EqslTemplateModels.Layout(400L, 250L, BackgroundFit.COVER, oversized)));
    }

    @Test
    void rejectsOutOfBoundsCoordinatesDuplicateIdsAndUnknownFonts() {
        invalid(() -> layouts.validate(new EqslTemplateModels.Layout(4097L, 1L, BackgroundFit.COVER, List.of())));
        invalid(() -> layouts.validate(new EqslTemplateModels.Layout(1L, 1L, BackgroundFit.COVER,
            List.of(new EqslTemplateModels.Element("a", "", Long.MAX_VALUE, 0L, 1L, 1L,
                "noto-sans-sc", 12d, "#000000", false, false, Alignment.LEFT)))));
        invalid(() -> layouts.validate(layout(element("a", ""), element("a", ""))));
        invalid(() -> layouts.validate(layout(new EqslTemplateModels.Element("a", "", 0L, 0L, 50L, 50L,
            "system-font", 12d, "#000000", false, false, Alignment.LEFT))));
        for (double size : new double[] {Double.NaN, Double.POSITIVE_INFINITY, 0, 513}) {
            invalid(() -> layouts.validate(layout(new EqslTemplateModels.Element("a", "", 0L, 0L, 50L, 50L,
                "noto-sans-sc", size, "#000000", false, false, Alignment.LEFT))));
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
            "noto-sans-sc", 22d, "#223344", false, false, Alignment.LEFT);
    }

    private static void invalid(org.assertj.core.api.ThrowableAssert.ThrowingCallable action) {
        assertThatThrownBy(action).isInstanceOfSatisfying(ResponseStatusException.class,
            error -> assertThat(error.getStatusCode().value()).isEqualTo(400));
    }
}
