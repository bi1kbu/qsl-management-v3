package com.bi1kbu.qsl.reference;

import com.bi1kbu.qsl.api.InputText;
import com.bi1kbu.qsl.callsign.CallsignService;
import com.bi1kbu.qsl.eqsl.qrz.QrzEmailCandidates.Location;
import com.bi1kbu.qsl.eqsl.qrz.QrzSettingsModels;
import com.bi1kbu.qsl.eqsl.qrz.QrzSettingsService;
import com.bi1kbu.qsl.qso.CallsignSubject;
import com.bi1kbu.qsl.qso.QsoQuery;
import com.bi1kbu.qsl.qso.QsoService;
import com.bi1kbu.qsl.reference.ReferenceModels.BasicContactResult;
import com.bi1kbu.qsl.reference.ReferenceModels.BasicContactStatus;
import com.bi1kbu.qsl.reference.ReferenceModels.ContactFollowUp;
import com.bi1kbu.qsl.reference.ReferenceModels.ContactFollowUpStatus;
import com.bi1kbu.qsl.reference.ReferenceModels.Page;
import com.bi1kbu.qsl.security.AccessControl.Actor;
import java.util.HashSet;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

@Component
public class ProfileContactFollowUps {
    private final CallsignService callsigns;
    private final QsoService qsos;
    private final SharedProfileService profiles;
    private final QrzSettingsService qrz;

    public ProfileContactFollowUps(CallsignService callsigns, QsoService qsos, SharedProfileService profiles,
                                   QrzSettingsService qrz) {
        this.callsigns = callsigns;
        this.qsos = qsos;
        this.profiles = profiles;
        this.qrz = qrz;
    }

    public Mono<Page<ContactFollowUp>> list(Actor actor, String query, ContactFollowUpStatus status, int page, int size) {
        if (page < 1 || size < 1 || size > 100) {
            return Mono.error(InputText.invalid("页码须大于 0，每页条数须为 1–100"));
        }
        String filter = QsoQuery.key(InputText.optional(query, "对方主体呼号", 64));
        return callsigns.list(actor).flatMap(visible -> Flux.fromIterable(visible.items())
                .concatMap(instance -> qsos.counterpartSubjects(actor, instance.callsignId(), filter))
                .collect(() -> new HashSet<String>(), HashSet::addAll)
                .flatMap(subjects -> profiles.contactFollowUps(actor, subjects, status, page, size)));
    }

    public Mono<BasicContactResult> basicContact(Actor actor, String requestedSubject) {
        String subject = CallsignSubject.resolve(requestedSubject, requestedSubject);
        return hasReadableContact(actor, subject).flatMap(visible -> visible
            ? profiles.basicContactBlock(actor, subject).switchIfEmpty(Mono.defer(() -> lookupAndSave(actor, subject)))
            : Mono.just(BasicContactResult.skipped(BasicContactStatus.NOT_ELIGIBLE)));
    }

    private Mono<Boolean> hasReadableContact(Actor actor, String subject) {
        return callsigns.list(actor).flatMap(visible -> Flux.fromIterable(visible.items())
            .concatMap(instance -> qsos.hasCounterpartSubject(actor, instance.callsignId(), subject))
            .any(Boolean::booleanValue));
    }

    private Mono<BasicContactResult> lookupAndSave(Actor actor, String subject) {
        return qrz.lookup(actor, new QrzSettingsModels.Query(subject))
            .onErrorResume(ResponseStatusException.class, error -> error.getStatusCode().value() == HttpStatus.NOT_FOUND.value()
                ? Mono.empty() : Mono.error(error)).flatMap(found -> {
            var candidates = found.candidates().candidates();
            if (candidates.isEmpty()) {
                return Mono.just(BasicContactResult.skipped(BasicContactStatus.NO_EMAIL));
            }
            // Personal biography text can include somebody else's email address.
            var direct = candidates.stream().filter(candidate -> candidate.evidence().stream().anyMatch(evidence ->
                evidence.location() == Location.XML_EMAIL_FIELD || evidence.location() == Location.HTML_QRZ_QMAIL)).toList();
            if (direct.size() != 1) {
                return Mono.just(BasicContactResult.skipped(BasicContactStatus.REVIEW_REQUIRED));
            }
            return hasReadableContact(actor, subject).flatMap(visible -> visible
                ? profiles.saveBasicContact(actor, subject, direct.getFirst().address())
                : Mono.just(BasicContactResult.skipped(BasicContactStatus.NOT_ELIGIBLE)));
        }).switchIfEmpty(Mono.just(BasicContactResult.skipped(BasicContactStatus.QRZ_NOT_FOUND)))
            .onErrorResume(QrzSettingsService::webSessionExpired,
                error -> Mono.just(BasicContactResult.skipped(BasicContactStatus.WEB_SESSION_EXPIRED)));
    }
}
