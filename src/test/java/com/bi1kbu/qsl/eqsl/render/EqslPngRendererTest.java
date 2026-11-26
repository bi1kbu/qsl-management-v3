package com.bi1kbu.qsl.eqsl.render;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.bi1kbu.qsl.eqsl.render.EqslPngRenderer.Alignment;
import com.bi1kbu.qsl.eqsl.render.EqslPngRenderer.BackgroundFit;
import com.bi1kbu.qsl.eqsl.render.EqslPngRenderer.TextBox;
import com.bi1kbu.qsl.eqsl.render.EqslPngRenderer.TextBoxException;
import com.bi1kbu.qsl.eqsl.render.EqslPngRenderer.VerticalAlignment;
import java.awt.Color;
import java.awt.Font;
import java.awt.Rectangle;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

class EqslPngRendererTest {
    private static final Font FONT = new Font(Font.MONOSPACED, Font.PLAIN, 20);
    private final EqslPngRenderer renderer = new EqslPngRenderer();

    @Test
    void generatesRealPngWithRequestedDimensionsAndCenteredCoverWithoutChangingBackground() throws Exception {
        var background = image(300, 100, Color.GREEN);
        var graphics = background.createGraphics();
        graphics.setColor(Color.RED);
        graphics.fillRect(0, 0, 100, 100);
        graphics.setColor(Color.BLUE);
        graphics.fillRect(200, 0, 100, 100);
        graphics.dispose();

        byte[] png = renderer.render(80, 80, background, BackgroundFit.COVER, List.of());
        assertThat(Arrays.copyOf(png, 8)).containsExactly((byte) 137, (byte) 80, (byte) 78, (byte) 71,
            (byte) 13, (byte) 10, (byte) 26, (byte) 10);
        var result = decode(png);
        assertThat(result.getWidth()).isEqualTo(80);
        assertThat(result.getHeight()).isEqualTo(80);
        assertThat(result.getRGB(10, 10)).isEqualTo(Color.GREEN.getRGB());
        assertThat(result.getRGB(70, 70)).isEqualTo(Color.GREEN.getRGB());
        assertThat(background.getRGB(20, 20)).isEqualTo(Color.RED.getRGB());
        assertThat(background.getRGB(220, 20)).isEqualTo(Color.BLUE.getRGB());
    }

    @Test
    void containKeepsAspectRatioAndTransparentCenteredMargins() throws Exception {
        var result = decode(renderer.render(90, 90, image(90, 30, Color.ORANGE), BackgroundFit.CONTAIN, List.of()));
        assertThat(result.getRGB(45, 10) >>> 24).isZero();
        assertThat(result.getRGB(45, 80) >>> 24).isZero();
        assertThat(result.getRGB(45, 30)).isEqualTo(Color.ORANGE.getRGB());
        assertThat(result.getRGB(45, 59)).isEqualTo(Color.ORANGE.getRGB());
    }

    @Test
    void wrapsAtWordBoundariesAndPreservesExplicitLineBreaks() throws Exception {
        assertSamePixels(render(box("message", "MM MM", 5, 5, 35, 90)),
            render(box("message", "MM\nMM", 5, 5, 35, 90)));
        assertSamePixels(render(box("message", "MM\r\nMM\rMM", 5, 5, 35, 90)),
            render(box("message", "MM\nMM\nMM", 5, 5, 35, 90)));
    }

    @Test
    void wrapsLongUnspacedTextWithoutDroppingCharacters() throws Exception {
        assertSamePixels(render(box("call", "MMMM", 5, 5, 27, 90)),
            render(box("call", "MM\nMM", 5, 5, 27, 90)));
    }

    @Test
    void keepsCombiningMarksWithTheirBaseCharacterWhenWrapping() throws Exception {
        assertSamePixels(render(box("message", "A\u0301A\u0301", 5, 5, 18, 90)),
            render(box("message", "A\u0301\nA\u0301", 5, 5, 18, 90)));
    }

