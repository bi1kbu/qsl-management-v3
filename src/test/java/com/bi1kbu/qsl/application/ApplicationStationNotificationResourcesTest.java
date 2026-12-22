package com.bi1kbu.qsl.application;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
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

class ApplicationStationNotificationResourcesTest {
    @Test
    void reasonAndTemplateAreIsolatedFromApplicantNotificationsAndContainOnlyStationFacts() throws Exception {
        var resources = resources();
        assertThat(resources).hasSize(2);
        var reason = resources.getFirst();
        assertThat(reason.get("kind")).isEqualTo("ReasonType");
        assertThat(map(reason, "metadata").get("name")).isEqualTo(ApplicationStationMailGateway.REASON_TYPE)
            .isNotEqualTo(ApplicationMailGateway.REASON_TYPE);
        var properties = (List<?>) map(reason, "spec").get("properties");
        assertThat(properties.stream().map(value -> (String) ((Map<?, ?>) value).get("name")).toList())
            .containsExactlyInAnyOrder("stationCallsign", "recipientCallsign", "applicationType", "approvedAt", "reviewUrl");
        var template = resources.getLast();
        assertThat(template.get("kind")).isEqualTo("NotificationTemplate");
        assertThat(map(map(template, "spec"), "reasonSelector").get("reasonType"))
            .isEqualTo(ApplicationStationMailGateway.REASON_TYPE);
    }

    @ParameterizedTest
    @EnumSource(ApplicationMailGateway.ApplicationType.class)
    void fixedTemplateEscapesCallsignsAndExcludesApplicantPrivateFields(ApplicationMailGateway.ApplicationType type) throws Exception {
        var template = map(map(resources().getLast(), "spec"), "template");
        var values = Map.<String, Object>of("stationCallsign", "BI1KBU<script>alert(1)</script>",
            "recipientCallsign", "BG1ABC/QRP", "applicationType", type.text(), "approvedAt", "2026-12-07T10:00:00Z",
            "reviewUrl", "https://radio.example/console/qsl-cards/applications/app?callsignId=scope&x=y",
            "progressUrl", "PRIVATE_PROGRESS_TOKEN", "correctionUrl", "PRIVATE_CORRECTION_TOKEN",
            "addressLine1", "PRIVATE_REGION", "addressLine2", "PRIVATE_ADDRESS", "message", "PRIVATE_MESSAGE");
        var engine = new SpringTemplateEngine();
        engine.setTemplateResolver(new StringTemplateResolver());
        var context = new Context(Locale.SIMPLIFIED_CHINESE, values);
        String html = engine.process((String) template.get("htmlBody"), context);
        var parsed = Jsoup.parse(html);
        assertThat(parsed.select("script")).isEmpty();
        assertThat(parsed.select("a").eachAttr("href")).containsExactly((String) values.get("reviewUrl"));
        assertThat(parsed.select("dd").eachText()).containsExactly((String) values.get("stationCallsign"),
            "BG1ABC/QRP", type.text(), "2026-12-07T10:00:00Z");
        assertThat(html).contains("&lt;script&gt;", "仍需工作人员在后台确认建卡").doesNotContain("PRIVATE_", "null");
        assertThat(engine.process((String) template.get("rawBody"), context))
            .contains(type.text(), "仍需工作人员在后台确认建卡", (String) values.get("reviewUrl"))
            .doesNotContain("PRIVATE_", "null");
        assertThat(engine.process((String) template.get("title"), context)).isEqualTo(type.text() + "：已自动批准");
    }

    private static List<Map<?, ?>> resources() throws Exception {
        try (var input = ApplicationStationNotificationResourcesTest.class.getResourceAsStream(
            "/extensions/qsl-application-station-notification.yaml")) {
            assertThat(input).isNotNull();
            var documents = new ArrayList<Map<?, ?>>();
            new Yaml().loadAll(new InputStreamReader(input, StandardCharsets.UTF_8)).forEach(value -> documents.add((Map<?, ?>) value));
            return documents;
        }
    }

    private static Map<?, ?> map(Map<?, ?> parent, String key) { return (Map<?, ?>) parent.get(key); }
}
