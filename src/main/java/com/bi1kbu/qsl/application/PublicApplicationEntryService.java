package com.bi1kbu.qsl.application;

import com.bi1kbu.qsl.api.InputText;
import com.bi1kbu.qsl.callsign.CallsignProfile;
import com.fasterxml.jackson.annotation.JsonInclude;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Mono;

/** Resolves a page's instance once; following form requests bind the returned explicit callsignId. */
@Component
public class PublicApplicationEntryService {
    private final ApplicationOperations operations;
    private final ApplicationSiteSettingsService site;
    private final ApplicationSettingsService settings;

    public PublicApplicationEntryService(ApplicationOperations operations, ApplicationSiteSettingsService site,
                                         ApplicationSettingsService settings) {
        this.operations = operations;
        this.site = site;
        this.settings = settings;
    }

    public record Entry(String callsignId, String call, int maxEyeballDesigns, Receiving receiving, Receiving receivingEn,
                        boolean verificationRequired) { }

    @JsonInclude(JsonInclude.Include.ALWAYS)
    public record Receiving(String recipient, String addressLine1, String addressLine2, String country,
                            String postalCode, String phone, String email) { }

    public Mono<Entry> entry(String explicitId, CardApplication.Kind kind) {
        return operations.run(() -> {
            if (kind == null) { throw InputText.invalid("须明确申请类型"); }
            var entryKind = kind == CardApplication.Kind.QSL ? ApplicationSettingsService.Kind.QSL
                : ApplicationSettingsService.Kind.EYEBALL;
            return site.resolveWithinOperation(explicitId).flatMap(scope -> settings.openWithinOperation(scope, entryKind)
                .map(open -> {
                    var instance = open.instance();
                    var profile = instance.getProfile() == null ? CallsignProfile.empty() : instance.getProfile();
                    return new Entry(scope, instance.getSpec().callsign(), open.maxEyeballDesigns(),
                        new Receiving(profile.recipient(), profile.addressLine1(), profile.addressLine2(),
                            profile.country(), profile.postalCode(), profile.phone(), profile.email()),
                        new Receiving(profile.recipientEn(), profile.addressLine1En(), profile.addressLine2En(),
                            profile.countryEn(), profile.postalCodeEn(), profile.phoneEn(), profile.emailEn()),
                        open.verifyEmailEnabled());
                }));
        });
    }
}
