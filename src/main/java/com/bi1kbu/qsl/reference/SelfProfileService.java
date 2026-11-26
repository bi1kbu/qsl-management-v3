package com.bi1kbu.qsl.reference;

import com.bi1kbu.qsl.api.InputText;
import com.bi1kbu.qsl.security.SelfProfileAccounts.Account;
import java.util.function.Function;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Mono;

/** Approved-account contact maintenance; never enters the operator-only reference service routes. */
@Component
public class SelfProfileService {
    private final ReferenceOperations operations;
    private final ProfileClaimService claims;
    private final SharedProfileService profiles;
    private final ReferenceAudit audit;
    public SelfProfileService(ReferenceOperations operations, ProfileClaimService claims, SharedProfileService profiles, ReferenceAudit audit) {
        this.operations = operations; this.claims = claims; this.profiles = profiles; this.audit = audit;
    }
    public Mono<SelfProfileModels.Profile> get(Account account, String claimId) { return authorized(account, claimId, Mono::just); }
    public Mono<SelfProfileModels.Profile> email(Account account, String claimId, SelfProfileModels.Email input) {
        return authorized(account, claimId, profile -> {
            if (input == null) { throw InputText.invalid("须提供邮箱更正内容"); }
            return profiles.selfEmail(account.username(), profile, input.version(), input.email());
        });
    }
    public Mono<SelfProfileModels.Profile> candidate(Account account, String claimId, String candidateId, SelfProfileModels.CandidateInput input) {
        return authorized(account, claimId, profile -> {
            if (input == null) { throw InputText.invalid("须提供QTH或网格内容"); }
            return profiles.selfCandidate(account.username(), profile, candidateId,
                new ReferenceModels.CandidateInput(input.version(), input.field(), input.value(), null));
        });
    }
    public Mono<SelfProfileModels.Profile> candidateState(Account account, String claimId, String candidateId, ReferenceModels.State input) {
        return authorized(account, claimId, profile -> {
            if (input == null) { throw InputText.invalid("须提供当前资料版本和停用状态"); }
            return profiles.selfCandidateState(account.username(), profile, candidateId, input);
        });
    }
    public Mono<SelfProfileModels.Profile> address(Account account, String claimId, String addressId, SelfProfileModels.AddressInput input) {
        return authorized(account, claimId, profile -> {
            if (input == null) { throw InputText.invalid("须提供完整地址组内容"); }
            return profiles.selfAddress(account.username(), profile, addressId, new ReferenceModels.AddressInput(input.version(),
                input.recipient(), input.country(), input.address(), input.postalCode(), input.phone(), input.email(), input.instructions(), null, null));
        });
    }
    public Mono<SelfProfileModels.Profile> addressState(Account account, String claimId, String addressId, ReferenceModels.State input) {
        return authorized(account, claimId, profile -> {
            if (input == null) { throw InputText.invalid("须提供当前地址版本和停用状态"); }
            return profiles.selfAddressState(account.username(), profile, addressId, input);
        });
    }
    public Mono<SelfProfileModels.Profile> defaultAddress(Account account, String claimId, ReferenceModels.DefaultAddress input) {
        return authorized(account, claimId, profile -> {
            if (input == null) { throw InputText.invalid("须提供当前资料版本和默认地址"); }
            return profiles.selfDefaultAddress(account.username(), profile, input);
        });
    }
    public Mono<SelfProfileModels.Profile> retryAudit(Account account, String claimId) { return authorized(account, claimId, audit::finish); }
    private Mono<SelfProfileModels.Profile> authorized(Account account, String claimId, Function<SharedProfile, Mono<SharedProfile>> action) {
        return operations.run(() -> claims.requireProfileWithinGate(account, claimId).flatMap(action)
            .map(profile -> SelfProfileModels.Profile.from(claimId, profile)));
    }
}
