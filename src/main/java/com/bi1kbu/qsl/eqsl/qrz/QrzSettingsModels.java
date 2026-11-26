package com.bi1kbu.qsl.eqsl.qrz;

import com.bi1kbu.qsl.api.IntegerInput;
import com.fasterxml.jackson.annotation.JsonInclude;
import java.time.Instant;
import tools.jackson.databind.annotation.JsonDeserialize;

public final class QrzSettingsModels {
    private QrzSettingsModels() { }
    public enum Method { XML, WEB }
    public enum Action { KEEP, REPLACE, CLEAR }
    public record XmlChange(Action action, String username, String password) {
        @Override public String toString() { return "XmlChange[redacted]"; }
    }
    public record WebChange(Action action, String cookie) {
        @Override public String toString() { return "WebChange[redacted]"; }
    }
    public record Update(@JsonDeserialize(using = IntegerInput.class) Long version, String businessRevision,
                         Method method, XmlChange xml, WebChange web) {
        @Override public String toString() { return "QrzUpdate[redacted]"; }
    }
    @JsonInclude(JsonInclude.Include.ALWAYS)
    public record View(String callsignId, Long version, String businessRevision, Method method,
                       boolean xmlConfigured, String xmlUsername, boolean webConfigured,
                       String updatedBy, Instant updatedAt, boolean auditPending) { }
    public record Query(String callsign) { }
    public record QueryResult(String callsign, Method method, QrzEmailCandidates candidates) { }
}
