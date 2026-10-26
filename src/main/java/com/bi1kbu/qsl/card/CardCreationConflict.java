package com.bi1kbu.qsl.card;

import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

/** Stable reason for a preview becoming invalid before a card is saved. */
public final class CardCreationConflict extends ResponseStatusException {
    public enum Reason { QSO_CHANGED, QSO_UNAVAILABLE, STOCK_CHANGED, STOCK_UNAVAILABLE }

    private final Reason reasonCode;

    public CardCreationConflict(Reason reasonCode, String message) {
        this(HttpStatus.CONFLICT, reasonCode, message);
    }

    public CardCreationConflict(HttpStatus status, Reason reasonCode, String message) {
        super(status, message);
        this.reasonCode = reasonCode;
    }

    public Reason reasonCode() { return reasonCode; }
}
