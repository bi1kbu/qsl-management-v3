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
import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.time.format.DateTimeParseException;

/** qsl-print-printer-profile 的共享副本。每个保留的对象都限制字段，避免携带原机身份和备注。 */
final class PrintCalibrationParser {
    static final int MAX_VERIFICATION_SHEETS = 10;
    private static final double EPSILON = 1e-8;

    private PrintCalibrationParser() { }

    static PrintDocument parse(JsonNode content, String printerModel) {
        int version = integer(content, "version");
        if (version == 3) {
            throw invalid("v3 派生标定仅限本机使用，分享前请完整重标为 v1 或 v2");
        }
        if (version != 1 && version != 2) { throw invalid("不支持的打印标定版本"); }
        var root = object(content, "标定", "format", "version", "backend", "printerModel", "media",
            "driverSnapshot", "calibration", "printer", "name", "id");
        String format = choice(root, "format", "qsl-print-printer-profile");
        String backend = choice(root, "backend", "qt-native");
        String model = model(root, printerModel);
        var media = object(root.get("media"), "media", "widthMm", "heightMm", "orientation", "paperSource",
            "feedMode", "insertionNote");
        double width = positive(media, "widthMm");
        double height = positive(media, "heightMm");
        String orientation = choice(media, "orientation", "portrait", "landscape");
        String source = choice(media, "paperSource", "driver-default", "FormSource", "Auto", "Manual", "Envelope",
            "EnvelopeManual", "Tractor", "Cassette", "Upper", "Lower", "Middle", "LargeCapacity");
        String feed = choice(media, "feedMode", "manual-single");

        var snapshot = object(root.get("driverSnapshot"), "driverSnapshot", "dpiX", "dpiY", "reportedOriginMm",
            "printableCommandRectMm", "effectivePaperSource", "source");
        positive(snapshot, "dpiX");
        positive(snapshot, "dpiY");
        if (snapshot.hasNonNull("reportedOriginMm")) { xy(snapshot.get("reportedOriginMm"), "reportedOriginMm"); }
        var command = snapshot.path("printableCommandRectMm");
        if (!command.isNull()) { rectangle(command, width, height); }
        if (snapshot.has("source")) {
            choice(snapshot, "source", "qt-minimum-margins+win32-dc", "qt-minimum-margins", "win32-dc", "unknown");
        }
        if (snapshot.has("effectivePaperSource")) {
            String effective = text(snapshot, "effectivePaperSource");
            if (effective.matches("0|[1-9][0-9]{0,4}")) {
                if (Integer.parseInt(effective) > 65535) { throw invalid("驱动纸源编号不能超过 65535"); }
            } else {
                choice(snapshot, "effectivePaperSource", "OnlyOne", "Upper", "Lower", "Middle", "Manual", "Envelope",
                    "EnvelopeManual", "Auto", "Tractor", "SmallFormat", "LargeFormat", "LargeCapacity", "Cassette",
                    "FormSource", "CustomSource", "LastPaperSource", "MaxPageSource");
            }
        }

        var calibration = object(root.get("calibration"), "calibration", "model", "safetyInsetMm", "scaleY",
            "correctionMm", "measuredPaperRectMm", "measurements", "validatedAt", "verification");
        choice(calibration, "model", version == 1 ? "translation" : "translation-scale-y");
        if (version == 1 && calibration.has("scaleY")) { throw invalid("版本 1 标定不支持纵向比例"); }
        double scale = version == 2 ? positive(calibration, "scaleY") : 1.0;
        double inset = finite(calibration.path("safetyInsetMm"), "safetyInsetMm");
        if (inset < 0) { throw invalid("安全边距不能为负数"); }
        var shift = calibration.path("correctionMm");
        xy(shift, "correctionMm");
        var measured = calibration.path("measuredPaperRectMm");
        rectangle(measured, width, height);
        usableRange(measured, command, inset, shift, scale);
        try {
            OffsetDateTime.parse(text(calibration, "validatedAt"));
        } catch (DateTimeParseException error) {
            throw invalid("请提供带时区的标定验证时间");
        }
        if (calibration.has("measurements")) { measurements(array(calibration, "measurements")); }
        if (calibration.has("verification")) { verification(calibration.get("verification")); }

        var shared = root.objectNode().put("format", format).put("version", version)
            .put("backend", backend).put("printerModel", model);
        var paper = shared.putObject("media");
        paper.put("widthMm", width).put("heightMm", height).put("orientation", orientation)
            .put("paperSource", source).put("feedMode", feed);
        shared.set("driverSnapshot", snapshot);
        shared.set("calibration", calibration);
        String name = model + " " + size(width) + " × " + size(height) + " mm";
        return new PrintDocument(name, version, model, width, height, orientation, source, feed, shared.toString());
    }

