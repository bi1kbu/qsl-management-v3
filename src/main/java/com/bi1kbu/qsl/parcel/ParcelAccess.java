package com.bi1kbu.qsl.parcel;

import com.bi1kbu.qsl.callsign.CallsignService;
import com.bi1kbu.qsl.security.AccessControl.Actor;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

/** Current instance grants for local projections and administrator-only whole-parcel operations. */
final class ParcelAccess {
    private final CallsignService callsigns;
    ParcelAccess(CallsignService callsigns) { this.callsigns = callsigns; }
    Mono<Void> requireRead(Actor actor, String scope, Parcel parcel) {
        return (scope == null ? callsigns.requireParcelAdministrator(actor)
            : callsigns.requireCardAccessible(actor, scope)).then();
    }
    Mono<Void> requireWrite(Actor actor, String scope, Parcel parcel) {
        Mono<?> administrator = scope == null || parcel.callsignIds().size() > 1
            ? callsigns.requireParcelAdministrator(actor) : Mono.empty();
        return administrator.thenMany(Flux.fromIterable(parcel.callsignIds()).concatMap(owner ->
            callsigns.requireCardContinuation(actor, owner))).then();
    }
    Mono<Void> requireManagement(Actor actor, String scope, Parcel parcel) {
        Mono<?> administrator = scope == null || parcel.callsignIds().size() > 1
            ? callsigns.requireParcelAdministrator(actor) : Mono.empty();
        return administrator.thenMany(Flux.fromIterable(parcel.callsignIds()).concatMap(owner ->
            callsigns.requireCardManagement(actor, owner))).then();
    }
    Mono<Void> requireRecovery(Actor actor, String scope, Parcel parcel) {
        Mono<?> administrator = scope == null || parcel.callsignIds().size() > 1
            ? callsigns.requireParcelAdministrator(actor) : Mono.empty();
        return administrator.thenMany(Flux.fromIterable(parcel.callsignIds()).concatMap(owner ->
            callsigns.requireCardAuditRecovery(actor, owner))).then();
    }
    Mono<Boolean> allowed(Mono<Void> check) {
        return check.thenReturn(true).onErrorResume(ResponseStatusException.class, error ->
            error.getStatusCode().value() == 403 ? Mono.just(false) : Mono.error(error));
    }
    Mono<ParcelModels.ParcelView> view(Actor actor, String scope, Parcel parcel) {
        return Mono.zip(allowed(requireWrite(actor, scope, parcel)), allowed(requireRecovery(actor, scope, parcel)), allowed(requireManagement(actor, scope, parcel)))
            .map(value -> ParcelModels.ParcelView.from(parcel, scope, value.getT1(), value.getT2(), value.getT3()));
    }
    Mono<ParcelModels.ParcelSummary> summary(Actor actor, String scope, Parcel parcel) {
        return Mono.zip(allowed(requireWrite(actor, scope, parcel)), allowed(requireRecovery(actor, scope, parcel)), allowed(requireManagement(actor, scope, parcel)))
            .map(value -> ParcelModels.ParcelSummary.from(parcel, scope, value.getT1(), value.getT2(), value.getT3()));
    }
}
