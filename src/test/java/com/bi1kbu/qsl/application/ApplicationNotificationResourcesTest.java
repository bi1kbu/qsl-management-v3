package com.bi1kbu.qsl.application;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import org.jsoup.Jsoup;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.thymeleaf.context.Context;
import org.thymeleaf.spring6.SpringTemplateEngine;
import org.thymeleaf.templateresolver.StringTemplateResolver;
import org.yaml.snakeyaml.Yaml;

class ApplicationNotificationResourcesTest {
    @Test
    void registersOneFixedTemplateForTheGatewayReasonAndOnlyTheNoticeFields() throws Exception {
        var resources = resources();
        assertThat(resources).hasSize(2);
        var reason = resources.getFirst();
        var template = resources.getLast();
        assertThat(reason.get("apiVersion")).isEqualTo("notification.halo.run/v1alpha1");
        assertThat(reason.get("kind")).isEqualTo("ReasonType");
        assertThat(map(reason, "metadata").get("name")).isEqualTo(ApplicationMailGateway.REASON_TYPE);
        assertThat(template.get("apiVersion")).isEqualTo("notification.halo.run/v1alpha1");
        assertThat(template.get("kind")).isEqualTo("NotificationTemplate");
        var selector = map(map(template, "spec"), "reasonSelector");
        assertThat(selector.get("reasonType")).isEqualTo(ApplicationMailGateway.REASON_TYPE);
        assertThat(selector.get("language")).isEqualTo("default");
        var properties = (List<?>) map(reason, "spec").get("properties");
        assertThat(properties.stream().map(value -> (String) ((Map<?, ?>) value).get("name")).toList())
            .containsExactlyInAnyOrder("stationCallsign", "recipientCallsign",
                "applicationType", "status", "occurredAt", "progressUrl", "correctionUrl", "deadline", "instructions");
        assertThat(properties).allSatisfy(value -> {
            var property = (Map<?, ?>) value;
            assertThat(property.get("type")).isEqualTo("string");
            if (List.of("correctionUrl", "deadline", "instructions").contains(property.get("name"))) {
                assertThat(property.get("optional")).isEqualTo(Boolean.TRUE);
            } else {
                assertThat(property.get("optional")).isNotEqualTo(Boolean.TRUE);
            }
        });
    }

    @ParameterizedTest
    @EnumSource(value = ApplicationMailGateway.Status.class, names = "CORRECTION_REQUIRED", mode = EnumSource.Mode.EXCLUDE)
    void ordinaryNotificationsRenderNoCorrectionSectionNullsOrInternalIdentity(ApplicationMailGateway.Status status)
        throws Exception {
        var template = map(map(resources().getLast(), "spec"), "template");
        var attributes = attributes(status);
        var engine = engine();
        var context = new Context(Locale.SIMPLIFIED_CHINESE, attributes);

        String html = engine.process((String) template.get("htmlBody"), context);
        var document = Jsoup.parse(html);
        assertThat(document.select("script")).isEmpty();
        assertThat(document.select("dd").eachText()).containsExactly(
            "BI1KBU/P<script>alert(1)</script>", "JA1ABC/QRP", "实体QSL卡申请",
            status.text(), "2026-11-11T02:03:04Z");
        assertThat(document.select("section")).isEmpty();
        assertThat(document.select("a").eachAttr("href"))
            .containsExactly((String) attributes.get("progressUrl"));
        assertThat(html).contains("&lt;script&gt;", "one=1&amp;two=2")
            .doesNotContain("PRIVATE_ADDRESS_SENTINEL", "PRIVATE_REVIEW_REASON_SENTINEL", "PRIVATE_APPLICATION_ID",
                "申请编号", "补正截止", "补正要求", "提交本轮补正", "null");
        assertThat(engine.process((String) template.get("title"), context))
            .isEqualTo("实体QSL卡申请：" + status.text());
        assertThat(engine.process((String) template.get("rawBody"), context))
            .contains("BI1KBU/P", "JA1ABC/QRP", status.text(), "2026-11-11T02:03:04Z",
                (String) attributes.get("progressUrl"))
            .doesNotContain("PRIVATE_ADDRESS_SENTINEL", "PRIVATE_REVIEW_REASON_SENTINEL", "PRIVATE_APPLICATION_ID",
                "申请编号", "补正截止", "补正要求", "提交本轮补正", "null", "<th:block", "th:if");
    }

