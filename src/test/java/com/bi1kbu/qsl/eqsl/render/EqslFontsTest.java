package com.bi1kbu.qsl.eqsl.render;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.within;

import com.bi1kbu.qsl.eqsl.render.EqslPngRenderer.Alignment;
import com.bi1kbu.qsl.eqsl.render.EqslPngRenderer.BackgroundFit;
import com.bi1kbu.qsl.eqsl.render.EqslPngRenderer.TextBox;
import com.bi1kbu.qsl.eqsl.render.EqslPngRenderer.TextBoxException;
import com.bi1kbu.qsl.eqsl.render.EqslPngRenderer.VerticalAlignment;
import java.awt.Color;
import java.awt.Font;
import java.awt.font.FontRenderContext;
import java.awt.font.TextLayout;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import javax.imageio.ImageIO;
import org.junit.jupiter.api.Test;

class EqslFontsTest {
    private static final EqslFonts FONTS = new EqslFonts();

    @Test
    void exposesStableBundledFamiliesWithChineseAndLatinCoverage() {
        assertThat(FONTS.options()).containsExactly(
            new EqslFonts.Option("noto-sans-sc", "Noto 中文黑体", "Noto Sans SC"),
            new EqslFonts.Option("noto-serif-sc", "Noto 中文宋体", "Noto Serif SC"),
            new EqslFonts.Option("noto-sans-mono-cjk-sc", "Noto 中文等宽黑体", "Noto Sans Mono CJK SC"),
            new EqslFonts.Option("harmonyos-sans-sc", "HarmonyOS Sans SC（鸿蒙黑体）", "HarmonyOS Sans SC"));
        for (var option : FONTS.options()) {
            var font = FONTS.font(option.id());
            assertThat(font.getFamily(Locale.ROOT)).isEqualTo(option.family());
            assertThat(font.canDisplayUpTo("电子通联卡片 呼号 日期 时间 模式 波段 信号报告 中文 ABCDEFG xyz 0123456789 /+-.,"))
                .isEqualTo(-1);
            assertThat(FONTS.font(option.id())).isSameAs(font);
        }
        assertThatThrownBy(() -> FONTS.options().clear()).isInstanceOf(UnsupportedOperationException.class);
    }

    @Test
    void rendersChineseAndEnglishWithEveryFontAndDerivedStyles() throws Exception {
        var background = new BufferedImage(1, 1, BufferedImage.TYPE_INT_RGB);
        background.setRGB(0, 0, Color.WHITE.getRGB());
        var renderer = new EqslPngRenderer();
        for (var option : FONTS.options()) {
            for (boolean styled : List.of(false, true)) {
                var box = new TextBox("message", "电子通联卡片\nQSL 73 / 中文", 10, 10, 380, 110,
                    FONTS.font(option.id()), 30, Color.BLACK, styled, styled, Alignment.LEFT, VerticalAlignment.TOP);
                byte[] png = renderer.render(400, 130, background, BackgroundFit.COVER, List.of(box));
                var image = ImageIO.read(new ByteArrayInputStream(png));
                assertThat(image.getWidth()).isEqualTo(400);
                assertThat(image.getHeight()).isEqualTo(130);
                assertThat(Arrays.stream(image.getRGB(10, 10, 380, 110, null, 0, 380))
                    .anyMatch(pixel -> pixel != Color.WHITE.getRGB())).isTrue();
                assertThat(FONTS.font(option.id()).getStyle()).isEqualTo(Font.PLAIN);
                assertThat(FONTS.font(option.id()).getSize2D()).isEqualTo(1);
            }
        }
    }

    @Test
    void monoFontAlignsAllPrintableAsciiAndUsesTwoCellsForChinese() {
        var font = FONTS.font("noto-sans-mono-cjk-sc").deriveFont(32f);
        var context = new FontRenderContext(null, true, true);
        float cellWidth = new TextLayout("0", font, context).getAdvance();
        for (char character = ' '; character <= '~'; character++) {
            assertThat(new TextLayout(String.valueOf(character), font, context).getAdvance())
                .as("ASCII U+%04X", (int) character).isCloseTo(cellWidth, within(0.01f));
        }
        for (char character : "中文通联".toCharArray()) {
            assertThat(new TextLayout(String.valueOf(character), font, context).getAdvance())
                .as("Chinese character %s", character).isCloseTo(cellWidth * 2, within(0.01f));
        }
    }

    @Test
    void harmonyOsUsesDefaultProportionalLettersAndAlignedDigits() {
        var font = FONTS.font("harmonyos-sans-sc").deriveFont(32f);
        var context = new FontRenderContext(null, true, true);
        assertThat(new TextLayout("i", font, context).getAdvance())
            .isLessThan(new TextLayout("W", font, context).getAdvance());
        float digitWidth = new TextLayout("0", font, context).getAdvance();
        for (char digit = '1'; digit <= '9'; digit++) {
            assertThat(new TextLayout(String.valueOf(digit), font, context).getAdvance())
                .as("Digit %s", digit).isCloseTo(digitWidth, within(0.01f));
        }
    }

    @Test
    void rejectsUnknownFontIdsWithoutUsingSystemFonts() {
        for (String id : new String[] {null, "", " ", "Dialog", "Arial", "NOTO-SANS-SC", "../NotoSansSC-Regular.otf"}) {
            assertThatThrownBy(() -> FONTS.font(id)).isInstanceOf(IllegalArgumentException.class).hasMessageContaining("未知");
        }
    }

    @Test
    void missingGlyphFailsRatherThanBorrowingFromAnInstalledEmojiFont() {
        var background = new BufferedImage(1, 1, BufferedImage.TYPE_INT_RGB);
        for (var option : FONTS.options()) {
            assertThat(FONTS.font(option.id()).canDisplay(0x1F600)).isFalse();
            var box = new TextBox("message", "\uD83D\uDE00", 0, 0, 100, 100,
                FONTS.font(option.id()), 20, Color.BLACK, false, false, Alignment.LEFT, VerticalAlignment.TOP);
            assertThatThrownBy(() -> new EqslPngRenderer().render(100, 100, background, BackgroundFit.COVER, List.of(box)))
                .isInstanceOf(TextBoxException.class).hasMessageContaining("U+1F600");
        }
    }
}
