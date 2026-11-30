package com.bi1kbu.qsl.qso;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.bi1kbu.qsl.api.ApiModels;
import com.bi1kbu.qsl.api.RequestIdentity;
import com.bi1kbu.qsl.callsign.ActivityService;
import com.bi1kbu.qsl.security.AccessControl.Actor;
import com.bi1kbu.qsl.spi.QsoTagProvider;
import java.time.Duration;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Supplier;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;
import org.springframework.data.domain.Sort;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import run.halo.app.extension.ReactiveExtensionClient;
import run.halo.app.plugin.extensionpoint.ExtensionGetter;
import tools.jackson.databind.json.JsonMapper;

class QsoRecordTagsTest {
    private final ActivityService activities = mock(ActivityService.class);
    private final ExtensionGetter extensions = mock(ExtensionGetter.class);
    private final ReactiveExtensionClient client = mock(ReactiveExtensionClient.class);
    private final QsoService qsos = mock(QsoService.class);
    private final QsoRecordTags tags = new QsoRecordTags(activities, extensions, qsos, client);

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

    @Test
    void filtersBothSourcesAcrossBatchesBeforeCountingOrPaging() {
        var actor = new Actor("alice", false, true, true);
        when(qsos.readRecords(eq(actor), eq("scope-a"), eq(false), any())).thenAnswer(call ->
            call.<Supplier<Mono<ApiModels.Qsos>>>getArgument(3).get());
        when(activities.tagsForInstance("scope-a")).thenReturn(Mono.just(Map.of("activity-a", List.of("会员"))));
        var provider = new QsoTagProvider() {
            @Override public String source() { return "qsl-brac"; }
            @Override public Mono<Map<String, List<String>>> tagsFor(List<Contact> contacts) {
                assertThat(contacts).hasSizeLessThanOrEqualTo(100);
                return Mono.just(contacts.stream().anyMatch(contact -> contact.qsoId().equals("qso-101"))
                    ? Map.of("qso-101", List.of("会员", "值班台")) : Map.of());
            }
        };
        when(extensions.getEnabledExtensions(QsoTagProvider.class)).thenReturn(Flux.just(provider));
        when(client.listAll(eq(Qso.class), any(), any(Sort.class))).thenReturn(
            Flux.fromStream(() -> IntStream.rangeClosed(0, 101)
                .mapToObj(i -> row("qso-" + i, i == 0 ? "activity-a" : null))));

        var query = QsoQuery.page(2, 1).withTag(" 会员 ");
        var page = tags.list(actor, "scope-a", query, false).block(Duration.ofSeconds(3));
        assertThat(page.total()).isEqualTo(2);
        assertThat(page.items()).extracting(ApiModels.QsoView::qsoId).containsExactly("qso-101");
        assertThat(page.dynamicTags()).containsEntry("qso-101", List.of(
            new ApiModels.QsoTag("qsl-brac", "会员"), new ApiModels.QsoTag("qsl-brac", "值班台")));
        assertThat(page.activityTags()).isEmpty();
    }

    @Test
    void cannotReturnAnApparentlyCompleteFilterResultWhenADynamicSourceFails() {
        when(activities.tagsForInstance("scope-a")).thenReturn(Mono.just(Map.of("activity-a", List.of("会员"))));
        var provider = mock(QsoTagProvider.class);
        when(provider.source()).thenReturn("qsl-brac");
        when(provider.tagsFor(any())).thenReturn(Mono.error(new IllegalStateException("unavailable")));
        when(extensions.getEnabledExtensions(QsoTagProvider.class)).thenReturn(Flux.just(provider));
        when(client.listAll(eq(Qso.class), any(), any(Sort.class))).thenReturn(Flux.just(row("qso-a", "activity-a")));

        assertThatThrownBy(() -> tags.matching("scope-a", QsoQuery.page(1, 20).withTag("会员"), false)
            .collectList().block(Duration.ofSeconds(3)))
            .isInstanceOfSatisfying(ResponseStatusException.class,
                error -> assertThat(error.getStatusCode().value()).isEqualTo(503));
    }

    private static Qso row(String id, String activityId) {
        var qso = new Qso();
        qso.setMetadata(RequestIdentity.metadata(id));
        qso.getMetadata().setVersion(1L);
        var fields = new QsoFields(LocalDate.of(2026, 10, 31), "16:05", "BI1KBU", "BA1AA",
            "SSB", "20m", null, null, null, null, null, null, "BA1AA", null, null, null, null,
            null, null, null, null);
        qso.setSpec(new Qso.Spec("scope-a", activityId, fields, "alice", null, "alice", null));
        return qso;
    }

    private static ApiModels.QsoView view(String id, String subject, String date, String time) {
        return new ApiModels.QsoView(id, "scope-a", "activity-a", date, time, "BI1KBU", "BA1AA/P",
            "SSB", "20m", null, null, null, null, null, null, "alice", null, 1L, "alice", null,
            false, subject, null, null, null, null, null, null, null, null, false, List.of(),
            null, null, false, false, false, null, null);
    }
}
