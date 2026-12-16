package com.bi1kbu.qsl.reference;

import com.bi1kbu.qsl.api.InputText;
import com.bi1kbu.qsl.callsign.CallsignService;
import com.bi1kbu.qsl.eqsl.qrz.QrzEmailCandidates.Location;
import com.bi1kbu.qsl.eqsl.qrz.QrzSettingsModels;
import com.bi1kbu.qsl.eqsl.qrz.QrzSettingsService;
import com.bi1kbu.qsl.qso.CallsignSubject;
import com.bi1kbu.qsl.qso.QsoService;
import com.bi1kbu.qsl.reference.ReferenceModels.BasicContactResult;
import com.bi1kbu.qsl.reference.ReferenceModels.BasicContactStatus;
import com.bi1kbu.qsl.reference.ReferenceModels.ContactFollowUp;
import com.bi1kbu.qsl.reference.ReferenceModels.ContactFollowUpStatus;
import com.bi1kbu.qsl.reference.ReferenceModels.Page;
import com.bi1kbu.qsl.security.AccessControl.Actor;
import com.bi1kbu.qsl.spi.ProfileAddressService;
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
        String filter = CallsignSubject.searchTerm(InputText.optional(query, "对方呼号", 64));
        return callsigns.list(actor).flatMap(visible -> Flux.fromIterable(visible.items())
                .concatMap(instance -> qsos.counterpartSubjects(actor, instance.callsignId(), filter))
                .collect(() -> new HashSet<String>(), HashSet::addAll)
                .flatMap(subjects -> profiles.contactFollowUps(actor, subjects, status, page, size)));
    }

    public Mono<BasicContactResult> basicContact(Actor actor, String requestedSubject) {
        String subject = CallsignSubject.resolve(requestedSubject, requestedSubject);
        return hasReadableContact(actor, subject).flatMap(visible -> visible
            ? profiles.contactLookupBlock(actor, subject)
                .switchIfEmpty(Mono.defer(() -> lookupAndSave(actor, subject)))
            : Mono.just(BasicContactResult.skipped(BasicContactStatus.NOT_ELIGIBLE)));
    }

    public Mono<ReferenceModels.ProfileView> completeContact(Actor actor, ReferenceModels.CompleteContactInput input) {
        String subject = CallsignSubject.resolve(input.subject(), input.subject());
        return hasReadableContact(actor, subject).flatMap(visible -> visible
            ? profiles.completeContact(actor, input, requireReadableContactBeforeWrite(actor, subject))
            : Mono.error(new ResponseStatusException(HttpStatus.FORBIDDEN, "当前已无可读取的相关通联")));
    }

    Mono<ProfileAddressService.WebApplyResult> completeAiContact(Actor actor, ProfileAddressService.WebAddressInput input) {
        if (input == null || input.fields() == null) { return Mono.error(InputText.invalid("须提供已核对的完整地址")); }
        String subject = CallsignSubject.resolve(CallsignSubject.query(input.subject()), null);
        return hasReadableContact(actor, subject).flatMap(visible -> visible
            ? profiles.completeAiContact(actor, input, requireReadableContactBeforeWrite(actor, subject))
            : Mono.error(new ResponseStatusException(HttpStatus.FORBIDDEN, "当前已无可读取的相关通联")));
    }

    private Mono<Boolean> hasReadableContact(Actor actor, String subject) {
        return callsigns.list(actor).flatMap(visible -> Flux.fromIterable(visible.items())
            .concatMap(instance -> qsos.hasCounterpartSubject(actor, instance.callsignId(), subject))
            .any(Boolean::booleanValue));
    }

    private Mono<Void> requireReadableContactBeforeWrite(Actor actor, String subject) {
        return Mono.defer(() -> hasReadableContact(actor, subject).flatMap(visible -> visible
            ? Mono.empty()
            : Mono.error(new ResponseStatusException(HttpStatus.FORBIDDEN, "当前已无可读取的相关通联"))));
    }

    private Mono<BasicContactResult> lookupAndSave(Actor actor, String subject) {
        return qrz.lookup(actor, new QrzSettingsModels.Query(subject))
            .onErrorResume(ResponseStatusException.class, error -> error.getStatusCode().value() == HttpStatus.NOT_FOUND.value()
                ? Mono.empty() : Mono.error(error)).flatMap(found ->
                hasReadableContact(actor, subject).flatMap(visible -> visible
                    ? profiles.contactLookupBlock(actor, subject).switchIfEmpty(Mono.defer(() -> saveFound(actor, subject, found)))
                    : Mono.just(BasicContactResult.skipped(BasicContactStatus.NOT_ELIGIBLE))))
            .switchIfEmpty(Mono.just(BasicContactResult.skipped(BasicContactStatus.QRZ_NOT_FOUND)))
            .onErrorResume(QrzSettingsService::webSessionExpired,
                error -> Mono.just(BasicContactResult.skipped(BasicContactStatus.WEB_SESSION_EXPIRED)));
    }

    private Mono<BasicContactResult> saveFound(Actor actor, String subject, QrzSettingsModels.QueryResult found) {
        var candidates = found.candidates().candidates();
        // Personal biography text can include somebody else's email address.
        var direct = candidates.stream().filter(candidate -> candidate.evidence().stream().anyMatch(evidence ->
            evidence.location() == Location.XML_EMAIL_FIELD || evidence.location() == Location.HTML_QRZ_QMAIL)).toList();
        if (direct.size() != 1) {
            var status = candidates.isEmpty() ? BasicContactStatus.NO_EMAIL : BasicContactStatus.REVIEW_REQUIRED;
            return profiles.contact(actor, subject).map(contact -> new BasicContactResult(
                    contact.email() == null ? status : BasicContactStatus.ALREADY_HAS_EMAIL,
                    contact.profileId(), contact.email(), found.profile()))
                .defaultIfEmpty(new BasicContactResult(status, null, null, found.profile()));
        }
        return profiles.saveBasicContact(actor, subject, direct.getFirst().address(),
                requireReadableContactBeforeWrite(actor, subject))
            .map(saved -> new BasicContactResult(saved.status(), saved.profileId(), saved.email(),
                saved.status() == BasicContactStatus.DELETED || saved.status() == BasicContactStatus.AUDIT_PENDING
                    ? null : found.profile()));
    }
}