    private static String model(JsonNode root, String override) {
        String model = InputText.optional(override, "打印机型号", 200);
        if (model == null && root.hasNonNull("printerModel")) {
            if (!root.get("printerModel").isTextual()) { throw invalid("打印机型号须为文字"); }
            model = InputText.optional(root.get("printerModel").textValue(), "打印机型号", 200);
        }
        if (model == null) {
            model = InputText.required(root.path("printer").path("driverName").textValue(), "打印机型号", 200);
        }
        if (model.codePoints().anyMatch(Character::isISOControl) || model.contains("\u2028") || model.contains("\u2029")) {
            throw invalid("打印机型号须为单行文字");
        }
        return model;
    }

    private static String size(double mm) {
        return BigDecimal.valueOf(mm).stripTrailingZeros().toPlainString();
    }

    private static void xy(JsonNode value, String key) {
        object(value, key, "x", "y");
        finite(value.path("x"), "x");
        finite(value.path("y"), "y");
    }

    private static void rectangle(JsonNode rect, double width, double height) {
        object(rect, "可打印范围", "x", "y", "width", "height");
        double x = finite(rect.path("x"), "x");
        double y = finite(rect.path("y"), "y");
        if (x < 0 || y < 0 || x + positive(rect, "width") > width + 1e-4
            || y + positive(rect, "height") > height + 1e-4) {
            throw invalid("可打印范围超出标定纸张");
        }
    }

    // 将驱动范围反算到纸面，与实测范围相交，再按四边扣除安全边距。
    private static void usableRange(JsonNode measured, JsonNode command, double inset, JsonNode shift, double scale) {
        for (String axis : new String[]{"x", "y"}) {
            String size = axis.equals("x") ? "width" : "height";
            double start = measured.get(axis).doubleValue();
            double end = start + measured.get(size).doubleValue();
            if (!command.isNull()) {
                double factor = axis.equals("x") ? 1 : scale;
                double origin = command.get(axis).doubleValue() - shift.get(axis).doubleValue();
                start = Math.max(start, origin / factor);
                end = Math.min(end, (origin + command.get(size).doubleValue()) / factor);
            }
            if (end - start <= 2 * inset) { throw invalid("标定没有有效的安全打印范围"); }
        }
    }

    private static void measurements(JsonNode rows) {
        if (rows.size() != 3) { throw invalid("初测须包含三个标记点"); }
        for (var row : rows) {
            object(row, "初测点", "commandMm", "actualMm");
            point(row, "commandMm");
            point(row, "actualMm");
        }
    }

    private static JsonNode point(JsonNode row, String key) {
        var point = array(row, key);
        if (point.size() != 2) { throw invalid(key + "须包含两个坐标"); }
        for (var value : point) { finite(value, key); }
        return point;
    }

    private static void verification(JsonNode verification) {
        object(verification, "复测", "toleranceMm", "sheets");
        double tolerance = positive(verification, "toleranceMm");
        if (tolerance < 0.1 || tolerance > 3) { throw invalid("复测容差须在 0.1 至 3 毫米之间"); }
        var sheets = array(verification, "sheets");
        if (sheets.isEmpty() || sheets.size() > MAX_VERIFICATION_SHEETS) {
            throw invalid("标定须包含 1 至 " + MAX_VERIFICATION_SHEETS + " 张复测页");
        }
        double[][] min = new double[3][2];
        double[][] max = new double[3][2];
        for (int page = 0; page < sheets.size(); page++) {
            var sheet = sheets.get(page);
            if (!sheet.isArray() || sheet.size() != 3) { throw invalid("每张复测页须包含三个标记点"); }
            for (int i = 0; i < 3; i++) {
                var row = object(sheet.get(i), "复测点", "targetMm", "actualMm", "residualMm");
                var target = point(row, "targetMm");
                var actual = point(row, "actualMm");
                var residual = point(row, "residualMm");
                for (int axis = 0; axis < 2; axis++) {
                    double reading = actual.get(axis).doubleValue();
                    double delta = reading - target.get(axis).doubleValue();
                    if (Math.abs(delta - residual.get(axis).doubleValue()) > EPSILON
                        || Math.abs(delta) > tolerance + EPSILON) {
                        throw invalid("第 " + (page + 1) + " 张复测页偏差不一致或超出允许误差");
                    }
                    min[i][axis] = page == 0 ? reading : Math.min(min[i][axis], reading);
                    max[i][axis] = page == 0 ? reading : Math.max(max[i][axis], reading);
                    if (max[i][axis] - min[i][axis] > tolerance + EPSILON) {
                        throw invalid("复测标记点 " + (i + 1) + " 的进纸波动超出允许误差");
                    }
                }
            }
        }
    }
}
