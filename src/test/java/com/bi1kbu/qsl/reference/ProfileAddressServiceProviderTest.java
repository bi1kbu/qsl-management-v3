package com.bi1kbu.qsl.reference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.bi1kbu.qsl.api.RequestIdentity;
import com.bi1kbu.qsl.eqsl.qrz.QrzProfileDetails;
import com.bi1kbu.qsl.eqsl.qrz.QrzSettingsModels;
import com.bi1kbu.qsl.eqsl.qrz.QrzSettingsService;
import com.bi1kbu.qsl.reference.ReferenceModels.BasicContactResult;
import com.bi1kbu.qsl.reference.ReferenceModels.BasicContactStatus;
import com.bi1kbu.qsl.security.AccessControl;
import com.bi1kbu.qsl.security.AccessControl.Actor;
import com.bi1kbu.qsl.spi.ProfileAddressService;
import com.bi1kbu.qsl.spi.ProfileAddressService.AddressRef;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.data.domain.Sort;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Mono;

class ProfileAddressServiceProviderTest {
    private final AccessControl access = mock(AccessControl.class);
    private final SharedProfileService profiles = mock(SharedProfileService.class);
    private final ProfileContactFollowUps followUps = mock(ProfileContactFollowUps.class);
    private final QrzSettingsService qrz = mock(QrzSettingsService.class);
    private final Actor actor = new Actor("operator", false, false, true);
    private final ProfileAddressService service = new ProfileAddressServiceProvider(access, profiles, followUps, qrz);

    @BeforeEach
    void identity() {
        when(access.currentActor()).thenReturn(Mono.just(actor));
    }

    @Test
    void everyEntryPointRequiresTheCurrentSecurityIdentityBeforeReadingOrWriting() {
        when(access.currentActor()).thenReturn(Mono.error(new ResponseStatusException(HttpStatus.FORBIDDEN)));
        assertStatus(403, () -> service.requireOperator().block());
        assertStatus(403, () -> service.listProfiles(null, 1, 20).block());
        assertStatus(403, () -> service.readSources(List.of(new AddressRef("profile", "one"))).block());
        assertStatus(403, () -> service.webAvailability().block());
        assertStatus(403, () -> service.lookupWeb("BA1ABC").block());
        assertStatus(403, () -> service.addConfirmedCopies(null).block());
        assertStatus(403, () -> service.addConfirmedWebAddress(null).block());
        verifyNoInteractions(profiles, followUps, qrz);
    }

    @Test
    void sourceSelectionReadsOneCurrentVersionPerProfileAndRejectsDeletedOrRepeatedSources() {
        var current = profile();
        when(profiles.get(actor, "profile")).thenReturn(Mono.just(current));
        var sources = service.readSources(List.of(new AddressRef("profile", "two"),
            new AddressRef("profile", "one"))).block();
        assertThat(sources).extracting(ProfileAddressService.SourceAddress::version).containsExactly(7L, 7L);
        assertThat(sources).extracting(item -> item.address().addressId()).containsExactly("two", "one");
        assertThat(sources.getFirst().address().fields().address()).isEqualTo("测试市\n第二处地址");
        verify(profiles, times(1)).get(actor, "profile");

        assertStatus(400, () -> service.readSources(List.of(new AddressRef("profile", "one"),
            new AddressRef("profile", "one"))).block());
        assertStatus(409, () -> service.readSources(List.of(new AddressRef("profile", "deleted"))).block());
        assertStatus(409, () -> service.readSources(List.of(new AddressRef("profile", "missing"))).block());
    }

    @Test
    void profileListingReturnsOnlyNonDeletedAddressValuesAndPreservesDefaultIdentity() {
        when(profiles.list(actor, "ba1", false, 2, 10, Sort.Direction.ASC)).thenReturn(Mono.just(
            new ReferenceModels.Page<>(List.of(profile()), 2, 10, 11)));
        var page = service.listProfiles("ba1", 2, 10).block();
        assertThat(page.total()).isEqualTo(11);
        assertThat(page.page()).isEqualTo(2);
        assertThat(page.items()).singleElement().satisfies(item -> {
            assertThat(item.profileId()).isEqualTo("profile");
            assertThat(item.version()).isEqualTo(7);
            assertThat(item.defaultAddressId()).isEqualTo("one");
            assertThat(item.addresses()).extracting(ProfileAddressService.Address::addressId).containsExactly("one", "two");
        });
    }

