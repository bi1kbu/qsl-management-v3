package com.bi1kbu.qsl.application;

import com.bi1kbu.qsl.api.RequestIdentity;
import java.util.HashMap;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

/** References conceal storage IDs. They grant no access and are always resolved in an explicit instance. */
public final class PublicReferences {
    private PublicReferences() { }

    public static String qso(String scope, String id, String revision) {
        return revision == null || revision.isBlank() ? null
            : RequestIdentity.digest("public-qso-v1", scope, id, revision);
    }

    public static String design(String scope, String id) {
        return RequestIdentity.digest("public-design-v1", scope, id);
    }

    static boolean valid(String value) { return value != null && value.matches("[0-9a-f]{64}"); }

    /** A response retry resolves against the original snapshot, even after source edits, deletion or closure. */
    static ApplicationSubmission replay(CardApplication saved, PublicModels.Submission input) {
        String scope = saved.getSpec().callsignId();
        var designs = new HashMap<String, String>();
        var qsos = new HashMap<String, String>();
        for (var choice : saved.getSpec().selections()) {
            designs.put(design(scope, choice.designId()), choice.designId());
            String ref = qso(scope, choice.qsoId(), choice.qsoRevision());
            if (ref != null) { qsos.put(ref, choice.qsoId()); }
        }
        return input.command(input.selections().stream().map(choice -> {
            String design = designs.get(choice.designRef());
            String qso = input.kind() == CardApplication.Kind.QSL ? qsos.get(choice.qsoRef()) : null;
            if (design == null || input.kind() == CardApplication.Kind.QSL && qso == null) {
                throw new ResponseStatusException(HttpStatus.CONFLICT, "此请求编号已使用，不能覆盖原申请");
            }
            return new ApplicationSubmission.Selection(qso, design);
        }).toList());
    }
}
