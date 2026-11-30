package com.bi1kbu.qsl.api;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

import com.bi1kbu.qsl.reference.EquipmentService;
import com.bi1kbu.qsl.reference.EquipmentCatalogFile;
import com.bi1kbu.qsl.reference.EquipmentModel;
import com.bi1kbu.qsl.reference.ProfileContactFollowUps;
import com.bi1kbu.qsl.reference.ReferenceModels;
import com.bi1kbu.qsl.reference.ReferenceService;
import com.bi1kbu.qsl.reference.SharedProfileService;
import com.bi1kbu.qsl.security.AccessControl;
import com.bi1kbu.qsl.security.SelfProfileAccounts;
import java.util.List;
import java.time.Instant;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.data.domain.Sort;
import org.springframework.http.MediaType;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.test.json.JsonCompareMode;
import org.springframework.test.web.reactive.server.WebTestClient;
import reactor.core.publisher.Mono;

class ReferenceEndpointTest {
    private final AccessControl access = mock(AccessControl.class);
    private final SelfProfileAccounts accounts = mock(SelfProfileAccounts.class);
    private final EquipmentService equipment = mock(EquipmentService.class);
    private final SharedProfileService profiles = mock(SharedProfileService.class);
    private final ProfileContactFollowUps followUps = mock(ProfileContactFollowUps.class);
    private final ReferenceService references = mock(ReferenceService.class);
    private final AccessControl.Actor actor = new AccessControl.Actor("operator", false, false, true);
    private WebTestClient http;

