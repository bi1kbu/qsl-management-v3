package com.bi1kbu.qsl.qso;

import com.bi1kbu.qsl.api.RequestIdentity;

/** User-selected source namespace and opaque record identifier; never inferred from QSO facts. */
public record SourceIdentity(String library, String field, String recordId) {
    public String key(String callsignId) {
        return RequestIdentity.digest(callsignId, library, recordId);
    }
}
