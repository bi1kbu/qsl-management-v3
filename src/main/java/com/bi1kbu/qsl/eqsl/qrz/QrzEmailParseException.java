package com.bi1kbu.qsl.eqsl.qrz;

/** Does not retain remote response bodies, session keys or invalid email values. */
public final class QrzEmailParseException extends IllegalArgumentException {
    private final Reason reason;

    public QrzEmailParseException(Reason reason) {
        super(switch (reason) {
            case INVALID_RESPONSE -> "QRZ response is malformed or does not match the expected structure";
            case LOGIN_REQUIRED -> "QRZ login is required";
            case ACCESS_RESTRICTED -> "QRZ access is restricted or requires verification";
            case REMOTE_ERROR -> "QRZ returned an error";
            case RESOURCE_LIMIT -> "QRZ content exceeds the supported extraction limits";
        });
        this.reason = reason;
    }

    public Reason reason() {
        return reason;
    }

    public enum Reason { INVALID_RESPONSE, LOGIN_REQUIRED, ACCESS_RESTRICTED, REMOTE_ERROR, RESOURCE_LIMIT }
}
