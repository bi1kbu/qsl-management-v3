package com.bi1kbu.qsl.qso;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.bi1kbu.qsl.api.ApiModels;
import com.bi1kbu.qsl.callsign.ActivityService;
import com.bi1kbu.qsl.spi.QsoTagProvider;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import run.halo.app.plugin.extensionpoint.ExtensionGetter;
import tools.jackson.databind.json.JsonMapper;

class QsoRecordTagsTest {
    private final ActivityService activities = mock(ActivityService.class);
    private final ExtensionGetter extensions = mock(ExtensionGetter.class);
    private final QsoRecordTags tags = new QsoRecordTags(activities, extensions);

    @Test
    void sendsOneBatchWithCurrentUtcValuesAndLeavesActivityTagsInPlaceOnProviderStop() {
        var first = view("qso-a", "BA1AA", "2026-10-31", "16:05");
        var second = view("qso-b", null, null, null);
        var page = new ApiModels.Qsos(List.of(first, second), 1, 20, 2, Map.of("activity-a", List.of("台网")));
        var provider = new QsoTagProvider() {
            @Override public String source() { return "qsl-brac"; }
            @Override public Mono<Map<String, List<String>>> tagsFor(List<Contact> contacts) {
                assertThat(contacts).containsExactly(new Contact("qso-a", "BA1AA", "2026-10-31", "16:05"),
                    new Contact("qso-b", null, null, null));
                return Mono.just(Map.of("qso-a", List.of("会员")));
            }
        };
        when(extensions.getEnabledExtensions(QsoTagProvider.class)).thenReturn(Flux.just(provider)).thenReturn(Flux.empty());

        var active = tags.forPage(page).block(Duration.ofSeconds(3));
        assertThat(active.activityTags()).isEqualTo(page.activityTags());
        assertThat(active.dynamicTags()).isEqualTo(Map.of("qso-a", List.of(new ApiModels.QsoTag("qsl-brac", "会员"))));
        assertThat(active.unavailableTagSources()).isEmpty();
        assertThat(tags.forPage(page).block(Duration.ofSeconds(3))).isEqualTo(page);
    }

    @Test
    void detailKeepsTheFlatQsoResponseAndReportsProviderFailureIndependently() {
        var qso = view("qso-a", "BA1AA", "2026-10-31", null);
        var failed = mock(QsoTagProvider.class);
        var working = mock(QsoTagProvider.class);
        var inputs = List.of(new QsoTagProvider.Contact("qso-a", "BA1AA", "2026-10-31", null));
        when(failed.source()).thenReturn("qsl-brac");
        when(failed.tagsFor(inputs)).thenReturn(Mono.just(Map.of("another-qso", List.of("会员"))));
        when(working.source()).thenReturn("other-plugin");
        when(working.tagsFor(inputs)).thenReturn(Mono.just(Map.of("qso-a", List.of("值班台"))));
        when(extensions.getEnabledExtensions(QsoTagProvider.class)).thenReturn(Flux.just(failed, working));
        when(activities.tagsForActivities("scope-a", Set.of("activity-a")))
            .thenReturn(Mono.just(Map.of("activity-a", List.of("台网"))));

        var detail = tags.forRecord(qso).block(Duration.ofSeconds(3));
        var json = JsonMapper.builder().build().valueToTree(detail);
        assertThat(json.path("qsoId").asText()).isEqualTo("qso-a");
        assertThat(json.path("timeOn").isNull()).isTrue();
        assertThat(json.path("activityTags").path(0).asText()).isEqualTo("台网");
        assertThat(json.path("dynamicTags").path(0).path("label").asText()).isEqualTo("值班台");
        assertThat(json.path("unavailableTagSources").path(0).asText()).isEqualTo("qsl-brac");
    }

    @Test
    void emptyPageDoesNotInvokeExtensionDiscovery() {
        var page = new ApiModels.Qsos(List.of(), 2, 20, 1);
        assertThat(tags.forPage(page).block(Duration.ofSeconds(3))).isEqualTo(page);
        verifyNoInteractions(extensions);
    }

    private static ApiModels.QsoView view(String id, String subject, String date, String time) {
        return new ApiModels.QsoView(id, "scope-a", "activity-a", date, time, "BI1KBU", "BA1AA/P",
            "SSB", "20m", null, null, null, null, null, null, "alice", null, 1L, "alice", null,
            false, subject, null, null, null, null, null, null, null, null, false, List.of(),
            null, null, false, false, false, null, null);
    }
}
