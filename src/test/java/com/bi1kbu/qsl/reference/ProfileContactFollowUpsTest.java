package com.bi1kbu.qsl.reference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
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
import com.bi1kbu.qsl.qso.QsoService;
import com.bi1kbu.qsl.reference.ReferenceModels.BasicContactResult;
import com.bi1kbu.qsl.reference.ReferenceModels.BasicContactStatus;
import com.bi1kbu.qsl.security.AccessControl.Actor;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Mono;

class ProfileContactFollowUpsTest {
    private static final String SUBJECT = "BI1ABC";
    private static final String INSTANCE = "instance-a";
    private final Actor actor = new Actor("operator", false, false, true);
    private final CallsignService callsigns = mock(CallsignService.class);
    private final QsoService qsos = mock(QsoService.class);
    private final SharedProfileService profiles = mock(SharedProfileService.class);
    private final QrzSettingsService qrz = mock(QrzSettingsService.class);
    private final ProfileContactFollowUps followUps = new ProfileContactFollowUps(callsigns, qsos, profiles, qrz);

    @BeforeEach
    void scope() {
        var instance = mock(ApiModels.Instance.class);
        when(instance.callsignId()).thenReturn(INSTANCE);
        when(callsigns.list(actor)).thenReturn(Mono.just(new ApiModels.Instances(List.of(instance), List.of(), false, false, false)));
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
        when(profiles.basicContactBlock(actor, SUBJECT)).thenReturn(Mono.empty());
        lookup(candidate("other@example.test", Location.HTML_MAILTO), candidate("ham@example.test", Location.HTML_QRZ_QMAIL));
        var result = new BasicContactResult(BasicContactStatus.CREATED, "profile", "ham@example.test");
        when(profiles.saveBasicContact(actor, SUBJECT, "ham@example.test")).thenReturn(Mono.just(result));
        assertThat(followUps.basicContact(actor, SUBJECT).block()).isEqualTo(result);
    }

    @Test
    void biographyOnlyIsLeftForManualReviewAndLostScopeBlocksAnOtherwiseValidEmail() {
        when(qsos.hasCounterpartSubject(actor, INSTANCE, SUBJECT)).thenReturn(Mono.just(true));
        when(profiles.basicContactBlock(actor, SUBJECT)).thenReturn(Mono.empty());
        lookup(candidate("other@example.test", Location.HTML_VISIBLE_TEXT));
        assertThat(followUps.basicContact(actor, SUBJECT).block().status()).isEqualTo(BasicContactStatus.REVIEW_REQUIRED);
        when(qsos.hasCounterpartSubject(actor, INSTANCE, SUBJECT)).thenReturn(Mono.just(true), Mono.just(false));
        lookup(candidate("ham@example.test", Location.HTML_QRZ_QMAIL));
        assertThat(followUps.basicContact(actor, SUBJECT).block().status()).isEqualTo(BasicContactStatus.NOT_ELIGIBLE);
    }

    private void lookup(Candidate... candidates) {
        when(qrz.lookup(actor, new QrzSettingsModels.Query(SUBJECT))).thenReturn(Mono.just(new QrzSettingsModels.QueryResult(
            SUBJECT, QrzSettingsModels.Method.WEB,
            new QrzEmailCandidates(QrzEmailCandidates.Source.PROVIDED_HTML, List.of(candidates), List.of()))));
    }

    private static Candidate candidate(String address, Location location) {
        return new Candidate(address, List.of(new Evidence(location, "Email", address, address)));
    }
}
