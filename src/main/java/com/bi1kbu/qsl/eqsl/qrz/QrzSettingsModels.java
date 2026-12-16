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
    public record Update(@JsonDeserialize(using = IntegerInput.class) Long version, String businessRevision,
                         Method method, XmlChange xml) {
        @Override public String toString() { return "QrzUpdate[redacted]"; }
    }
    public enum WebAction { COOKIE, LOGIN, CLEAR, BATCH_INTERVAL }
    public record WebUpdate(@JsonDeserialize(using = IntegerInput.class) Long version, String businessRevision,
                            WebAction action, String username, String password, String cookie,
                            @JsonDeserialize(using = IntegerInput.class) Long batchIntervalSeconds) {
        @Override public String toString() { return "QrzWebUpdate[redacted]"; }
    }
    @JsonInclude(JsonInclude.Include.ALWAYS)
    public record View(Long version, String businessRevision, Method method, boolean xmlConfigured, String xmlUsername,
                       String updatedBy, Instant updatedAt, boolean auditPending) { }
    @JsonInclude(JsonInclude.Include.ALWAYS)
    public record WebView(Long version, String businessRevision, Method method, boolean webConfigured,
                          boolean xmlAvailable, Instant updatedAt, boolean auditPending, long batchIntervalSeconds) { }
    public record Query(String callsign) { }
    public record QueryResult(String callsign, Method method, QrzEmailCandidates candidates,
                              QrzProfileDetails profile) { }
}