    @Test
    void correctionNotificationRendersItsLinkDeadlineAndEscapedRequirementsInBothBodies() throws Exception {
        var template = map(map(resources().getLast(), "spec"), "template");
        var attributes = attributes(ApplicationMailGateway.Status.CORRECTION_REQUIRED);
        String instructions = "请核对 <script>alert('private')</script>\n邮编 & 收件人";
        String correctionUrl = "https://example.test/correction?round=1&mode=edit#correction-token";
        attributes.put("correctionUrl", correctionUrl);
        attributes.put("deadline", "2026-11-18T02:03:04.123456Z");
        attributes.put("instructions", instructions);
        var engine = engine();
        var context = new Context(Locale.SIMPLIFIED_CHINESE, attributes);

        String html = engine.process((String) template.get("htmlBody"), context);
        var document = Jsoup.parse(html);

        assertThat(document.select("script")).isEmpty();
        assertThat(document.select("section")).hasSize(1);
        assertThat(document.select("section dd").getLast().wholeText()).isEqualTo(instructions);
        assertThat(document.select("section dd").getFirst().text()).isEqualTo("2026-11-18T02:03:04.123456Z");
        assertThat(document.select("a").eachAttr("href"))
            .containsExactly(correctionUrl, (String) attributes.get("progressUrl"));
        assertThat(html).contains("&lt;script&gt;", "round=1&amp;mode=edit", "邮编 &amp; 收件人")
            .doesNotContain("PRIVATE_APPLICATION_ID", "PRIVATE_ADDRESS_SENTINEL", "PRIVATE_REVIEW_REASON_SENTINEL");
        assertThat(engine.process((String) template.get("title"), context)).isEqualTo("实体QSL卡申请：需要补正");
        assertThat(engine.process((String) template.get("rawBody"), context))
            .contains(instructions, correctionUrl, "补正截止（UTC）：2026-11-18T02:03:04.123456Z", "提交本轮补正：")
            .doesNotContain("PRIVATE_APPLICATION_ID", "PRIVATE_ADDRESS_SENTINEL", "PRIVATE_REVIEW_REASON_SENTINEL",
                "null", "<th:block", "</th:block>", "th:if");
    }

    private static Map<String, Object> attributes(ApplicationMailGateway.Status status) {
        return new LinkedHashMap<>(Map.of(
            "applicationId", "PRIVATE_APPLICATION_ID",
            "stationCallsign", "BI1KBU/P<script>alert(1)</script>",
            "recipientCallsign", "JA1ABC/QRP",
            "applicationType", "实体QSL卡申请",
            "status", status.text(),
            "occurredAt", "2026-11-11T02:03:04Z",
            "progressUrl", "https://example.test/application?one=1&two=2#private-token",
            "addressLine1", "PRIVATE_ADDRESS_SENTINEL_1",
            "addressLine2", "PRIVATE_ADDRESS_SENTINEL_2",
            "reviewReason", "PRIVATE_REVIEW_REASON_SENTINEL"));
    }

    private static SpringTemplateEngine engine() {
        // Halo v2.23.2 DefaultNotificationTemplateRender uses this same resolver for all three bodies.
        var engine = new SpringTemplateEngine();
        engine.setTemplateResolver(new StringTemplateResolver());
        return engine;
    }

    private static List<Map<?, ?>> resources() throws Exception {
        try (var input = ApplicationNotificationResourcesTest.class.getResourceAsStream(
            "/extensions/qsl-application-notification.yaml")) {
            assertThat(input).isNotNull();
            var resources = new ArrayList<Map<?, ?>>();
            new Yaml().loadAll(new InputStreamReader(input, StandardCharsets.UTF_8))
                .forEach(value -> resources.add((Map<?, ?>) value));
            return resources;
        }
    }

    private static Map<?, ?> map(Map<?, ?> parent, String key) {
        return (Map<?, ?>) parent.get(key);
    }
}
