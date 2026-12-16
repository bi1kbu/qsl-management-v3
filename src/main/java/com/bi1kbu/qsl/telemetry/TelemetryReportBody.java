package com.bi1kbu.qsl.telemetry;

import com.fasterxml.jackson.annotation.JsonInclude;
import tools.jackson.databind.json.JsonMapper;

// 只序列化固定的报告内容。预览、历史详情和实际发送使用相同的格式，不包含认证信息。
public final class TelemetryReportBody {
    private static final JsonMapper JSON = JsonMapper.builder()
        .changeDefaultPropertyInclusion(value -> value.withValueInclusion(JsonInclude.Include.NON_NULL))
        .build();

    private TelemetryReportBody() { }

    public static String encode(TelemetryModels.Report report) {
        return JSON.writeValueAsString(report);
    }
}
