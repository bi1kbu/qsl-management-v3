package com.bi1kbu.qsl.reference;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.bi1kbu.qsl.api.RequestIdentity;
import com.bi1kbu.qsl.security.SelfProfileAccounts;
import com.bi1kbu.qsl.security.SelfProfileAccounts.Account;
import com.bi1kbu.qsl.security.SelfProfileWriteGuard;
import java.time.Instant;
import java.util.List;
import java.util.stream.Stream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.web.reactive.server.WebTestClient;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Mono;

class SelfProfileEndpointTest {
    private static final Account ACCOUNT = new Account("registered-owner", Instant.parse("2026-11-20T01:00:00Z"));
    private final SelfProfileAccounts accounts = mock(SelfProfileAccounts.class);
    private final SelfProfileWriteGuard guard = mock(SelfProfileWriteGuard.class);
    private final ProfileClaimService claims = mock(ProfileClaimService.class);
    private final SelfProfileService profiles = mock(SelfProfileService.class);
    private final SelfProfileSettingsService settings = mock(SelfProfileSettingsService.class);
    private final WebTestClient uc = WebTestClient.bindToRouterFunction(
        new SelfProfileEndpoint(accounts, guard, claims, profiles, settings).endpoint()).build();
    private final WebTestClient console = WebTestClient.bindToRouterFunction(
        new ProfileClaimEndpoint(accounts, guard, claims, settings).endpoint()).build();

    @BeforeEach
    void authenticate() {
        when(accounts.current()).thenReturn(Mono.just(ACCOUNT));
        when(guard.check(any())).thenReturn(Mono.empty());
    }

    @ParameterizedTest
    @MethodSource("routes")
    void authenticationPrecedesBodyGuardAndBusiness(boolean backend, String method, String path) {
        when(accounts.current()).thenReturn(Mono.error(new ResponseStatusException(HttpStatus.UNAUTHORIZED, "请先登录")));
        http(backend).method(HttpMethod.valueOf(method)).uri(path).contentType(MediaType.APPLICATION_JSON).bodyValue("{")
            .exchange().expectStatus().isUnauthorized().expectHeader().valueEquals("Cache-Control", "no-store")
            .expectBody().jsonPath("status").isEqualTo(401);
        verifyNoInteractions(guard, claims, profiles, settings);
    }

    @ParameterizedTest
    @MethodSource("writeRoutes")
    void everyWriteChecksGuardBeforeParsingOrCallingBusiness(boolean backend, String method, String path) {
        when(guard.check(any())).thenReturn(Mono.error(new ResponseStatusException(HttpStatus.FORBIDDEN, "页面校验未通过")));
        http(backend).method(HttpMethod.valueOf(method)).uri(path).contentType(MediaType.APPLICATION_JSON).bodyValue("{")
            .exchange().expectStatus().isForbidden().expectHeader().valueEquals("Cache-Control", "no-store")
            .expectBody().jsonPath("message").isEqualTo("页面校验未通过");
        verify(guard).check(any()); verifyNoInteractions(claims, profiles, settings);
    }

    @ParameterizedTest
    @MethodSource("malformedCommands")
    void malformedCommandsCannotReachBusiness(boolean backend, String method, String path, String body) {
        http(backend).method(HttpMethod.valueOf(method)).uri(path).contentType(MediaType.APPLICATION_JSON).bodyValue(body)
            .exchange().expectStatus().isBadRequest().expectHeader().valueEquals("Cache-Control", "no-store")
            .expectBody().jsonPath("status").isEqualTo(400);
        verifyNoInteractions(claims, profiles, settings);
    }

