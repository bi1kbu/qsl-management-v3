package com.bi1kbu.qsl.migration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.ZoneId;
import java.util.LinkedHashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;
import run.halo.app.extension.Unstructured;

class V2EyeballTimePlanningTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String APPLICATION = "换卡申请审核通过后手动创建。申请编号：request-a；申请备注：原文";

    @ParameterizedTest
    @ValueSource(strings = {
        APPLICATION, "未匹配线上换卡收卡记录创建。收卡编号：R0282-20261001",
        "BH6SYX卡片广场导入", "BH6SYX卡片广场导入；状态：待处理",
        "手工文本导入导入", "手工文本导入导入；状态：已申请"
    })
    void currentServerCreationEvidenceKeepsTheExistingUtcFaceTime(String remark) {
        var source = card("ONLINE_EYEBALL", remark, "2026-11-12T00:05:59Z");
        JsonNode before = JSON.valueToTree(source.getData());
        var plan = V2EyeballTime.inspect(source, "Asia/Shanghai");
        assertThat(plan.sourceName()).isEqualTo("C0001");
        assertThat(plan.browserTimeZone()).isEqualTo("Asia/Shanghai");
        assertThat(plan.time().basis()).isEqualTo(V2EyeballTime.Basis.SERVER_UTC);
        assertThat(plan.time().utcDate()).isEqualTo("2026-11-12");
        assertThat(plan.time().utcTime()).isEqualTo("00:05");
        JsonNode after = JSON.valueToTree(source.getData());
        assertThat(after).isEqualTo(before);
    }

    @ParameterizedTest
    @CsvSource({"ONLINE_EYEBALL,普通手工录入", "EYEBALL,日常换卡", "EYEBALL,关联某次活动",
        "ONLINE_EYEBALL,换卡申请审批通过自动创建。", "ONLINE_EYEBALL,换卡申请审核通过后手动创建。申请编号："})
    void unknownAndBrowserCreatedPathsUseTheExecutorsZoneRatherThanInferringUtcFromOnlineType(String scene, String remark) {
        var plan = V2EyeballTime.inspect(card(scene, remark, "2026-11-12T00:05:59Z"), "Asia/Shanghai");
        assertThat(plan.time().basis()).isEqualTo(V2EyeballTime.Basis.BROWSER_LOCAL);
        assertThat(plan.time().sourceZone()).isEqualTo("Asia/Shanghai");
        assertThat(plan.time().utcDate()).isEqualTo("2026-11-11");
        assertThat(plan.time().utcTime()).isEqualTo("16:05");
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {"2026-11-12T00:06:00Z", "2026-11-13T00:05:00Z"})
    void anEditableCreationRemarkAloneDoesNotProveTheCurrentFaceValueIsUtc(String created) {
        var plan = V2EyeballTime.inspect(card("ONLINE_EYEBALL", APPLICATION, created), "Asia/Shanghai");
        assertThat(plan.time().basis()).isEqualTo(V2EyeballTime.Basis.BROWSER_LOCAL);
        assertThat(plan.time().utcTime()).isEqualTo("16:05");
    }

    @Test
    void aServerRemarkOnAnOfflineCardDoesNotChangeItsTimeBasis() {
        var plan = V2EyeballTime.inspect(card("EYEBALL", APPLICATION, "2026-11-12T00:05:59Z"), "Asia/Shanghai");
        assertThat(plan.time().basis()).isEqualTo(V2EyeballTime.Basis.BROWSER_LOCAL);
    }

    @ParameterizedTest
    @ValueSource(strings = {"0005-0100", "00:05-01:00"})
    void rangeStartMatchingCreationMinuteCannotIdentifyAServerGeneratedUtcTime(String time) {
        var source = card("ONLINE_EYEBALL", APPLICATION, "2026-11-12T00:05:59Z");
        spec(source).put("cardTime", time);
        JsonNode before = JSON.valueToTree(source.getData());
        var plan = V2EyeballTime.inspect(source, "Asia/Shanghai");
        assertThat(plan.time()).isEqualTo(new V2EyeballTime.Result("2026-11-12", time,
            V2EyeballTime.Basis.BROWSER_LOCAL, "Asia/Shanghai", "2026-11-11", "16:05", null));
        assertThat(JSON.<JsonNode>valueToTree(source.getData())).isEqualTo(before);
    }

    @ParameterizedTest
    @ValueSource(strings = {"0005", " 0005-0100 "})
    void replayOfSavedPreviewUsesItsOriginalBrowserZone(String time) throws Exception {
        var source = card("ONLINE_EYEBALL", "普通手工录入", null);
        spec(source).put("cardTime", time);
        var original = V2EyeballTime.inspect(source, "Asia/Shanghai");
        assertThat(original.time().problem()).isNull();
        var restored = JSON.readValue(JSON.writeValueAsBytes(original), V2EyeballTime.Plan.class);
        assertThat(restored.time().originalTime()).isEqualTo(time);
        var result = V2EyeballTime.convert(restored.time().originalDate(), restored.time().originalTime(),
            restored.time().basis(), ZoneId.of(restored.browserTimeZone()));
        assertThat(result).isEqualTo(original.time());
        assertThat(V2EyeballTime.inspect(source, "America/New_York").time().utcTime()).isNotEqualTo(result.utcTime());
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {"unknown", "Asia/NoSuchZone", "UTC+8 ", "local"})
    void rejectsMissingOrInvalidBrowserZoneInsteadOfChoosingTheServerZone(String zone) {
        assertThatThrownBy(() -> V2EyeballTime.inspect(card("EYEBALL", "", null), zone))
            .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("INVALID_BROWSER_ZONE");
    }

    @Test
    void reportsMalformedMetadataAndSourceTypeWithoutPrivateSourceContents() {
        assertThatThrownBy(() -> V2EyeballTime.inspect(card("ONLINE_EYEBALL", APPLICATION, "private-invalid-time"), "UTC"))
            .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("INVALID_CREATION_TIME")
            .hasMessageNotContaining("private-invalid-time");
        var wrongType = card("QSO", "", null);
        spec(wrongType).put("cardType", "QSO");
        assertThatThrownBy(() -> V2EyeballTime.inspect(wrongType, "UTC"))
            .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("EYEBALL_CARD_REQUIRED");
    }

    private static Unstructured card(String scene, String remark, String created) {
        var fields = new LinkedHashMap<String, Object>();
        fields.put("cardType", "EYEBALL"); fields.put("sceneType", scene);
        fields.put("cardDate", "2026-11-12"); fields.put("cardTime", "0005");
        fields.put("businessRemarks", remark);
        var metadata = new LinkedHashMap<String, Object>();
        metadata.put("name", "C0001");
        if (created != null && !created.isEmpty()) { metadata.put("creationTimestamp", created); }
        var data = new LinkedHashMap<String, Object>();
        data.put("apiVersion", V2SourceCatalog.GROUP + "/" + V2SourceCatalog.VERSION);
        data.put("kind", "CardRecord"); data.put("metadata", metadata); data.put("spec", fields);
        return new Unstructured(data);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> spec(Unstructured source) {
        return (Map<String, Object>) source.getData().get("spec");
    }
}
