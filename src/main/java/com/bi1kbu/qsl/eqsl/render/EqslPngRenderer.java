package com.bi1kbu.qsl.eqsl.render;

import java.awt.Color;
import java.awt.Font;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.font.FontRenderContext;
import java.awt.font.LineBreakMeasurer;
import java.awt.font.TextAttribute;
import java.awt.font.TextLayout;
import java.awt.geom.AffineTransform;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.text.AttributedString;
import java.text.BreakIterator;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import javax.imageio.ImageIO;

/** Renders resolved text only. QSO selection, font availability and delivery belong to callers. */
public final class EqslPngRenderer {
    public static final int MAX_DIMENSION = 4096;
    public static final long MAX_PIXELS = 16_777_216;
    public static final int MAX_TEXT_BOXES = 100;
    public static final int MAX_TEXT_LENGTH = 4000;
    public static final int MAX_TOTAL_TEXT_LENGTH = 20_000;
    public static final float MAX_FONT_SIZE = 512;

    private static final FontRenderContext FONT_CONTEXT = new FontRenderContext(null, true, true);

    public enum BackgroundFit { COVER, CONTAIN }
    public enum Alignment { LEFT, CENTER, RIGHT }
    public enum VerticalAlignment { TOP, MIDDLE, BOTTOM }

    /** Coordinates and sizes are canvas pixels; alignment positions the whole text block within the box. */
    public record TextBox(String id, String text, int x, int y, int width, int height,
                          Font font, float fontSize, Color color, boolean bold, boolean italic,
                          Alignment alignment, VerticalAlignment verticalAlignment) { }

    public record BackgroundPlacement(double x, double y, double width, double height) { }

    public static final class TextBoxException extends IllegalArgumentException {
        private final String boxId;

        private TextBoxException(String boxId, String message) {
            super("文本框「" + boxId + "」：" + message);
            this.boxId = boxId;
        }

        public String boxId() { return boxId; }
    }

