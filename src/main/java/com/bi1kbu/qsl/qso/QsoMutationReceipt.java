package com.bi1kbu.qsl.qso;

import java.util.List;

/** Small command receipt saved atomically with current facts, not a historical QSO snapshot. */
public record QsoMutationReceipt(String commandId, String digest, List<String> changedFields) {
    public QsoMutationReceipt { changedFields = List.copyOf(changedFields); }
}
