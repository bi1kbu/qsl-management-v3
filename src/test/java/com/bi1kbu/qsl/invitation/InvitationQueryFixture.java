package com.bi1kbu.qsl.invitation;

import java.util.Objects;
import run.halo.app.extension.ListOptions;

/** Evaluates the actual invitation index query so test stores do not return excluded records. */
public final class InvitationQueryFixture {
    private InvitationQueryFixture() { }

    public static boolean matches(ListOptions options, RegistrationInvitation invitation) {
        return matches(options.getFieldSelector().query(), invitation);
    }

    private static boolean matches(Object query, RegistrationInvitation invitation) {
        return switch (query.getClass().getSimpleName()) {
            case "And", "AndCondition" -> matches(part(query, "left"), invitation)
                && matches(part(query, "right"), invitation);
            case "OrCondition" -> matches(part(query, "left"), invitation)
                || matches(part(query, "right"), invitation);
            case "EqualCondition" -> Objects.equals(index(invitation, (String) part(query, "indexName")), part(query, "key"));
            case "GreaterThanCondition" -> {
                Object indexed = index(invitation, (String) part(query, "indexName"));
                long boundary = ((Number) part(query, "lowerBound")).longValue();
                long actual = ((Number) indexed).longValue();
                yield (boolean) part(query, "inclusive") ? actual >= boundary : actual > boundary;
            }
            default -> throw new AssertionError("Unsupported invitation query: " + query.getClass().getSimpleName());
        };
    }

    private static Object index(RegistrationInvitation value, String name) {
        return switch (name) {
            case "spec.sponsor.username" -> value.getSpec().sponsor().username();
            case "spec.sponsor.createdAt" -> value.getSpec().sponsor().createdAt().toString();
            case "unused" -> Boolean.toString(value.getUsedAt() == null && value.getRevokedAt() == null);
            case "expiresAtEpochMilli" -> value.getSpec().expiresAt().toEpochMilli();
            case "pendingAudit.action" -> value.getPendingAudit() == null ? null : value.getPendingAudit().action();
            default -> throw new AssertionError("Unsupported invitation index: " + name);
        };
    }

    private static Object part(Object condition, String name) {
        // Halo 2.23 query records expose record accessors but their classes are package-private.
        // Keep this inspection confined to the test storage adapter, not production code.
        try {
            var accessor = condition.getClass().getDeclaredMethod(name);
            accessor.setAccessible(true);
            return accessor.invoke(condition);
        } catch (ReflectiveOperationException failure) {
            throw new AssertionError("Cannot evaluate invitation query condition", failure);
        }
    }
}
