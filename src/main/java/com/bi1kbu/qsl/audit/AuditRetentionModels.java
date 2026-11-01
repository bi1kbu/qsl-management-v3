package com.bi1kbu.qsl.audit;

import com.bi1kbu.qsl.api.InputText;
import com.bi1kbu.qsl.api.IntegerInput;
import com.fasterxml.jackson.annotation.JsonInclude;
import java.time.Instant;
import java.time.LocalDate;
import tools.jackson.databind.annotation.JsonDeserialize;

public final class AuditRetentionModels {
    private AuditRetentionModels() { }

    public enum Mode { FOREVER, DAYS }

    @JsonInclude(JsonInclude.Include.ALWAYS)
    public record Policy(Mode mode, @JsonDeserialize(using = IntegerInput.class) Long days) {
        public Integer retentionDays() {
            if (mode == null) { throw InputText.invalid("请选择永久保留或按天保留"); }
            if (mode == Mode.FOREVER) {
                if (days != null) { throw InputText.invalid("永久保留时不填写天数"); }
                return null;
            }
            if (days == null || days < 1 || days > Integer.MAX_VALUE) {
                throw InputText.invalid("保留天数须为1至2147483647的整数");
            }
            return days.intValue();
        }
    }

    public record Edit(@JsonDeserialize(using = IntegerInput.class) Long version,
                       LocalDate previewDate, Policy policy) { }

    public record CleanupRequest(@JsonDeserialize(using = IntegerInput.class) Long version) { }

    @JsonInclude(JsonInclude.Include.ALWAYS)
    public record View(long version, Policy policy, LocalDate today, LocalDate keepFrom,
                       String updatedBy, Instant updatedAt, boolean auditPending,
                       AuditRetention.Cleanup lastCleanup) { }

    @JsonInclude(JsonInclude.Include.ALWAYS)
    public record Preview(long version, Policy policy, LocalDate today, LocalDate keepFrom,
                          long expiredDocuments) { }

    public static Policy policy(Integer days) {
        return days == null ? new Policy(Mode.FOREVER, null) : new Policy(Mode.DAYS, days.longValue());
    }

    public static LocalDate keepFrom(Integer days, LocalDate today) {
        if (days == null) { return null; }
        var from = today.minusDays(days.longValue() - 1);
        if (from.getYear() < 0) {
            throw InputText.invalid("保留起始日期不能早于0000-01-01；长期保留请选择永久保留");
        }
        return from;
    }
}
