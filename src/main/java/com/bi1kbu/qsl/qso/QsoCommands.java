package com.bi1kbu.qsl.qso;

import com.bi1kbu.qsl.api.IntegerInput;

public final class QsoCommands {
    private QsoCommands() {
    }

    public record ChangeActivity(
        @tools.jackson.databind.annotation.JsonDeserialize(using = IntegerInput.class) Long version,
        String activityId) {
    }

    public record AllowCard(
        @tools.jackson.databind.annotation.JsonDeserialize(using = IntegerInput.class) Long version) {
    }

    public record Delete(
        @tools.jackson.databind.annotation.JsonDeserialize(using = IntegerInput.class) Long version) {
    }
}