    @Test
    void webLookupKeepsBasicContactEmailBehaviorAndReturnsWebEvidenceWithTheCurrentVersion() {
        when(qrz.webSession(actor)).thenReturn(Mono.just(webSettings(QrzSettingsModels.Method.WEB)));
        var details = new QrzProfileDetails("收件人", null, "网页地址", null, null, null,
            "https://www.qrz.com/db/BA1ABC", "原始网页资料", List.of("邮编未知"));
        when(followUps.basicContact(actor, "BA1ABC")).thenReturn(Mono.just(new BasicContactResult(
            BasicContactStatus.UPDATED, "profile", "saved@example.test", details)));
        when(profiles.get(actor, "profile")).thenReturn(Mono.just(profile()));
        var result = service.lookupWeb("ba1abc/p").block();
        assertThat(result.subject()).isEqualTo("BA1ABC");
        assertThat(result.status()).isEqualTo(ProfileAddressService.LookupStatus.UPDATED);
        assertThat(result.email()).isEqualTo("saved@example.test");
        assertThat(result.version()).isEqualTo(7L);
        assertThat(result.webProfile().rawText()).isEqualTo("原始网页资料");
        assertThat(result.webProfile().notices()).containsExactly("邮编未知");
    }

    @Test
    void xmlConfigurationDoesNotTriggerAWebLookupOrEmailWrite() {
        when(qrz.webSession(actor)).thenReturn(Mono.just(webSettings(QrzSettingsModels.Method.XML)));
        assertStatus(422, () -> service.lookupWeb("BA1ABC").block());
        verifyNoInteractions(profiles, followUps);
    }

    @Test
    void complexWebQueriesStillRequireAnExplicitSubjectBeforeAnyExternalLookup() {
        assertStatus(400, () -> service.lookupWeb("EA8/BA1ABC/P").block());
        verifyNoInteractions(profiles, followUps, qrz);
    }

    @Test
    void webAvailabilityChecksOnlyLocalCurrentAccountConfiguration() {
        when(qrz.webSession(actor)).thenReturn(Mono.just(webSettings(QrzSettingsModels.Method.XML)));
        assertThat(service.webAvailability().block().ready()).isFalse();
        when(qrz.webSession(actor)).thenReturn(Mono.just(new QrzSettingsModels.WebView(
            null, null, QrzSettingsModels.Method.WEB, false, false, null, false, 0)));
        assertThat(service.webAvailability().block().reason()).contains("本人的 QRZ 网页会话");
        when(qrz.webSession(actor)).thenReturn(Mono.just(new QrzSettingsModels.WebView(
            null, null, QrzSettingsModels.Method.WEB, true, false, null, true, 0)));
        assertThat(service.webAvailability().block().reason()).contains("审计待补记");
        when(qrz.webSession(actor)).thenReturn(Mono.just(webSettings(QrzSettingsModels.Method.WEB)));
        assertThat(service.webAvailability().block()).isEqualTo(new ProfileAddressService.WebAvailability(true, null));
        verifyNoInteractions(profiles, followUps);
        verify(qrz, never()).lookup(any(), any());
    }

    @Test
    void confirmedWebCandidatesUseTheExistingReadableQsoConfirmationBoundary() {
        var fields = new ProfileAddressService.AddressFields("收件人", null, "已核对地址", null,
            null, null, null, "QRZ.COM");
        var input = new ProfileAddressService.WebAddressInput(UUID.randomUUID().toString(), "BA1ABC", "profile", 7L, fields);
        var result = new ProfileAddressService.WebApplyResult(SharedProfileService.addressProfile(profile()), "one",
            ProfileAddressService.CopyStatus.DUPLICATE);
        when(followUps.completeAiContact(eq(actor), any())).thenReturn(Mono.just(result));
        assertThat(service.addConfirmedWebAddress(input).block()).isEqualTo(result);
        var captured = ArgumentCaptor.forClass(ProfileAddressService.WebAddressInput.class);
        verify(followUps).completeAiContact(eq(actor), captured.capture());
        assertThat(captured.getValue().requestId()).isEqualTo(input.requestId());
        assertThat(captured.getValue().reviewedVersion()).isEqualTo(7L);
        assertThat(captured.getValue().fields().source()).isEqualTo("QRZ.COM");
        verify(profiles, never()).completeContact(any(), any(), any());
    }

    private static QrzSettingsModels.WebView webSettings(QrzSettingsModels.Method method) {
        return new QrzSettingsModels.WebView(null, null, method, true, false, null, false, 0);
    }

    private static ReferenceModels.ProfileView profile() {
        var value = new SharedProfile();
        value.setMetadata(RequestIdentity.metadata("profile"));
        value.getMetadata().setVersion(7L);
        value.setSpec(new SharedProfile.Spec("BA1ABC", "内部说明", "email@example.test", false,
            List.of(), List.of(address("one", "第一处地址", false), address("two", "第二处地址", false),
                address("deleted", "历史地址", true)), "one", "alice", Instant.EPOCH, "alice", Instant.EPOCH));
        return ReferenceModels.ProfileView.from(value, false, true, false);
    }

    private static SharedProfile.Address address(String id, String text, boolean deleted) {
        return new SharedProfile.Address(id, "收件人", null, "测试市", text, null, null, null, null, "对方提供",
            Instant.EPOCH, deleted, "alice", Instant.EPOCH, "alice", Instant.EPOCH);
    }

    private static void assertStatus(int expected, Runnable action) {
        assertThatThrownBy(action::run).isInstanceOfSatisfying(ResponseStatusException.class,
            error -> assertThat(error.getStatusCode().value()).isEqualTo(expected));
    }
}
