package com.bi1kbu.qsl.reference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.bi1kbu.qsl.api.ApiModels;
import com.bi1kbu.qsl.callsign.CallsignService;
import com.bi1kbu.qsl.eqsl.qrz.QrzEmailCandidates;
import com.bi1kbu.qsl.eqsl.qrz.QrzEmailCandidates.Candidate;
import com.bi1kbu.qsl.eqsl.qrz.QrzEmailCandidates.Evidence;
import com.bi1kbu.qsl.eqsl.qrz.QrzEmailCandidates.Location;
import com.bi1kbu.qsl.eqsl.qrz.QrzSettingsModels;
import com.bi1kbu.qsl.eqsl.qrz.QrzSettingsService;
import com.bi1kbu.qsl.eqsl.qrz.QrzProfileDetails;
import com.bi1kbu.qsl.qso.QsoService;
import com.bi1kbu.qsl.reference.ReferenceModels.BasicContactResult;
import com.bi1kbu.qsl.reference.ReferenceModels.BasicContactStatus;
import com.bi1kbu.qsl.security.AccessControl.Actor;
import com.bi1kbu.qsl.spi.ProfileAddressService;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Mono;
import reactor.core.publisher.Sinks;

class ProfileContactFollowUpsTest {
    private static final String SUBJECT = "BI1ABC";
    private static final String INSTANCE = "instance-a";
    private final Actor actor = new Actor("operator", false, false, true);
    private final CallsignService callsigns = mock(CallsignService.class);
    private final QsoService qsos = mock(QsoService.class);
    private final SharedProfileService profiles = mock(SharedProfileService.class);
    private final QrzSettingsService qrz = mock(QrzSettingsService.class);
    private final ProfileContactFollowUps followUps = new ProfileContactFollowUps(callsigns, qsos, profiles, qrz);
    private final QrzProfileDetails webpage = new QrzProfileDetails("测试收件人", null, "测试通信地址\n城市 12345", null,
        null, null, "https://www.qrz.com/db/BI1ABC", "测试收件人\n测试通信地址\n城市 12345", List.of());

    @BeforeEach
    void scope() {
        var instance = mock(ApiModels.Instance.class);
        when(instance.callsignId()).thenReturn(INSTANCE);
        when(callsigns.list(actor)).thenReturn(Mono.just(new ApiModels.Instances(List.of(instance), List.of(), false, false, false)));
        when(profiles.contactLookupBlock(actor, SUBJECT)).thenReturn(Mono.empty());
        when(profiles.contact(actor, SUBJECT)).thenReturn(Mono.empty());
    }

    @Test
    void subjectsOutsideReadableLogsDoNotReachQrzOrProfileWrites() {
        when(qsos.hasCounterpartSubject(actor, INSTANCE, SUBJECT)).thenReturn(Mono.just(false));
        assertThat(followUps.basicContact(actor, SUBJECT).block().status()).isEqualTo(BasicContactStatus.NOT_ELIGIBLE);
        verifyNoInteractions(qrz, profiles);
    }

    @Test
    void aProfileEmailIsUsedEvenWhenTheBiographyMentionsADifferentAddress() {
        when(qsos.hasCounterpartSubject(actor, INSTANCE, SUBJECT)).thenReturn(Mono.just(true));
        lookup(candidate("other@example.test", Location.HTML_MAILTO), candidate("ham@example.test", Location.HTML_QRZ_QMAIL));
        var result = new BasicContactResult(BasicContactStatus.CREATED, "profile", "ham@example.test");
        when(profiles.saveBasicContact(eq(actor), eq(SUBJECT), eq("ham@example.test"), any()))
            .thenAnswer(call -> call.<Mono<Void>>getArgument(3).thenReturn(result));
        var actual = followUps.basicContact(actor, SUBJECT).block();
        assertThat(actual.status()).isEqualTo(result.status());
        assertThat(actual.email()).isEqualTo(result.email());
        assertThat(actual.profile()).isEqualTo(webpage);
    }

    @Test
    void biographyOnlyIsLeftForManualReviewAndLostScopeBlocksAnOtherwiseValidEmail() {
        when(qsos.hasCounterpartSubject(actor, INSTANCE, SUBJECT)).thenReturn(Mono.just(true));
        lookup(candidate("other@example.test", Location.HTML_VISIBLE_TEXT));
        assertThat(followUps.basicContact(actor, SUBJECT).block().status()).isEqualTo(BasicContactStatus.REVIEW_REQUIRED);
        when(qsos.hasCounterpartSubject(actor, INSTANCE, SUBJECT)).thenReturn(Mono.just(true), Mono.just(false));
        lookup(candidate("ham@example.test", Location.HTML_QRZ_QMAIL));
        assertThat(followUps.basicContact(actor, SUBJECT).block().status()).isEqualTo(BasicContactStatus.NOT_ELIGIBLE);
    }