    @Test
    void reportsSpecificBoxAndOverflowingLineInsteadOfTruncating() {
        assertThatThrownBy(() -> render(box("qso-facts", "MM\nMM", 5, 5, 60, 30)))
            .isInstanceOfSatisfying(TextBoxException.class, error -> {
                assertThat(error.boxId()).isEqualTo("qso-facts");
                assertThat(error).hasMessageContaining("第 2 行溢出");
            });
        assertThatThrownBy(() -> render(box("narrow-call", "M", 5, 5, 1, 90)))
            .isInstanceOfSatisfying(TextBoxException.class,
                error -> assertThat(error.boxId()).isEqualTo("narrow-call"))
            .hasMessageContaining("宽度不足");
    }

    @Test
    void retainsBlankLinesIncludingTrailingLineBreak() throws Exception {
        var single = ink(render(box("message", "MM", 5, 5, 60, 90)));
        var withBlank = ink(render(box("message", "\nMM", 5, 5, 60, 90)));
        assertThat(withBlank.y).isGreaterThan(single.y);
        assertThat(withBlank.height).isEqualTo(single.height);
        assertThatThrownBy(() -> render(box("message", "MM\n", 5, 5, 60, 30)))
            .isInstanceOf(TextBoxException.class).hasMessageContaining("第 2 行溢出");
    }

    @Test
    void rendersLeftCenterAndRightAlignmentInsideTheSameBox() throws Exception {
        var left = ink(render(styled("MM", Alignment.LEFT, false, false)));
        var center = ink(render(styled("MM", Alignment.CENTER, false, false)));
        var right = ink(render(styled("MM", Alignment.RIGHT, false, false)));
        assertThat(center.x - left.x).isBetween((right.x - left.x) / 2 - 1, (right.x - left.x) / 2 + 1);
        assertThat(right.x).isGreaterThan(center.x);
        assertThat(center.x).isGreaterThan(left.x);
        assertThat(List.of(left.y, center.y, right.y)).containsOnly(left.y);
        assertThat(right.x + right.width).isLessThanOrEqualTo(110);
    }

    @ParameterizedTest
    @EnumSource(VerticalAlignment.class)
    void ninePositionsAlignTheWholeMultilineBlockWithoutChangingItsPixels(VerticalAlignment vertical) throws Exception {
        for (String text : List.of("MM", "MM\nM")) {
            var left = ink(render(aligned(text, Alignment.LEFT, vertical)));
            var center = ink(render(aligned(text, Alignment.CENTER, vertical)));
            var right = ink(render(aligned(text, Alignment.RIGHT, vertical)));
            assertThat(center.x - left.x).isBetween((right.x - left.x) / 2 - 1, (right.x - left.x) / 2 + 1);
            assertThat(left.x).isLessThan(center.x);
            assertThat(center.x).isLessThan(right.x);
            assertThat(List.of(left.y, center.y, right.y)).containsOnly(left.y);
            for (var horizontal : Alignment.values()) {
                var top = render(aligned(text, horizontal, VerticalAlignment.TOP));
                var bottom = render(aligned(text, horizontal, VerticalAlignment.BOTTOM));
                var actual = render(aligned(text, horizontal, vertical));
                var topBounds = ink(top);
                var bottomBounds = ink(bottom);
                var actualBounds = ink(actual);
                assertThat(bottomBounds.y).isGreaterThan(topBounds.y);
                if (vertical == VerticalAlignment.MIDDLE) {
                    assertThat(actualBounds.y - topBounds.y)
                        .isBetween((bottomBounds.y - topBounds.y) / 2 - 1, (bottomBounds.y - topBounds.y) / 2 + 1);
                }
                assertThat(actualBounds.x).isEqualTo(topBounds.x);
                assertThat(actualBounds.width).isEqualTo(topBounds.width);
                assertThat(actualBounds.height).isEqualTo(topBounds.height);
                assertSamePixels(actual.getSubimage(actualBounds.x, actualBounds.y, actualBounds.width, actualBounds.height),
                    top.getSubimage(topBounds.x, topBounds.y, topBounds.width, topBounds.height));
                assertThat(actualBounds.y).isGreaterThanOrEqualTo(10);
                assertThat(actualBounds.y + actualBounds.height).isLessThanOrEqualTo(80);
            }
        }
    }