    @ParameterizedTest
    @ValueSource(strings = {"{}", "{\"version\":1}", "{\"version\":1,\"deleted\":null}",
        "{\"version\":1,\"deleted\":\"false\"}", "{\"version\":1,\"deleted\":0}"})
    void missingOrNonBooleanStateCannotAccidentallyRestoreEntries(String body) {
        for (String collection : List.of("candidates", "addresses")) {
            uc.put().uri("/profiles/claim/" + collection + "/entry/state").contentType(MediaType.APPLICATION_JSON).bodyValue(body)
                .exchange().expectStatus().isBadRequest().expectHeader().valueEquals("Cache-Control", "no-store");
        }
        verifyNoInteractions(profiles);
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void explicitStateUsesPathEntryAndAuthenticatedAccount(boolean deleted) {
        var input = new ReferenceModels.State(4L, deleted); var view = profileView();
        when(profiles.candidateState(ACCOUNT, "claim", "candidate", input)).thenReturn(Mono.just(view));
        when(profiles.addressState(ACCOUNT, "claim", "address", input)).thenReturn(Mono.just(view));
        String body = "{\"version\":4,\"deleted\":" + deleted + "}";
        uc.put().uri("/profiles/claim/candidates/candidate/state?claimId=foreign").contentType(MediaType.APPLICATION_JSON).bodyValue(body)
            .exchange().expectStatus().isOk();
        uc.put().uri("/profiles/claim/addresses/address/state?username=foreign").contentType(MediaType.APPLICATION_JSON).bodyValue(body)
            .exchange().expectStatus().isOk();
        verify(profiles).candidateState(ACCOUNT, "claim", "candidate", input);
        verify(profiles).addressState(ACCOUNT, "claim", "address", input);
    }

    @Test
    void permittedEmailCandidateAndAddressFieldsReachTheirOwnBusinessActions() {
        var view = profileView();
        var email = new SelfProfileModels.Email(4L, "owner@example.test");
        var candidate = new SelfProfileModels.CandidateInput(4L, SharedProfile.Field.GRID, "OM89AA");
        var address = new SelfProfileModels.AddressInput(4L, "收件人", "中国", "北京市海淀区", "完整地址", "100000", "123456",
            "post@example.test", "寄送说明");
        when(profiles.email(ACCOUNT, "claim", email)).thenReturn(Mono.just(view));
        when(profiles.candidate(ACCOUNT, "claim", null, candidate)).thenReturn(Mono.just(view));
        when(profiles.candidate(ACCOUNT, "claim", "candidate", candidate)).thenReturn(Mono.just(view));
        when(profiles.address(ACCOUNT, "claim", null, address)).thenReturn(Mono.just(view));
        when(profiles.address(ACCOUNT, "claim", "address", address)).thenReturn(Mono.just(view));
        uc.put().uri("/profiles/claim/email?username=foreign").contentType(MediaType.APPLICATION_JSON).bodyValue(email)
            .exchange().expectStatus().isOk().expectHeader().valueEquals("Cache-Control", "no-store");
        uc.post().uri("/profiles/claim/candidates").contentType(MediaType.APPLICATION_JSON).bodyValue(candidate).exchange().expectStatus().isOk();
        uc.put().uri("/profiles/claim/candidates/candidate").contentType(MediaType.APPLICATION_JSON).bodyValue(candidate).exchange().expectStatus().isOk();
        uc.post().uri("/profiles/claim/addresses").contentType(MediaType.APPLICATION_JSON).bodyValue(address).exchange().expectStatus().isOk();
        uc.put().uri("/profiles/claim/addresses/address").contentType(MediaType.APPLICATION_JSON).bodyValue(address).exchange().expectStatus().isOk();
        verify(profiles).email(ACCOUNT, "claim", email);
        verify(profiles).candidate(ACCOUNT, "claim", null, candidate);
        verify(profiles).candidate(ACCOUNT, "claim", "candidate", candidate);
        verify(profiles).address(ACCOUNT, "claim", null, address);
        verify(profiles).address(ACCOUNT, "claim", "address", address);
    }

    @Test
    void frontProfileSerializesOnlyAllowedContactFields() {
        when(profiles.get(ACCOUNT, "claim")).thenReturn(Mono.just(profileView()));
        uc.get().uri("/profiles/claim?claimId=foreign").exchange().expectStatus().isOk()
            .expectHeader().valueEquals("Cache-Control", "no-store").expectHeader().valueEquals("X-Content-Type-Options", "nosniff")
            .expectBody().jsonPath("claimId").isEqualTo("claim").jsonPath("subject").isEqualTo("AA1AA")
            .jsonPath("email").isEqualTo("owner@example.test").jsonPath("candidates.length()").isEqualTo(1)
            .jsonPath("candidates[0].field").isEqualTo("QTH").jsonPath("candidates[0].source").doesNotExist()
            .jsonPath("candidates[0].createdBy").doesNotExist().jsonPath("addresses[0].instructions").isEqualTo("寄送说明")
            .jsonPath("addresses[0].addressLine1").isEqualTo("北京市海淀区")
            .jsonPath("addresses[0].addressLine2").isEqualTo("完整地址")
            .jsonPath("addresses[0].source").doesNotExist().jsonPath("addresses[0].verifiedAt").doesNotExist()
            .jsonPath("addresses[0].updatedBy").doesNotExist().jsonPath("note").doesNotExist()
            .jsonPath("createdBy").doesNotExist().jsonPath("updatedBy").doesNotExist().jsonPath("profileId").doesNotExist()
            .jsonPath("pendingAudit").doesNotExist();
        verify(profiles).get(ACCOUNT, "claim");
    }

    @ParameterizedTest
    @CsvSource({"403,此认领尚未生效", "404,不存在本人的认领申请", "409,资料已修改", "503,审计待补"})
    void businessFailuresPreserveStatusAndSafeReason(int status, String reason) {
        when(profiles.get(ACCOUNT, "claim")).thenReturn(Mono.error(new ResponseStatusException(HttpStatus.valueOf(status), reason)));
        uc.get().uri("/profiles/claim").exchange().expectStatus().isEqualTo(status)
            .expectHeader().valueEquals("Cache-Control", "no-store").expectBody()
            .jsonPath("status").isEqualTo(status).jsonPath("message").isEqualTo(reason);
    }

    @Test
    void approvalAndSettingsCarryExactVersionsWithoutAcceptingIdentityFromUrl() {
        var input = new SelfProfileModels.Decision(4L, "revision", "已核实");
        var review = new SelfProfileModels.ReviewView("claim", "AA1AA", ProfileClaim.State.APPROVED, 6L, "next-revision",
            "applicant", ACCOUNT.createdAt(), null, Instant.EPOCH, "profile", ACCOUNT.username(), Instant.EPOCH, "已核实", false);
        var update = new SelfProfileModels.SettingsInput(2L, "review@example.test");
        when(claims.approve(ACCOUNT, "claim", input)).thenReturn(Mono.just(review));
        when(settings.update(ACCOUNT, update)).thenReturn(Mono.just(new SelfProfileModels.Settings(4L, "review@example.test", false)));
        console.post().uri("/profile-claims/claim/approve?username=foreign").contentType(MediaType.APPLICATION_JSON).bodyValue(input)
            .exchange().expectStatus().isOk().expectHeader().valueEquals("Cache-Control", "no-store")
            .expectBody().jsonPath("state").isEqualTo("APPROVED").jsonPath("businessRevision").isEqualTo("next-revision");
        console.put().uri("/self-profile-settings").contentType(MediaType.APPLICATION_JSON).bodyValue(update)
            .exchange().expectStatus().isOk().expectBody().jsonPath("reviewEmail").isEqualTo("review@example.test");
        verify(claims).approve(ACCOUNT, "claim", input); verify(settings).update(ACCOUNT, update);
    }

    private WebTestClient http(boolean backend) { return backend ? console : uc; }
    private static Stream<Arguments> routes() {
        return Stream.concat(Stream.of(
            Arguments.of(false, "GET", "/self-profile-session"), Arguments.of(false, "GET", "/self-profile-settings"),
            Arguments.of(false, "GET", "/profile-claims"), Arguments.of(false, "GET", "/profile-claims/claim"),
            Arguments.of(false, "GET", "/profiles/claim"), Arguments.of(false, "GET", "/profiles/claim/bureaus"),
            Arguments.of(true, "GET", "/profile-claims"),
            Arguments.of(true, "GET", "/profile-claims/claim"), Arguments.of(true, "GET", "/self-profile-settings")), writeRoutes());
    }
    private static Stream<Arguments> writeRoutes() {
        return Stream.of(
            Arguments.of(false, "POST", "/profile-claims"), Arguments.of(false, "POST", "/profile-claims/claim/retry-audit"),
            Arguments.of(false, "PUT", "/profiles/claim/email"), Arguments.of(false, "POST", "/profiles/claim/candidates"),
            Arguments.of(false, "PUT", "/profiles/claim/contact"), Arguments.of(false, "PUT", "/profiles/claim/receiving"),
            Arguments.of(false, "PUT", "/profiles/claim/candidates/entry"), Arguments.of(false, "PUT", "/profiles/claim/candidates/entry/state"),
            Arguments.of(false, "POST", "/profiles/claim/addresses"), Arguments.of(false, "PUT", "/profiles/claim/addresses/entry"),
            Arguments.of(false, "PUT", "/profiles/claim/addresses/entry/state"), Arguments.of(false, "PUT", "/profiles/claim/default-address"),
            Arguments.of(false, "POST", "/profiles/claim/retry-audit"), Arguments.of(true, "POST", "/profile-claims/claim/approve"),
            Arguments.of(true, "POST", "/profile-claims/claim/reject"), Arguments.of(true, "POST", "/profile-claims/claim/revoke"),
            Arguments.of(true, "POST", "/profile-claims/claim/retry-audit"), Arguments.of(true, "PUT", "/self-profile-settings"),
            Arguments.of(true, "POST", "/self-profile-settings/retry-audit"));
    }
    private static Stream<Arguments> malformedCommands() {
        return Stream.of(
            Arguments.of(false, "POST", "/profile-claims", "{"), Arguments.of(false, "POST", "/profile-claims", "null"),
            Arguments.of(false, "PUT", "/profiles/claim/email", ""),
            Arguments.of(false, "PUT", "/profiles/claim/email", "{\"version\":1.5}"),
            Arguments.of(false, "PUT", "/profiles/claim/email", "{\"version\":\"1\"}"),
            Arguments.of(false, "PUT", "/profiles/claim/receiving", "{\"version\":1,\"method\":\"UNKNOWN\"}"),
            Arguments.of(false, "POST", "/profiles/claim/candidates", "{\"version\":1,\"field\":\"UNKNOWN\",\"value\":\"x\"}"),
            Arguments.of(false, "PUT", "/profiles/claim/addresses/entry", "{\"version\":1.5}"),
            Arguments.of(false, "PUT", "/profiles/claim/default-address", "{\"version\":\"1\"}"),
            Arguments.of(true, "POST", "/profile-claims/claim/approve", "{\"version\":1.5}"),
            Arguments.of(true, "POST", "/profile-claims/claim/reject", "{\"version\":\"1\"}"),
            Arguments.of(true, "POST", "/profile-claims/claim/revoke", "null"),
            Arguments.of(true, "PUT", "/self-profile-settings", "{\"version\":1.5}"));
    }
    private static SelfProfileModels.Profile profileView() {
        var profile = new SharedProfile(); profile.setMetadata(RequestIdentity.metadata("hidden-profile-id")); profile.getMetadata().setVersion(4L);
        profile.setSpec(new SharedProfile.Spec("AA1AA", "后台内部备注", "owner@example.test", false,
            List.of(new SharedProfile.Candidate("qth", SharedProfile.Field.QTH, "北京", null, "内部来源", false,
                    "operator", Instant.EPOCH, "operator", Instant.EPOCH),
                new SharedProfile.Candidate("rig", SharedProfile.Field.RIG, "IC-7300", "equipment", "内部来源", false,
                    "operator", Instant.EPOCH, "operator", Instant.EPOCH)),
            List.of(new SharedProfile.Address("address", "收件人", "中国", "北京市海淀区", "完整地址", "100000", "123456", "post@example.test",
                "寄送说明", "内部来源", Instant.EPOCH, false, "operator", Instant.EPOCH, "operator", Instant.EPOCH)),
            "address", "operator", Instant.EPOCH, "operator", Instant.EPOCH));
        return SelfProfileModels.Profile.from("claim", profile, null);
    }
}
