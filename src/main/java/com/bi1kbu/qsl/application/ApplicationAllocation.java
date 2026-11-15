package com.bi1kbu.qsl.application;

import com.bi1kbu.qsl.cardbuild.CardBuildTask;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.UUID;

/** One reserved physical card. The original grouping does not change with later design edits. */
public record ApplicationAllocation(int number, String cardDesignId, List<CardBuildTask.QsoHint> qsos) {
    public ApplicationAllocation { qsos = List.copyOf(qsos); }

    public String commandId(String applicationId) {
        return UUID.nameUUIDFromBytes((applicationId + ":card:" + number)
            .getBytes(StandardCharsets.UTF_8)).toString();
    }
}
