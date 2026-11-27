package com.bi1kbu.qsl.eqsl.template;

import com.bi1kbu.qsl.api.InputText;
import com.bi1kbu.qsl.eqsl.render.EqslPngRenderer;
import java.awt.Color;
import java.awt.Font;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import org.springframework.stereotype.Component;

@Component
public class EqslTemplateLayout {
    public EqslTemplateModels.Layout validate(EqslTemplateModels.Layout input) {
        if (input == null || input.backgroundFit() == null || input.elements() == null) {
            throw InputText.invalid("须提供完整画布、底图适配方式和文本框列表");
        }
        int width = dimension(input.width()), height = dimension(input.height());
        if ((long) width * height > EqslPngRenderer.MAX_PIXELS
            || input.elements().size() > EqslPngRenderer.MAX_TEXT_BOXES) {
            throw InputText.invalid("画布总像素或文本框数量超过电子卡上限");
        }
        var ids = new HashSet<String>();
        var elements = new ArrayList<EqslTemplateModels.Element>();
        int total = 0;
        for (var element : input.elements()) {
            if (element == null) { throw InputText.invalid("文本框不能为空"); }
            String id = InputText.required(element.id(), "文本框编号", 128);
            if (!id.matches("[A-Za-z0-9_-]+") || !ids.add(id)) { throw InputText.invalid("文本框编号须为字母、数字、横线或下划线且不能重复"); }
            int boxWidth = dimension(element.width()), boxHeight = dimension(element.height());
            if (element.x() == null || element.y() == null || element.x() < 0 || element.y() < 0
                || element.x() > width - boxWidth || element.y() > height - boxHeight) {
                throw InputText.invalid("文本框「" + id + "」须完整位于画布内");
            }
            if (element.fontSize() == null || !Double.isFinite(element.fontSize()) || element.fontSize() < 1
                || element.fontSize() > EqslPngRenderer.MAX_FONT_SIZE || element.alignment() == null
                || element.bold() == null || element.italic() == null) {
                throw InputText.invalid("文本框「" + id + "」字号、样式或对齐方式无效");
            }
            if (element.color() == null || !element.color().matches("#[0-9A-Fa-f]{6}")) {
                throw InputText.invalid("文字颜色须为 #RRGGBB 格式");
            }
            String fontId = InputText.required(element.fontId(), "电子卡字体", 128);
            EqslTemplateText.validate(element.content());
            total += element.content().length();
            if (total > EqslPngRenderer.MAX_TOTAL_TEXT_LENGTH) { throw InputText.invalid("全部模板文字超过 20000 个 UTF-16 字符"); }
            elements.add(new EqslTemplateModels.Element(id, element.content(), element.x(), element.y(),
                element.width(), element.height(), fontId, element.fontSize(), element.color(),
                element.bold(), element.italic(), element.alignment(), element.verticalAlignment()));
        }
        return new EqslTemplateModels.Layout(input.width(), input.height(), input.backgroundFit(), List.copyOf(elements));
    }

    public static Set<String> fontIds(EqslTemplateModels.Layout layout) { return newFontIds(layout, null); }

    public static Set<String> newFontIds(EqslTemplateModels.Layout layout, EqslTemplateModels.Layout previous) {
        var retained = previous == null ? Map.<String, String>of() : previous.elements().stream()
            .collect(Collectors.toMap(EqslTemplateModels.Element::id, EqslTemplateModels.Element::fontId));
        return layout.elements().stream().filter(element -> !element.fontId().equals(retained.get(element.id())))
            .map(EqslTemplateModels.Element::fontId).collect(Collectors.toSet());
    }

    public List<EqslPngRenderer.TextBox> resolve(EqslTemplateModels.Layout layout, Map<String, String> values, Map<String, Font> fonts) {
        var boxes = new ArrayList<EqslPngRenderer.TextBox>();
        int total = 0;
        for (var element : layout.elements()) {
            String text = EqslTemplateText.replace(element.content(), values);
            total += text.length();
            if (total > EqslPngRenderer.MAX_TOTAL_TEXT_LENGTH) { throw InputText.invalid("替换后的全部文字超过 20000 个 UTF-16 字符"); }
            Font font = fonts.get(element.fontId());
            if (font == null) { throw InputText.invalid("模板引用的电子卡字体不可用"); }
            boxes.add(new EqslPngRenderer.TextBox(element.id(), text, element.x().intValue(), element.y().intValue(),
                element.width().intValue(), element.height().intValue(), font,
                element.fontSize().floatValue(), Color.decode(element.color()), element.bold(), element.italic(), element.alignment(),
                element.verticalAlignment() == null ? EqslPngRenderer.VerticalAlignment.TOP : element.verticalAlignment()));
        }
        return List.copyOf(boxes);
    }

    private static int dimension(Long value) {
        if (value == null || value < 1 || value > EqslPngRenderer.MAX_DIMENSION) {
            throw InputText.invalid("画布及文本框尺寸须为 1–4096 的整数");
        }
        return value.intValue();
    }
}
