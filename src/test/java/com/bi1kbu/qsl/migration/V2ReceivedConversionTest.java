package com.bi1kbu.qsl.migration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.bi1kbu.qsl.received.ReceivedFields;
import com.bi1kbu.qsl.received.ReceivedItem;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import run.halo.app.extension.Scheme;
import run.halo.app.extension.Unstructured;
import run.halo.app.infra.utils.JsonUtils;

@SuppressWarnings({"removal", "deprecation"})
class V2ReceivedConversionTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String NAME = "R0282-20261001";
    private static final V2ReceivedConversion.Target TARGET = new V2ReceivedConversion.Target("received-target", "instance");
    private static final V2ReceiptNumbering.Entry NUMBER = V2ReceiptNumbering.plan(List.of(NAME), 282L).entries().getFirst();

    @Test
    void preservesOriginalNoteAndSeparateOriginWithoutCreatingCardRelationsOrInferringReceiptTime() {
        var source = source(Map.of("cardType", "EYEBALL", "callSign", " bg0tst/p ",
            "businessType", "OFFLINE_EYEBALL", "receivedDate", "2026-10-03",
            "receivedAt", "2026/10/10 13:00", "offlineActivityName", "a、b",
            "remarks", " 原备注\n第二行 ", "matchReason", "人工核对了原卡",
            "outboundCardNames", "card-a,card-b"));
        source.getData().put("metadata", Map.of("name", NAME, "creationTimestamp", "2026-10-12T01:02:03Z"));
        var before = JSON.valueToTree(source.getData());
        var item = V2ReceivedConversion.convert(source, TARGET, NUMBER, Map.of("a", "交流会", "b", "日常交换"));
        assertThat(item.getSpec().sequence()).isEqualTo(282);
        assertThat(ReceivedItem.number(item.getSpec().sequence())).isEqualTo("R-000282");
        assertThat(item.getSpec().fields()).isEqualTo(new ReceivedFields(ReceivedItem.Kind.EYEBALL,
            "BG0TST/P", "2026-10-03", null, " 原备注\n第二行 \n线下活动：交流会、日常交换\n原关联说明：人工核对了原卡",
            "OFFLINE_EYEBALL"));
        assertThat(item.getSpec().createdBy()).isNull();
        assertThat(item.getSpec().createdAt()).isEqualTo(Instant.parse("2026-10-12T01:02:03Z"));
        assertThat(item.getSpec().updatedAt()).isNull();
        assertThat(item.getMetadata().getName()).isEqualTo("received-target");
        assertThat(item.getMetadata().getCreationTimestamp()).isNull();
        assertThat(item.getPendingAudit()).isNull();
        assertThat(item.getImages()).isEmpty();
        assertThat(item.getImageHistory()).isEmpty();
        com.fasterxml.jackson.databind.JsonNode after = JSON.valueToTree(source.getData());
        assertThat(after).isEqualTo(before);
        assertThat(JsonUtils.jsonToObject(JsonUtils.objectToJson(item), ReceivedItem.class).getSpec()).isEqualTo(item.getSpec());
    }

    @Test
    void missingDateAndCallStayNullEvenWhenOldNumberAndReceivedAtContainDates() {
        var item = V2ReceivedConversion.convert(source(Map.of("cardType", "QSO", "receivedAt", "2026-10-02 12:00")),
            TARGET, NUMBER, Map.of());
        assertThat(item.getSpec().fields().kind()).isEqualTo(ReceivedItem.Kind.QSL);
        assertThat(item.getSpec().fields().call()).isNull();
        assertThat(item.getSpec().fields().receivedDate()).isNull();
        assertThat(item.getSpec().fields().source()).isNull();
        assertThat(item.getSpec().createdAt()).isNull();
        var stored = JsonUtils.mapper().valueToTree(item);
        assertThat(stored.at("/spec/fields/receivedDate").isNull()).isTrue();
        var schema = Scheme.buildFromType(ReceivedItem.class).openApiSchema();
        assertThat(item.getPaperMailEvent()).isNull();
        assertThat(schema.findValues("receivedDate")).isNotEmpty().allSatisfy(property ->
            assertThat(property.path("nullable").asBoolean()).isTrue());
        assertThatThrownBy(() -> ReceivedFields.validate(item.getSpec().fields()))
            .isInstanceOf(org.springframework.web.server.ResponseStatusException.class);
    }

    @ParameterizedTest
    @CsvSource({"QSO,QSO,QSL", "EYEBALL,ONLINE_EYEBALL,EYEBALL", "EYEBALL,OFFLINE_EYEBALL,EYEBALL",
        "EYEBALL,QSO,EYEBALL"})
    void preservesPhysicalTypeAndOriginAsSeparateFacts(String kind, String origin, ReceivedItem.Kind expected) {
        var item = V2ReceivedConversion.convert(source(Map.of("cardType", kind, "businessType", origin)), TARGET, NUMBER, Map.of());
        assertThat(item.getSpec().fields().kind()).isEqualTo(expected);
        assertThat(item.getSpec().fields().source()).isEqualTo(origin);
    }

    @ParameterizedTest
    @CsvSource({"cardType,SWL,UNSUPPORTED_TYPE", "businessType,MAIL,UNSUPPORTED_SOURCE",
        "receivedDate,2026-02-30,INVALID_DATE"})
    void unresolvedFactsAreExplicitAndDiagnosticsDoNotExposeSourceText(String field, String value, String code) {
        var fields = new LinkedHashMap<String, Object>();
        fields.put("cardType", "QSO"); fields.put(field, value);
        assertThatThrownBy(() -> V2ReceivedConversion.convert(source(fields), TARGET, NUMBER, Map.of()))
            .isInstanceOfSatisfying(V2ReceivedConversion.InvalidConversion.class, error -> {
                assertThat(error.code()).isEqualTo(code);
                assertThat(error.path()).isEqualTo("/spec/" + field);
                assertThat(error.getMessage()).doesNotContain(value);
            });
    }

    @Test
    void preservesUnresolvedActivityTextWithoutGuessingAnActivity() {
        String activity = "  原活动文字\n第二行  ";
        var source = source(Map.of("cardType", "EYEBALL", "offlineActivityName", activity,
            "remarks", " 原备注 ", "matchReason", "原卡关联说明"));
        var before = JSON.valueToTree(source.getData());

        var item = V2ReceivedConversion.convert(source, TARGET, NUMBER, Map.of());

        assertThat(item.getSpec().fields().note()).isEqualTo(
            " 原备注 \n原活动信息：" + activity + "\n原关联说明：原卡关联说明");
        assertThat(JSON.valueToTree(source.getData()).equals(before)).isTrue();
    }

    @Test
    void preservesOrderAndEveryUnresolvedEntryAlongsideResolvedActivityNames() {
        var item = V2ReceivedConversion.convert(source(Map.of("cardType", "EYEBALL",
            "offlineActivityName", " a 、b、 原来的活动  、 c 、无名称活动、  、")),
            TARGET, NUMBER, Map.of("a", "交流会", "b", "日常交换", "c", "第三场活动", "无名称活动", "  "));

        assertThat(item.getSpec().fields().note()).isEqualTo("线下活动：交流会、日常交换"
            + "\n原活动信息： 原来的活动  \n线下活动：第三场活动"
            + "\n原活动信息：无名称活动\n原活动信息：  \n原活动信息：");
    }

    @Test
    void acceptsTheFullNoteLimitWithUnresolvedActivityText() {
        String activity = " 原活动 ";
        String context = "\n原活动信息：" + activity;
        String original = "备".repeat(2000 - context.length());

        var item = V2ReceivedConversion.convert(source(Map.of("cardType", "QSO",
            "remarks", original, "offlineActivityName", activity)), TARGET, NUMBER, Map.of());

        assertThat(item.getSpec().fields().note()).isEqualTo(original + context).hasSize(2000);
    }

    @Test
    void refusesOneCharacterOverTheNoteLimitWithoutTruncatingUnresolvedActivityText() {
        String activity = " 原活动 ";
        String context = "\n原活动信息：" + activity;
        String original = "备".repeat(2001 - context.length());

        assertThatThrownBy(() -> V2ReceivedConversion.convert(source(Map.of("cardType", "QSO",
            "remarks", original, "offlineActivityName", activity)), TARGET, NUMBER, Map.of()))
            .isInstanceOfSatisfying(V2ReceivedConversion.InvalidConversion.class, error -> {
                assertThat(error.code()).isEqualTo("COMBINED_NOTE_TOO_LONG");
                assertThat(error.path()).isEqualTo("/spec/remarks");
                assertThat(error.getMessage()).doesNotContain(activity, original);
            });
    }

    @Test
    void refusesWrongNumberPlanRatherThanRenumberingOrOverwritingIdentity() {
        assertThatThrownBy(() -> V2ReceivedConversion.convert(source(Map.of("cardType", "QSO")), TARGET,
            new V2ReceiptNumbering.Entry(NAME, 283, "R-000283"), Map.of()))
            .isInstanceOfSatisfying(V2ReceivedConversion.InvalidConversion.class,
                error -> assertThat(error.code()).isEqualTo("NUMBER_PLAN_MISMATCH"));
    }

    @Test
    void doesNotTruncateNotesWhenAddingHistoricalContext() {
        assertThatThrownBy(() -> V2ReceivedConversion.convert(source(Map.of("cardType", "QSO",
            "remarks", "x".repeat(2000), "matchReason", "more")), TARGET, NUMBER, Map.of()))
            .isInstanceOfSatisfying(V2ReceivedConversion.InvalidConversion.class,
                error -> assertThat(error.code()).isEqualTo("COMBINED_NOTE_TOO_LONG"));
    }

    private static Unstructured source(Map<String, ?> spec) {
        var data = new LinkedHashMap<String, Object>();
        data.put("apiVersion", V2SourceCatalog.GROUP + "/" + V2SourceCatalog.VERSION);
        data.put("kind", "ReceiveRecord");
        data.put("metadata", new LinkedHashMap<>(Map.of("name", NAME)));
        data.put("spec", new LinkedHashMap<>(spec));
        return new Unstructured(data);
    }
}