    /** The caller must bound image decoding before passing an already decoded background. */
    public byte[] render(int width, int height, BufferedImage background, BackgroundFit fit,
                         List<TextBox> textBoxes) throws IOException {
        dimensions(width, height, "画布");
        if (background == null) { throw new IllegalArgumentException("底图不能为空"); }
        var placement = backgroundPlacement(background.getWidth(), background.getHeight(), width, height, fit);
        var boxes = validateBoxes(width, height, textBoxes);
        var prepared = boxes.stream().map(EqslPngRenderer::prepare).toList();
        var image = new BufferedImage(width, height, BufferedImage.TYPE_INT_ARGB);
        var graphics = image.createGraphics();
        try {
            graphics.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BICUBIC);
            graphics.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON);
            graphics.setRenderingHint(RenderingHints.KEY_FRACTIONALMETRICS, RenderingHints.VALUE_FRACTIONALMETRICS_ON);
            var transform = AffineTransform.getTranslateInstance(placement.x(), placement.y());
            transform.scale(placement.width() / background.getWidth(), placement.height() / background.getHeight());
            graphics.drawImage(background, transform, null);
            for (var box : prepared) { draw(graphics, box); }
        } finally {
            graphics.dispose();
        }
        var output = new ByteArrayOutputStream();
        if (!ImageIO.write(image, "png", output)) { throw new IOException("PNG 编码器不可用"); }
        return output.toByteArray();
    }

    /** Explicit fit selection: cover crops centrally; contain leaves transparent margins. */
    public static BackgroundPlacement backgroundPlacement(int sourceWidth, int sourceHeight,
            int canvasWidth, int canvasHeight, BackgroundFit fit) {
        dimensions(sourceWidth, sourceHeight, "底图");
        dimensions(canvasWidth, canvasHeight, "画布");
        if (fit == null) { throw new IllegalArgumentException("必须明确底图适配方式"); }
        double horizontal = (double) canvasWidth / sourceWidth;
        double vertical = (double) canvasHeight / sourceHeight;
        double scale = fit == BackgroundFit.COVER ? Math.max(horizontal, vertical) : Math.min(horizontal, vertical);
        double scaledWidth = sourceWidth * scale;
        double scaledHeight = sourceHeight * scale;
        return new BackgroundPlacement((canvasWidth - scaledWidth) / 2, (canvasHeight - scaledHeight) / 2,
            scaledWidth, scaledHeight);
    }

    private static void dimensions(int width, int height, String label) {
        if (width < 1 || height < 1 || width > MAX_DIMENSION || height > MAX_DIMENSION
            || (long) width * height > MAX_PIXELS) {
            throw new IllegalArgumentException(label + "尺寸须为 1–" + MAX_DIMENSION
                + " 像素，且总像素不超过 " + MAX_PIXELS);
        }
    }

    private static List<TextBox> validateBoxes(int width, int height, List<TextBox> input) {
        if (input == null || input.size() > MAX_TEXT_BOXES) {
            throw new IllegalArgumentException("文本框列表不能为空，且最多 " + MAX_TEXT_BOXES + " 个");
        }
        var boxes = new ArrayList<TextBox>(input.size());
        var ids = new HashSet<String>();
        int totalLength = 0;
        for (var box : input) {
            if (box == null) { throw new IllegalArgumentException("文本框不能为空"); }
            if (box.id() == null || box.id().isBlank() || box.id().length() > 128 || !ids.add(box.id())) {
                throw new IllegalArgumentException("文本框编号须为 1–128 字符且不能重复");
            }
            if (box.x() < 0 || box.y() < 0 || box.width() < 1 || box.height() < 1
                || (long) box.x() + box.width() > width || (long) box.y() + box.height() > height) {
                throw invalid(box, "位置和尺寸必须完整位于画布内");
            }
            if (box.text() == null || box.text().length() > MAX_TEXT_LENGTH) {
                throw invalid(box, "文字不能为空值，且最多 " + MAX_TEXT_LENGTH + " 个 UTF-16 字符");
            }
            if (box.font() == null) { throw invalid(box, "必须提供明确的字体"); }
            if (!Float.isFinite(box.fontSize()) || box.fontSize() < 1 || box.fontSize() > MAX_FONT_SIZE) {
                throw invalid(box, "字号须为 1–" + (int) MAX_FONT_SIZE + " 像素");
            }
            if (box.color() == null || box.alignment() == null || box.verticalAlignment() == null) {
                throw invalid(box, "必须提供文字颜色和对齐方式");
            }
            totalLength += box.text().length();
            if (totalLength > MAX_TOTAL_TEXT_LENGTH) {
                throw new IllegalArgumentException("全部文字最多 " + MAX_TOTAL_TEXT_LENGTH + " 个 UTF-16 字符");
            }
            boxes.add(box);
        }
        return List.copyOf(boxes);
    }

    private static PreparedBox prepare(TextBox box) {
        String text = box.text().replace("\r\n", "\n").replace('\r', '\n');
        int style = (box.bold() ? Font.BOLD : Font.PLAIN) | (box.italic() ? Font.ITALIC : Font.PLAIN);
        Font font = box.font().deriveFont(style, box.fontSize());
        validateCharacters(box, text, font);
        if (text.isEmpty()) { return new PreparedBox(box, List.of(), 0); }
        var lines = new ArrayList<Line>();
        int height = 0;
        for (String paragraph : text.split("\n", -1)) {
            if (paragraph.isEmpty()) {
                var line = line(new TextLayout(" ", font, FONT_CONTEXT));
                height = append(box, lines, line, height);
                continue;
            }
            var attributed = new AttributedString(paragraph);
            attributed.addAttribute(TextAttribute.FONT, font);
            var measurer = new LineBreakMeasurer(attributed.getIterator(),
                BreakIterator.getLineInstance(Locale.ROOT), FONT_CONTEXT);
            var characters = BreakIterator.getCharacterInstance(Locale.ROOT);
            characters.setText(paragraph);
            while (measurer.getPosition() < paragraph.length()) {
                int start = measurer.getPosition();
                var layout = measurer.nextLayout(box.width());
                int limit = measurer.getPosition();
                // Width must include italic overhang and complete character clusters, not only advance.
                while (!characters.isBoundary(limit) || line(layout).width() > box.width()) {
                    limit = characters.preceding(limit);
                    if (limit <= start) { throw invalid(box, "宽度不足，无法完整放入一个字符"); }
                    measurer.setPosition(start);
                    layout = measurer.nextLayout(Float.MAX_VALUE, limit, false);
                }
                height = append(box, lines, line(layout), height);
            }
        }
        return new PreparedBox(box, List.copyOf(lines), height);
    }

    private static void validateCharacters(TextBox box, String text, Font font) {
        for (int offset = 0; offset < text.length();) {
            int codePoint = text.codePointAt(offset);
            if (codePoint >= Character.MIN_SURROGATE && codePoint <= Character.MAX_SURROGATE) {
                throw invalid(box, "文字包含不完整的 Unicode 字符");
            }
            if (codePoint != '\n' && Character.isISOControl(codePoint)) {
                throw invalid(box, "文字包含不支持的控制字符 U+" + Integer.toHexString(codePoint).toUpperCase(Locale.ROOT));
            }
            if (codePoint != '\n' && !font.canDisplay(codePoint)) {
                throw invalid(box, "所选字体不支持字符 U+" + Integer.toHexString(codePoint).toUpperCase(Locale.ROOT));
            }
            offset += Character.charCount(codePoint);
        }
    }

    private static int append(TextBox box, List<Line> lines, Line line, int currentHeight) {
        int height = currentHeight + line.height();
        if (height > box.height()) { throw invalid(box, "高度不足，文字在第 " + (lines.size() + 1) + " 行溢出"); }
        lines.add(line);
        return height;
    }

    private static Line line(TextLayout layout) {
        var pixels = layout.getPixelBounds(FONT_CONTEXT, 0, 0);
        int left = Math.min(0, pixels.x);
        int width = (int) Math.ceil(Math.max(layout.getVisibleAdvance(), pixels.getMaxX())) - left;
        int ascent = Math.max((int) Math.ceil(layout.getAscent()), -pixels.y);
        int descent = Math.max((int) Math.ceil(layout.getDescent() + layout.getLeading()), (int) pixels.getMaxY());
        return new Line(layout, width, left, ascent, ascent + descent);
    }

    private static void draw(Graphics2D graphics, PreparedBox prepared) {
        var box = prepared.box();
        graphics.setColor(box.color());
        int remainingHeight = box.height() - prepared.height();
        int top = box.y() + switch (box.verticalAlignment()) {
            case TOP -> 0;
            case MIDDLE -> remainingHeight / 2;
            case BOTTOM -> remainingHeight;
        };
        for (var line : prepared.lines()) {
            int remaining = box.width() - line.width();
            int alignment = switch (box.alignment()) {
                case LEFT -> 0;
                case CENTER -> remaining / 2;
                case RIGHT -> remaining;
            };
            line.layout().draw(graphics, box.x() + alignment - line.left(), top + line.ascent());
            top += line.height();
        }
    }

    private static TextBoxException invalid(TextBox box, String message) {
        return new TextBoxException(box.id(), message);
    }

    private record Line(TextLayout layout, int width, int left, int ascent, int height) { }
    private record PreparedBox(TextBox box, List<Line> lines, int height) { }
}