    @BeforeEach
    void setUp() {
        when(access.currentActor()).thenReturn(Mono.just(actor));
        http = WebTestClient.bindToRouterFunction(new ReferenceEndpoint(access, equipment, profiles, references, followUps, accounts)
            .endpoint()).build();
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "/shared-profiles?page=0", "/shared-profiles?page=1.5", "/shared-profiles?size=101",
        "/shared-profiles?size=0", "/shared-profiles?deleted=wrong", "/shared-profiles/contact-follow-ups?size=101",
        "/shared-profiles?order=wrong",
        "/equipment-models?category=UNKNOWN", "/equipment-models?deleted=1",
        "/equipment-proposals?status=UNKNOWN", "/shared-profiles/contact-follow-ups?status=UNKNOWN", "/reference-suggestions?field=UNKNOWN",
        "/reference-suggestions?scope=private"
    })
    void rejectsInvalidQueryAtHttpBoundary(String path) {
        http.get().uri(path).exchange().expectStatus().isBadRequest()
            .expectHeader().valueEquals("Cache-Control", "no-store")
            .expectBody().jsonPath("status").isEqualTo(400);
        verifyNoInteractions(equipment, profiles, references, followUps);
    }

    @Test
    void acceptsBoundedListAndEmptyCategoryFilter() {
        when(equipment.list(eq(actor), any(), eq(null), eq(false), eq(1), eq(100), eq(null)))
            .thenReturn(Mono.just(new ReferenceModels.Page<>(List.of(), 1, 100, 0)));
        http.get().uri("/equipment-models?query=&category=&deleted=false&page=1&size=100")
            .exchange().expectStatus().isOk()
            .expectHeader().valueEquals("Cache-Control", "no-store")
            .expectBody().jsonPath("size").isEqualTo(100);
        verify(equipment).list(actor, "", null, false, 1, 100, null);
    }

    @Test
    void subjectSuggestionsUseTheCurrentAccountAndExposeOnlyStrings() {
        when(accounts.current()).thenReturn(Mono.just(new SelfProfileAccounts.Account("association", Instant.EPOCH)));
        when(profiles.subjectSuggestions("bi1", 8)).thenReturn(Mono.just(List.of("BI1ABC", "BI1KBU")));

        http.get().uri("/shared-profile-subject-suggestions?query=bi1")
            .exchange().expectStatus().isOk().expectHeader().valueEquals("Cache-Control", "no-store")
            .expectBody().json("{\"items\":[\"BI1ABC\",\"BI1KBU\"]}", JsonCompareMode.STRICT);
        verifyNoInteractions(access);
    }

    @Test
    void subjectSuggestionsCheckTheAccountBeforeLookingUpProfiles() {
        when(accounts.current()).thenReturn(Mono.error(new ResponseStatusException(HttpStatus.FORBIDDEN)));

        http.get().uri("/shared-profile-subject-suggestions?query=bi1")
            .exchange().expectStatus().isForbidden();
        verifyNoInteractions(access, profiles);
    }

    @Test
    void subjectSuggestionsRejectNonIntegerLimits() {
        when(accounts.current()).thenReturn(Mono.just(new SelfProfileAccounts.Account("association", Instant.EPOCH)));

        http.get().uri("/shared-profile-subject-suggestions?query=bi1&limit=1.5")
            .exchange().expectStatus().isBadRequest();
        verifyNoInteractions(access, profiles);
    }

    @Test
    void sharedProfilesCanRequestDescendingOrderOnFilteredPages() {
        when(profiles.list(actor, "BI1", true, 2, 20, Sort.Direction.DESC))
            .thenReturn(Mono.just(new ReferenceModels.Page<>(List.of(), 2, 20, 0)));
        http.get().uri("/shared-profiles?query=BI1&deleted=true&page=2&order=DESC")
            .exchange().expectStatus().isOk().expectBody().jsonPath("page").isEqualTo(2);
    }

    @Test
    void basicContactPostsTheSubjectToTheFollowUpWorkflow() {
        when(followUps.basicContact(actor, "BI1ABC")).thenReturn(Mono.just(new ReferenceModels.BasicContactResult(
            ReferenceModels.BasicContactStatus.CREATED, "profile-id", "ham@example.test")));
        http.post().uri("/shared-profile-basic-contacts").contentType(MediaType.APPLICATION_JSON)
            .bodyValue("{\"subject\":\"BI1ABC\"}").exchange().expectStatus().isOk().expectBody()
            .jsonPath("status").isEqualTo("CREATED").jsonPath("email").isEqualTo("ham@example.test");
        verifyNoInteractions(profiles);
    }

    @Test
    void operatorCanStillLoadEquipmentSuggestionsForLogEntry() {
        when(equipment.entryOptions(actor)).thenReturn(Mono.just(new EquipmentService.EntryOptions(
            List.of(new EquipmentCatalogFile.Brand("Icom", "艾可慕")),
            List.of(new EquipmentService.EntryModel(EquipmentModel.Category.RIG, "Icom", "IC-705", "便携型", List.of("705"))))));

        http.get().uri("/equipment-entry-options").exchange().expectStatus().isOk()
            .expectHeader().valueEquals("Cache-Control", "no-store").expectBody()
            .jsonPath("brands[0].chineseName").isEqualTo("艾可慕")
            .jsonPath("models[0].model").isEqualTo("IC-705");
        verify(equipment).entryOptions(actor);
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "null", "{", "{\"version\":1}"})
    void missingOrMalformedStateCannotAccidentallyRestoreProfile(String json) {
        http.post().uri("/shared-profiles/profile-id/state").contentType(MediaType.APPLICATION_JSON)
            .bodyValue(json).exchange().expectStatus().isBadRequest()
            .expectHeader().valueEquals("Cache-Control", "no-store");
        verifyNoInteractions(profiles);
    }

    @Test
    void omittedIgnoredStateCannotAccidentallyResumeProposal() {
        http.post().uri("/equipment-proposals/proposal-id/state").contentType(MediaType.APPLICATION_JSON)
            .bodyValue("{\"version\":1}").exchange().expectStatus().isBadRequest();
        verifyNoInteractions(equipment);
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void explicitBooleanStateReachesBusinessBoundary(boolean deleted) {
        var input = new ReferenceModels.State(1L, deleted);
        when(profiles.state(actor, "profile-id", input))
            .thenReturn(Mono.error(InputText.invalid("已进入业务校验")));
        http.post().uri("/shared-profiles/profile-id/state").contentType(MediaType.APPLICATION_JSON)
            .bodyValue("{\"version\":1,\"deleted\":" + deleted + "}").exchange()
            .expectStatus().isBadRequest().expectBody().jsonPath("message").isEqualTo("已进入业务校验");
        verify(profiles).state(actor, "profile-id", input);
    }

    @Test
    void exactLookupRoutePrecedesIdRouteAndPassesSubjectParameter() {
        var at = Instant.parse("2026-10-20T00:00:00Z");
        var view = new ReferenceModels.ProfileView("profile-id", 3L, "BI1ABC", null, null,
            false, List.of(), List.of(), null, "operator", at, "operator", at, false, false, true, false, null, null, null);
        when(profiles.lookup(actor, "bi1abc")).thenReturn(Mono.just(view));
        http.get().uri("/shared-profiles/lookup?subject=bi1abc").exchange()
            .expectStatus().isOk().expectHeader().valueEquals("Cache-Control", "no-store")
            .expectBody().jsonPath("id").isEqualTo("profile-id")
            .jsonPath("subject").isEqualTo("BI1ABC");
        verify(profiles).lookup(actor, "bi1abc");
        verifyNoMoreInteractions(profiles);
    }

    @ParameterizedTest
    @ValueSource(strings = {"/shared-profiles/lookup", "/shared-profiles/lookup?subject="})
    void exactLookupRequiresSubject(String path) {
        http.get().uri(path).exchange().expectStatus().isBadRequest()
            .expectHeader().valueEquals("Cache-Control", "no-store")
            .expectBody().jsonPath("message").isEqualTo("subject 不能为空");
        verifyNoInteractions(profiles);
    }

    @Test
    void lookupPermissionDenialDoesNotReadSharedProfiles() {
        when(access.currentActor()).thenReturn(Mono.error(
            new ResponseStatusException(HttpStatus.FORBIDDEN, "需要操作员权限")));
        http.get().uri("/shared-profiles/lookup?subject=BI1ABC").exchange()
            .expectStatus().isForbidden().expectHeader().valueEquals("Cache-Control", "no-store")
            .expectBody().jsonPath("status").isEqualTo(403);
        verifyNoInteractions(profiles);
    }

    @Test
    void lookupMissingProfileRemainsNotFound() {
        when(profiles.lookup(actor, "BI1ABC")).thenReturn(Mono.error(
            new ResponseStatusException(HttpStatus.NOT_FOUND, "尚无此主体的共享档案")));
        http.get().uri("/shared-profiles/lookup?subject=BI1ABC").exchange()
            .expectStatus().isNotFound().expectHeader().valueEquals("Cache-Control", "no-store")
            .expectBody().jsonPath("message").isEqualTo("尚无此主体的共享档案");
    }
}
