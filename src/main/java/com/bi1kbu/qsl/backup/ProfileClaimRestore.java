package com.bi1kbu.qsl.backup;

import com.bi1kbu.qsl.api.RequestIdentity;
import com.bi1kbu.qsl.reference.ProfileClaim;
import java.util.HashMap;
import run.halo.app.extension.Extension;

/** A restore can release a mismatched claim but never reattach it on a later retry. */
final class ProfileClaimRestore {
    private static final String DETACHED = "qsl-management/restored-claim-detached";
    private ProfileClaimRestore() { }

    static boolean detached(Extension value, BackupJob job) {
        return value != null && value.getMetadata().getAnnotations() != null
            && job.getMetadata().getName().equals(value.getMetadata().getAnnotations().get(DETACHED));
    }
    static void normalize(ProfileClaim claim, BackupJob job, boolean matches) {
        if (matches || claim.getState() != ProfileClaim.State.APPROVED) { return; }
        claim.setState(ProfileClaim.State.REVOKED); claim.setReviewedBy(job.getSpec().actor());
        claim.setReviewedAt(job.getSpec().createdAt());
        claim.setReviewReason("备份恢复时账号身份不匹配，认领已解除；请使用当前账号重新申请认领");
        claim.setDecisionReceipt(null);
        claim.setBusinessRevision(RequestIdentity.digest("restore-claim", job.getMetadata().getName(), claim.getBusinessRevision()));
        // Pending original audit is historical evidence and is retained, never changed into a new approval.
        var annotations = claim.getMetadata().getAnnotations() == null ? new HashMap<String, String>()
            : new HashMap<>(claim.getMetadata().getAnnotations());
        annotations.put(DETACHED, job.getMetadata().getName()); claim.getMetadata().setAnnotations(annotations);
    }
}