    @Test
    void aWebAddressWithoutEmailRemainsAvailableForManualCompletion() {
        when(qsos.hasCounterpartSubject(actor, INSTANCE, SUBJECT)).thenReturn(Mono.just(true));
        lookup();
        var result = followUps.basicContact(actor, SUBJECT).block();
        assertThat(result.status()).isEqualTo(BasicContactStatus.NO_EMAIL);
        assertThat(result.profileId()).isNull();
        assertThat(result.profile().address()).isEqualTo(webpage.address());
        verify(profiles, never()).saveBasicContact(any(), any(), any(), any());
        verify(profiles, never()).completeContact(any(), any(), any());
    }

    @Test
    void existingEmailDoesNotPreventReadingTheWebAddressOrGetOverwritten() {
        when(qsos.hasCounterpartSubject(actor, INSTANCE, SUBJECT)).thenReturn(Mono.just(true));
        lookup(candidate("new@example.test", Location.HTML_QRZ_QMAIL));
        when(profiles.saveBasicContact(eq(actor), eq(SUBJECT), eq("new@example.test"), any()))
            .thenAnswer(call -> call.<Mono<Void>>getArgument(3).thenReturn(
                new BasicContactResult(BasicContactStatus.ALREADY_HAS_EMAIL, "profile", "manual@example.test")));
        var result = followUps.basicContact(actor, SUBJECT).block();
        assertThat(result.email()).isEqualTo("manual@example.test");
        assertThat(result.profile()).isEqualTo(webpage);
    }

    @Test
    void xmlStillReturnsAddressWhenEmailAlreadyExistsWithoutOverwritingIt() {
        when(qsos.hasCounterpartSubject(actor, INSTANCE, SUBJECT)).thenReturn(Mono.just(true));
        xmlLookup(candidate("new@example.test", Location.XML_EMAIL_FIELD));
        when(profiles.saveBasicContact(eq(actor), eq(SUBJECT), eq("new@example.test"), any()))
            .thenAnswer(call -> call.<Mono<Void>>getArgument(3).thenReturn(
                new BasicContactResult(BasicContactStatus.ALREADY_HAS_EMAIL, "profile", "manual@example.test")));
        var result = followUps.basicContact(actor, SUBJECT).block();
        assertThat(result.status()).isEqualTo(BasicContactStatus.ALREADY_HAS_EMAIL);
        assertThat(result.email()).isEqualTo("manual@example.test");
        assertThat(result.profile()).isEqualTo(webpage);
        verify(qrz).lookup(actor, new QrzSettingsModels.Query(SUBJECT));
        verify(profiles, never()).completeContact(any(), any(), any());
    }

    @Test
    void xmlAddressWithoutEmailRemainsAvailableWithoutCreatingAProfile() {
        when(qsos.hasCounterpartSubject(actor, INSTANCE, SUBJECT)).thenReturn(Mono.just(true));
        xmlLookup();
        var result = followUps.basicContact(actor, SUBJECT).block();
        assertThat(result.status()).isEqualTo(BasicContactStatus.NO_EMAIL);
        assertThat(result.profileId()).isNull();
        assertThat(result.profile()).isEqualTo(webpage);
        verify(profiles, never()).saveBasicContact(any(), any(), any(), any());
        verify(profiles, never()).completeContact(any(), any(), any());
    }

    private void xmlLookup(Candidate... candidates) {
        when(qrz.lookup(actor, new QrzSettingsModels.Query(SUBJECT))).thenReturn(Mono.just(new QrzSettingsModels.QueryResult(
            SUBJECT, QrzSettingsModels.Method.XML,
            new QrzEmailCandidates(QrzEmailCandidates.Source.OFFICIAL_XML, List.of(candidates), List.of()), webpage)));
    }

    @Test
    void manualConfirmationRechecksReadableLogsBeforeSaving() {
        when(qsos.hasCounterpartSubject(actor, INSTANCE, SUBJECT)).thenReturn(Mono.just(false));
        var input = new ReferenceModels.CompleteContactInput("review-1", SUBJECT, null, null);
        assertThatThrownBy(() -> followUps.completeContact(actor, input).block())
            .isInstanceOfSatisfying(ResponseStatusException.class,
                error -> assertThat(error.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN));
        verifyNoInteractions(profiles, qrz);
    }

