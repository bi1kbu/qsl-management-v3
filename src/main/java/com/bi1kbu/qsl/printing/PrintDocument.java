package com.bi1kbu.qsl.printing;

import static com.bi1kbu.qsl.api.InputText.invalid;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.List;

/** 从上传内容提取的检索信息和可重新下载的文档，尺寸始终按进纸方向记录。 */
public record PrintDocument(String name, int formatVersion, String printerModel, double widthMm, double heightMm,
                            String orientation, String paperSource, String feedMode, String json) {
    static PrintDocument template(JsonNode content) {
        return PrintTemplateParser.parse(content);
    }

    static PrintDocument calibration(JsonNode content, String printerModel) {
        return PrintCalibrationParser.parse(content, printerModel);
    }

    static ObjectNode object(JsonNode node, String label, String... allowed) {
        if (!(node instanceof ObjectNode value)) { throw invalid(label + "须为对象"); }
        var keys = List.of(allowed);
        value.fieldNames().forEachRemaining(key -> {
            if (!keys.contains(key)) { throw invalid(label + "包含不支持的属性"); }
        });
        return value;
    }

    static JsonNode array(JsonNode node, String key) {
        var value = node.path(key);
        if (!value.isArray()) { throw invalid(key + "须为数组"); }
        return value;
    }

    static String text(JsonNode node, String key) {
        String value = node.path(key).textValue();
        if (value == null || value.isBlank()) { throw invalid(key + "须为非空文字"); }
        return value;
    }

    static String choice(JsonNode node, String key, String... choices) {
        String value = text(node, key);
        if (!List.of(choices).contains(value)) { throw invalid(key + "取值不支持"); }
        return value;
    }

    static int integer(JsonNode node, String key) {
        var value = node.path(key);
        if (!value.isIntegralNumber() || !value.canConvertToInt()) { throw invalid(key + "须为整数"); }
        return value.intValue();
    }

    static double finite(JsonNode value, String key) {
        if (!value.isNumber() || !Double.isFinite(value.doubleValue())) { throw invalid(key + "须为有限数值"); }
        return value.doubleValue();
    }

    static double positive(JsonNode node, String key) {
        double value = finite(node.path(key), key);
        if (value <= 0) { throw invalid(key + "须大于零"); }
        return value;
    }
}