    @ParameterizedTest
    @EnumSource(VerticalAlignment.class)
    void verticalAlignmentUsesWrappedLinesAndPreservesBlankLines(VerticalAlignment vertical) throws Exception {
        var wrapped = new TextBox("message", "MMMM", 5, 5, 27, 90, FONT, 20,
            Color.BLACK, false, false, Alignment.CENTER, vertical);
        var explicit = new TextBox("message", "MM\nMM", 5, 5, 27, 90, FONT, 20,
            Color.BLACK, false, false, Alignment.CENTER, vertical);
        assertSamePixels(render(wrapped), render(explicit));
        var single = ink(render(aligned("MM", Alignment.LEFT, vertical)));
        var leading = ink(render(aligned("\nMM", Alignment.LEFT, vertical)));
        var trailing = ink(render(aligned("MM\n", Alignment.LEFT, vertical)));
        switch (vertical) {
            case TOP -> {
                assertThat(leading.y).isGreaterThan(single.y);
                assertThat(trailing.y).isEqualTo(single.y);
            }
            case MIDDLE -> {
                assertThat(leading.y).isGreaterThan(single.y);
                assertThat(trailing.y).isLessThan(single.y);
            }
            case BOTTOM -> {
                assertThat(leading.y).isEqualTo(single.y);
                assertThat(trailing.y).isLessThan(single.y);
            }
        }
        assertThat(leading.height).isEqualTo(single.height);
        assertThat(trailing.height).isEqualTo(single.height);
    }

    @Test
    void bothBundledFontsKeepChineseEnglishAndStyledOverhangInsideAllNinePositions() throws Exception {
        var fonts = new EqslFonts();
        for (var option : fonts.options()) {
            for (boolean styled : List.of(false, true)) {
                for (var horizontal : Alignment.values()) {
                    Rectangle previous = null;
                    for (var vertical : VerticalAlignment.values()) {
                        var box = new TextBox("message", "通联 QSL\njff 73", 10, 10, 100, 70,
                            fonts.font(option.id()), 14, Color.BLACK, styled, styled, horizontal, vertical);
                        var bounds = ink(render(box));
                        assertThat(bounds.x).isGreaterThanOrEqualTo(10);
                        assertThat(bounds.y).isGreaterThanOrEqualTo(10);
                        assertThat(bounds.x + bounds.width).isLessThanOrEqualTo(110);
                        assertThat(bounds.y + bounds.height).isLessThanOrEqualTo(80);
                        if (previous != null) {
                            assertThat(bounds.y).isGreaterThan(previous.y);
                            assertThat(bounds.x).isEqualTo(previous.x);
                            assertThat(bounds.width).isEqualTo(previous.width);
                            assertThat(bounds.height).isEqualTo(previous.height);
                        }
                        previous = bounds;
                    }
                }
            }
        }
    }

    @Test
    void exactFitHasTheSameResultForAllVerticalPositionsAndOnePixelLessRejects() throws Exception {
        int fittingHeight = 0;
        for (int height = 1; height <= 90; height++) {
            try {
                render(new TextBox("message", "MM\nM", 5, 5, 60, height, FONT, 20,
                    Color.BLACK, false, false, Alignment.LEFT, VerticalAlignment.TOP));
                fittingHeight = height;
                break;
            } catch (TextBoxException error) {
                assertThat(error).hasMessageContaining("高度不足");
            }
        }
        assertThat(fittingHeight).isBetween(2, 90);
        int exactHeight = fittingHeight;
        BufferedImage reference = null;
        for (var vertical : VerticalAlignment.values()) {
            var exact = render(new TextBox("message", "MM\nM", 5, 5, 60, exactHeight, FONT, 20,
                Color.BLACK, false, false, Alignment.LEFT, vertical));
            if (reference != null) { assertSamePixels(reference, exact); }
            reference = exact;
            assertThatThrownBy(() -> render(new TextBox("message", "MM\nM", 5, 5, 60, exactHeight - 1,
                FONT, 20, Color.BLACK, false, false, Alignment.LEFT, vertical)))
                .isInstanceOf(TextBoxException.class).hasMessageContaining("第 2 行溢出");
        }
    }

