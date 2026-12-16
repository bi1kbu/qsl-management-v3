package com.bi1kbu.qsl.spi;

import java.time.Instant;
import java.util.List;
import org.pf4j.ExtensionPoint;
import reactor.core.publisher.Mono;

/** Shared-profile address actions for plugins acting as the current authenticated operator. */
public interface ProfileAddressService extends ExtensionPoint {
    /** Rechecks the current Reactor security identity and current QSL roles before external work. */
    Mono<Void> requireOperator();

    /** Lists nondeleted profiles; deleted addresses and private QSO facts are never returned. */
    Mono<ProfilePage> listProfiles(String query, int page, int size);

    /** Reads current source values and versions; unavailable or deleted sources fail the request. */
    Mono<List<SourceAddress>> readSources(List<AddressRef> sources);

    /** Reads local QRZ web configuration readiness without accessing QRZ or exposing credentials. */
    Mono<WebAvailability> webAvailability();

    /** Uses the current account's QRZ web session and existing basic-contact email-saving rules. */
    Mono<WebLookup> lookupWeb(String subject);

    /**
     * Appends reviewed copies in one profile write, preserving source and default addresses.
     * Equal recipient, country, address, postalCode, phone, email and instructions in this profile are skipped.
     * Source and verification time are not duplicate keys. Any addition requires the reviewed profile version;
     * an entirely duplicate request performs no write even when that version is old.
     */
    Mono<ApplyResult> addConfirmedCopies(CopyInput input);

    /** Confirms a QRZ candidate through the existing readable-QSO and complete-contact rules. */
    Mono<WebApplyResult> addConfirmedWebAddress(WebAddressInput input);

    record AddressFields(String recipient, String country, String address, String postalCode,
                         String phone, String email, String instructions, String source) { }

    record Address(String addressId, AddressFields fields, Instant verifiedAt) { }

    record Profile(String profileId, long version, String subject, List<Address> addresses,
                   String defaultAddressId, boolean auditPending) { }

    record ProfilePage(List<Profile> items, int page, int size, long total) { }

    record AddressRef(String profileId, String addressId) { }

    record SourceAddress(String profileId, long version, String subject, Address address) { }

    record WebAvailability(boolean ready, String reason) { }

    record CopyInput(String requestId, String profileId, Long reviewedVersion, List<CopyItem> items) { }

    record CopyItem(String sourceAddressId, AddressFields fields) { }

    record ApplyResult(Profile profile, List<CopyResult> items) { }

    enum CopyStatus { ADDED, DUPLICATE }

    record CopyResult(String sourceAddressId, String addressId, CopyStatus status) { }

    enum LookupStatus {
        CREATED, UPDATED, ALREADY_HAS_EMAIL, DELETED, AUDIT_PENDING,
        NOT_ELIGIBLE, QRZ_NOT_FOUND, NO_EMAIL, REVIEW_REQUIRED, WEB_SESSION_EXPIRED
    }

    record WebLookup(LookupStatus status, String profileId, Long version, String subject,
                     String email, WebDetails webProfile) { }

    record WebDetails(String recipient, String country, String address, String postalCode,
                      String phone, String instructions, String source, String rawText, List<String> notices) { }

    record WebAddressInput(String requestId, String subject, String profileId, Long reviewedVersion,
                           AddressFields fields) { }

    record WebApplyResult(Profile profile, String addressId, CopyStatus status) { }
}
