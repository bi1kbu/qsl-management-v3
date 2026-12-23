package com.bi1kbu.qsl.printing;

import static com.bi1kbu.qsl.api.InputText.invalid;
import static com.bi1kbu.qsl.printing.PrintDocument.array;
import static com.bi1kbu.qsl.printing.PrintDocument.choice;
import static com.bi1kbu.qsl.printing.PrintDocument.finite;
import static com.bi1kbu.qsl.printing.PrintDocument.integer;
import static com.bi1kbu.qsl.printing.PrintDocument.object;
import static com.bi1kbu.qsl.printing.PrintDocument.positive;
import static com.bi1kbu.qsl.printing.PrintDocument.text;

import com.bi1kbu.qsl.api.InputText;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.util.Base64;
import java.util.HashSet;
import java.util.Set;
import javax.imageio.ImageIO;
import javax.imageio.stream.MemoryCacheImageInputStream;

/** qsl-print-template v1。保留绘制顺序、字段和内嵌资源，移除仅适用于原电脑的标定引用。 */
final class PrintTemplateParser {
    static final int MAX_PIXELS = 25_000_000;
    private static final int MAX_MM = 10_000;

    private PrintTemplateParser() { }

    static PrintDocument parse(JsonNode content) {
        var template = object(content, "模板", "format", "version", "id", "name", "unit", "page", "fields",
            "assets", "background", "elements", "elementOrder", "printerProfile");
        ObjectNode root = template.objectNode().setAll(template);
        // 仅共享版式。内置标定连同本机引用整体丢弃，旧的文件引用仍检查文件名。
        var local = root.remove("printerProfile");
        if (local != null && !local.has("embedded")) {
            var reference = object(local, "printerProfile", "id", "file");
            text(reference, "id");
            if (!text(reference, "file").matches("(?i)[^/\\\\:<>\"|?*\\x00-\\x1F]*\\.printer\\.json")) {
                throw invalid("printerProfile.file 须为标定文件名");
            }
        }
        choice(root, "format", "qsl-print-template");
        int version = integer(root, "version");
        if (version != 1) { throw invalid("不支持的套打模板版本"); }
        choice(root, "unit", "mm");
        text(root, "id");
        String name = InputText.required(text(root, "name"), "模板名称", 200);
        var page = object(root.get("page"), "page", "width", "height", "printRotation");
        double width = dimension(page, "width");
        double height = dimension(page, "height");
        int rotation = page.has("printRotation") ? integer(page, "printRotation") : 0;
        if (rotation != 0 && rotation != 90 && rotation != -90) { throw invalid("整页旋转须为 0、90 或 -90 度"); }

        var fields = new HashSet<String>();
        var systemKeys = new HashSet<String>();
        for (var field : array(root, "fields")) {
            object(field, "字段", "name", "type", "label", "required", "systemKey", "qthPriority");
            if (!fields.add(text(field, "name"))) { throw invalid("模板字段名称重复"); }
            choice(field, "type", "string");
            if (field.has("label")) { text(field, "label"); }
            flags(field, "required");
            PrintSystemFields.validate(field, systemKeys);
        }
        var assets = root.path("assets");
        if (!assets.isObject()) { throw invalid("assets 须为资源对象"); }
        assets.fields().forEachRemaining(entry -> {
            if (entry.getKey().isBlank()) { throw invalid("图片资源标识不能为空"); }
            image(entry.getValue());
        });
        var background = root.path("background");
        if (!background.isNull()) {
            object(background, "背景", "assetId", "x", "y", "width", "height", "opacity", "printable");
            rectangle(background);
            reference(background, assets);
            flags(background, "printable");
            if (background.has("opacity")) {
                double opacity = finite(background.get("opacity"), "opacity");
                if (opacity < 0 || opacity > 1) { throw invalid("背景透明度须在 0 至 1 之间"); }
            }
        }
        var ids = new HashSet<String>();
        for (var element : array(root, "elements")) {
            if (!ids.add(text(element, "id"))) { throw invalid("模板元素标识重复"); }
            element(element, fields, assets);
        }
        if (root.has("elementOrder")) {
            for (var id : array(root, "elementOrder")) {
                if (!ids.remove(id.textValue())) { throw invalid("元素顺序包含重复或未知标识"); }
            }
            if (!ids.isEmpty()) { throw invalid("元素顺序未包含全部元素"); }
        }
        root.put("name", name);
        return new PrintDocument(name, version, null, rotation == 0 ? width : height, rotation == 0 ? height : width,
            null, null, null, root.toString());
    }