    @Test
    void drawsRequestedColorAndAccountsForBoldItalicOverhang() throws Exception {
        var box = new TextBox("style", "jff", 10, 10, 100, 70, FONT, 30, Color.RED, true, true, Alignment.LEFT, VerticalAlignment.TOP);
        var result = render(box);
        var bounds = ink(result);
        assertThat(bounds.x).isGreaterThanOrEqualTo(box.x());
        assertThat(bounds.y).isGreaterThanOrEqualTo(box.y());
        assertThat(bounds.x + bounds.width).isLessThanOrEqualTo(box.x() + box.width());
        assertThat(bounds.y + bounds.height).isLessThanOrEqualTo(box.y() + box.height());
        assertThat(pixels(result)).contains(Color.RED.getRGB());
        assertThat(pixels(result)).isNotEqualTo(pixels(render(styled("jff", Alignment.LEFT, false, false))));
    }

    @ParameterizedTest
    @EnumSource(VerticalAlignment.class)
    void acceptsEmptyTextAndTransparentTextWithoutInventingContent(VerticalAlignment vertical) throws Exception {
        var blank = render(new TextBox("empty", "", 0, 0, 1, 1, FONT, 20,
            Color.BLACK, false, false, Alignment.LEFT, vertical));
        assertThat(pixels(blank)).containsOnly(Color.WHITE.getRGB());
        var transparent = new TextBox("transparent", "MM", 0, 0, 100, 90, FONT, 20,
            new Color(255, 0, 0, 0), false, false, Alignment.LEFT, vertical);
        assertThat(pixels(render(transparent))).containsOnly(Color.WHITE.getRGB());
    }

    @Test
    void rejectsMissingGlyphMalformedUnicodeAndUnsupportedControlCharacters() {
        for (String value : List.of("\uDBFF\uDFFF", "\uD800", "A\tB", "A\u0000B")) {
            assertThatThrownBy(() -> render(box("message", value, 0, 0, 100, 90)))
                .isInstanceOfSatisfying(TextBoxException.class, error -> assertThat(error.boxId()).isEqualTo("message"));
        }
    }

    @Test
    void acceptsMinimumCanvasAndMaximumPlacementWithoutAllocatingHugeImages() throws Exception {
        var minimum = decode(renderer.render(1, 1, image(1, 1, Color.BLUE), BackgroundFit.COVER, List.of()));
        assertThat(minimum.getRGB(0, 0)).isEqualTo(Color.BLUE.getRGB());
        assertThat(EqslPngRenderer.backgroundPlacement(4096, 4096, 4096, 4096, BackgroundFit.COVER))
            .isEqualTo(new EqslPngRenderer.BackgroundPlacement(0, 0, 4096, 4096));
        assertThat(EqslPngRenderer.backgroundPlacement(300, 100, 100, 100, BackgroundFit.COVER))
            .isEqualTo(new EqslPngRenderer.BackgroundPlacement(-100, 0, 300, 100));
    }

    @Test
    void rejectsInvalidDimensionsAndAbsentRequiredInputs() {
        var background = image(1, 1, Color.WHITE);
        for (int invalid : new int[] {0, -1, 4097, Integer.MAX_VALUE}) {
            assertThatThrownBy(() -> renderer.render(invalid, 1, background, BackgroundFit.COVER, List.of()))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("画布");
            assertThatThrownBy(() -> EqslPngRenderer.backgroundPlacement(1, invalid, 1, 1, BackgroundFit.COVER))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("底图");
        }
        assertThatThrownBy(() -> renderer.render(1, 1, null, BackgroundFit.COVER, List.of()))
            .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("底图");
        assertThatThrownBy(() -> renderer.render(1, 1, background, null, List.of()))
            .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("适配方式");
        assertThatThrownBy(() -> renderer.render(1, 1, background, BackgroundFit.COVER, null))
            .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("文本框列表");
    }