    @Test
    void basicEmailWriteReceivesADeferredReadableLogCheck() {
        when(qsos.hasCounterpartSubject(actor, INSTANCE, SUBJECT))
            .thenReturn(Mono.just(true), Mono.just(true), Mono.just(false));
        lookup(candidate("ham@example.test", Location.HTML_QRZ_QMAIL));
        var gate = Sinks.<Void>empty();
        when(profiles.saveBasicContact(eq(actor), eq(SUBJECT), eq("ham@example.test"), any()))
            .thenAnswer(call -> gate.asMono().then(call.<Mono<Void>>getArgument(3)).thenReturn(
                new BasicContactResult(BasicContactStatus.CREATED, "profile", "ham@example.test")));

        var pending = followUps.basicContact(actor, SUBJECT).toFuture();
        assertThat(pending).isNotDone();
        gate.tryEmitEmpty();
        assertThatThrownBy(pending::join).hasCauseInstanceOf(ResponseStatusException.class)
            .satisfies(error -> assertThat(((ResponseStatusException) error.getCause()).getStatusCode())
                .isEqualTo(HttpStatus.FORBIDDEN));
    }

    @Test
    void manualAddressWriteReceivesADeferredReadableLogCheck() {
        when(qsos.hasCounterpartSubject(actor, INSTANCE, SUBJECT)).thenReturn(Mono.just(true), Mono.just(false));
        var input = new ReferenceModels.CompleteContactInput("review-1", SUBJECT, null, null);
        var gate = Sinks.<Void>empty();
        when(profiles.completeContact(eq(actor), eq(input), any()))
            .thenAnswer(call -> gate.asMono().then(call.<Mono<Void>>getArgument(2))
                .thenReturn(mock(ReferenceModels.ProfileView.class)));

        var pending = followUps.completeContact(actor, input).toFuture();
        assertThat(pending).isNotDone();
        gate.tryEmitEmpty();
        assertThatThrownBy(pending::join).hasCauseInstanceOf(ResponseStatusException.class)
            .satisfies(error -> assertThat(((ResponseStatusException) error.getCause()).getStatusCode())
                .isEqualTo(HttpStatus.FORBIDDEN));
    }

    @Test
    void aiWebConfirmationRequiresReadableLogsBeforeDispatchAndAgainInsideTheWriteQueue() {
        var input = new ProfileAddressService.WebAddressInput("review-1", SUBJECT, null, null,
            new ProfileAddressService.AddressFields("收件人", null, "地址", null, null, null, null, "QRZ.COM"));
        when(qsos.hasCounterpartSubject(actor, INSTANCE, SUBJECT)).thenReturn(Mono.just(false));
        assertThatThrownBy(() -> followUps.completeAiContact(actor, input).block())
            .isInstanceOfSatisfying(ResponseStatusException.class,
                error -> assertThat(error.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN));
        verify(profiles, never()).completeAiContact(any(), any(), any());
        when(qsos.hasCounterpartSubject(actor, INSTANCE, SUBJECT)).thenReturn(Mono.just(true), Mono.just(false));
        var gate = Sinks.<Void>empty();
        when(profiles.completeAiContact(eq(actor), eq(input), any()))
            .thenAnswer(call -> gate.asMono().then(call.<Mono<Void>>getArgument(2))
                .thenReturn(mock(ProfileAddressService.WebApplyResult.class)));
        var pending = followUps.completeAiContact(actor, input).toFuture();
        assertThat(pending).isNotDone();
        gate.tryEmitEmpty();
        assertThatThrownBy(pending::join).hasCauseInstanceOf(ResponseStatusException.class)
            .satisfies(error -> assertThat(((ResponseStatusException) error.getCause()).getStatusCode())
                .isEqualTo(HttpStatus.FORBIDDEN));
    }

    private void lookup(Candidate... candidates) {
        when(qrz.lookup(actor, new QrzSettingsModels.Query(SUBJECT))).thenReturn(Mono.just(new QrzSettingsModels.QueryResult(
            SUBJECT, QrzSettingsModels.Method.WEB,
            new QrzEmailCandidates(QrzEmailCandidates.Source.PROVIDED_HTML, List.of(candidates), List.of()), webpage)));
    }

    private static Candidate candidate(String address, Location location) {
        return new Candidate(address, List.of(new Evidence(location, "Email", address, address)));
    }
}