    private static void element(JsonNode value, Set<String> fields, JsonNode assets) {
        if (value.has("name")) { text(value, "name"); }
        flags(value, "printable", "locked");
        switch (text(value, "type")) {
            case "line" -> {
                object(value, "线条", "id", "type", "name", "printable", "locked", "x1", "y1", "x2", "y2", "strokeWidth");
                coordinates(value, "x1", "y1", "x2", "y2");
                dimension(value, "strokeWidth");
            }
            case "rect" -> {
                object(value, "矩形", "id", "type", "name", "printable", "locked", "x", "y", "width", "height", "strokeWidth");
                rectangle(value);
                dimension(value, "strokeWidth");
            }
            case "image" -> {
                object(value, "图片", "id", "type", "name", "printable", "locked", "x", "y", "width", "height", "assetId", "fit");
                rectangle(value);
                reference(value, assets);
                if (value.has("fit")) { choice(value, "fit", "contain"); }
            }
            case "text" -> {
                object(value, "文本框", "id", "type", "name", "printable", "locked", "x", "y", "width", "height",
                    "font", "text", "binding", "align", "verticalAlign", "overflow");
                rectangle(value);
                if (value.has("text") == value.has("binding")) { throw invalid("请为文本框选择固定文字或字段绑定其中一项"); }
                if (value.has("text") && !value.get("text").isTextual()) { throw invalid("固定文字须为字符串"); }
                if (value.has("binding") && !fields.contains(text(value, "binding"))) { throw invalid("绑定的字段不存在"); }
                var font = object(value.get("font"), "字体", "family", "sizePt", "bold", "italic");
                text(font, "family");
                if (positive(font, "sizePt") > 1000) { throw invalid("字号超过 1000 磅"); }
                flags(font, "bold", "italic");
                if (value.has("align")) { choice(value, "align", "left", "center", "right", "distributed"); }
                if (value.has("verticalAlign")) { choice(value, "verticalAlign", "top", "center", "bottom"); }
                if (value.has("overflow")) { choice(value, "overflow", "error"); }
            }
            default -> throw invalid("模板元素类型不支持");
        }
    }

    private static void flags(JsonNode node, String... keys) {
        for (String key : keys) {
            if (node.has(key) && !node.get(key).isBoolean()) { throw invalid(key + "须为布尔值"); }
        }
    }

    private static void rectangle(JsonNode node) {
        coordinates(node, "x", "y");
        dimension(node, "width");
        dimension(node, "height");
    }

    private static double dimension(JsonNode node, String key) {
        double value = positive(node, key);
        if (value > MAX_MM) { throw invalid(key + "超过 10000 毫米"); }
        return value;
    }

    private static void coordinates(JsonNode node, String... keys) {
        for (String key : keys) {
            if (Math.abs(finite(node.path(key), key)) > MAX_MM) { throw invalid(key + "超出允许的坐标范围"); }
        }
    }

    private static void reference(JsonNode node, JsonNode assets) {
        if (!assets.has(text(node, "assetId"))) { throw invalid("模板引用的图片资源不存在"); }
    }

    private static void image(JsonNode node) {
        object(node, "图片资源", "mimeType", "encoding", "data");
        String mime = choice(node, "mimeType", "image/png", "image/jpeg");
        choice(node, "encoding", "base64");
        String data = text(node, "data");
        if (data.length() % 4 != 0) { throw invalid("图片的 Base64 编码不完整"); }
        try (var input = new MemoryCacheImageInputStream(new ByteArrayInputStream(Base64.getDecoder().decode(data)))) {
            var readers = ImageIO.getImageReaders(input);
            if (!readers.hasNext()) { throw invalid("图片内容无法识别"); }
            var reader = readers.next();
            try {
                if (!mime.equalsIgnoreCase("image/" + reader.getFormatName())) { throw invalid("图片类型不匹配"); }
                reader.setInput(input, true, true);
                int width = reader.getWidth(0), height = reader.getHeight(0);
                if (width <= 0 || height <= 0 || (long) width * height > MAX_PIXELS) {
                    throw invalid("单张图片的总像素须在 1 至 " + MAX_PIXELS + " 之间");
                }
                reader.read(0);
            } finally {
                reader.dispose();
            }
        } catch (IOException | IllegalArgumentException error) {
            throw invalid("模板图片须为可解码的 Base64 格式 PNG 或 JPEG");
        }
    }
}