    @Test
    void rejectsInvalidGeometryFontAndTextLimits() {
        var valid = box("valid", "MM", 0, 0, 100, 90);
        var invalid = List.of(
            box("negative", "M", -1, 0, 100, 90),
            box("outside", "M", 100, 0, 100, 90),
            box("overflow", "M", Integer.MAX_VALUE, 0, Integer.MAX_VALUE, 90),
            box("empty-width", "M", 0, 0, 0, 90),
            box("long", "M".repeat(4001), 0, 0, 100, 90),
            new TextBox("font", "M", 0, 0, 100, 90, null, 20, Color.BLACK, false, false, Alignment.LEFT, VerticalAlignment.TOP),
            new TextBox("text", null, 0, 0, 100, 90, FONT, 20, Color.BLACK, false, false, Alignment.LEFT, VerticalAlignment.TOP),
            new TextBox("color", "M", 0, 0, 100, 90, FONT, 20, null, false, false, Alignment.LEFT, VerticalAlignment.TOP),
            new TextBox("align", "M", 0, 0, 100, 90, FONT, 20, Color.BLACK, false, false, null, VerticalAlignment.TOP),
            new TextBox("vertical", "M", 0, 0, 100, 90, FONT, 20, Color.BLACK, false, false, Alignment.LEFT, null));
        for (var box : invalid) {
            assertThatThrownBy(() -> render(box)).isInstanceOfSatisfying(TextBoxException.class,
                error -> assertThat(error.boxId()).isEqualTo(box.id()));
        }
        for (float size : new float[] {0, -1, 513, Float.NaN, Float.POSITIVE_INFINITY}) {
            var box = new TextBox("size", "M", 0, 0, 100, 90, FONT, size, Color.BLACK, false, false, Alignment.LEFT, VerticalAlignment.TOP);
            assertThatThrownBy(() -> render(box)).isInstanceOf(TextBoxException.class).hasMessageContaining("字号");
        }
        assertInvalidBoxes(List.of(valid, valid), "编号");
        assertInvalidBoxes(Collections.singletonList(null), "文本框");
        assertInvalidBoxes(Collections.nCopies(101, valid), "最多 100");
        var tooMuchText = new ArrayList<TextBox>();
        for (int i = 0; i < 6; i++) { tooMuchText.add(box("box-" + i, " ".repeat(4000), 0, 0, 100, 90)); }
        assertInvalidBoxes(tooMuchText, "全部文字");
    }

    private void assertInvalidBoxes(List<TextBox> boxes, String message) {
        assertThatThrownBy(() -> renderer.render(120, 100, image(1, 1, Color.WHITE), BackgroundFit.COVER, boxes))
            .isInstanceOf(IllegalArgumentException.class).hasMessageContaining(message);
    }

    private BufferedImage render(TextBox box) throws IOException {
        return decode(renderer.render(120, 100, image(1, 1, Color.WHITE), BackgroundFit.COVER, List.of(box)));
    }

    private static TextBox aligned(String text, Alignment alignment, VerticalAlignment vertical) {
        return new TextBox("message", text, 10, 10, 100, 70, FONT, 20, Color.BLACK, false, false, alignment, vertical);
    }

    private static TextBox styled(String text, Alignment alignment, boolean bold, boolean italic) {
        return new TextBox("message", text, 10, 10, 100, 70, FONT, 20, Color.BLACK, bold, italic, alignment, VerticalAlignment.TOP);
    }

    private static TextBox box(String id, String text, int x, int y, int width, int height) {
        return new TextBox(id, text, x, y, width, height, FONT, 20, Color.BLACK, false, false, Alignment.LEFT, VerticalAlignment.TOP);
    }

    private static BufferedImage image(int width, int height, Color color) {
        var image = new BufferedImage(width, height, BufferedImage.TYPE_INT_ARGB);
        var graphics = image.createGraphics();
        graphics.setColor(color);
        graphics.fillRect(0, 0, width, height);
        graphics.dispose();
        return image;
    }

    private static BufferedImage decode(byte[] png) throws IOException {
        return javax.imageio.ImageIO.read(new ByteArrayInputStream(png));
    }

    private static int[] pixels(BufferedImage image) {
        return image.getRGB(0, 0, image.getWidth(), image.getHeight(), null, 0, image.getWidth());
    }

    private static void assertSamePixels(BufferedImage first, BufferedImage second) {
        assertThat(pixels(first)).containsExactly(pixels(second));
    }

    private static Rectangle ink(BufferedImage image) {
        Rectangle result = null;
        for (int y = 0; y < image.getHeight(); y++) {
            for (int x = 0; x < image.getWidth(); x++) {
                if (image.getRGB(x, y) == Color.WHITE.getRGB()) { continue; }
                var pixel = new Rectangle(x, y, 1, 1);
                result = result == null ? pixel : result.union(pixel);
            }
        }
        assertThat(result).isNotNull();
        return result;
    }
}
