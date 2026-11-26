package com.bi1kbu.qsl.eqsl.mail;

import jakarta.mail.MessagingException;
import jakarta.mail.SendFailedException;
import java.util.ArrayDeque;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.Locale;

/** Optional provider adaptation; Jakarta Mail remains the only compile-time mail dependency. */
final class AngusSmtpReply {
    private static final String SEND_FAILURE = "org.eclipse.angus.mail.smtp.SMTPSendFailedException";
    private static final String ADDRESS_FAILURE = "org.eclipse.angus.mail.smtp.SMTPAddressFailedException";
    private AngusSmtpReply() { }

    static Integer explicitRejection(Throwable failure) {
        // Verified Angus 2.0.5 public exception contract. No response-string parsing or event inference.
        // https://github.com/eclipse-ee4j/angus-mail/blob/2.0.5/providers/smtp/src/main/java/org/eclipse/angus/mail/smtp/SMTPSendFailedException.java
        var seen = Collections.newSetFromMap(new IdentityHashMap<Throwable, Boolean>());
        var remaining = new ArrayDeque<Throwable>();
        remaining.add(failure);
        Integer rejection = null;
        boolean acceptanceEvidence = false;
        while (!remaining.isEmpty()) {
            Throwable current = remaining.removeFirst();
            if (!seen.add(current)) { continue; }
            if (seen.size() > 64) { return null; }
            if (current instanceof SendFailedException sent && sent.getValidSentAddresses() != null
                && sent.getValidSentAddresses().length != 0) { acceptanceEvidence = true; }
            Reply reply = reply(current);
            if (reply != null) {
                String command = reply.command().strip().toUpperCase(Locale.ROOT);
                if (command.equals(".") && reply.code() >= 200 && reply.code() <= 299) { acceptanceEvidence = true; }
                if (reply.code() >= 400 && reply.code() <= 599 && (command.equals(".") || command.equals("DATA")
                    || command.startsWith("MAIL FROM:") || command.startsWith("RCPT TO:"))) {
                    rejection = reply.code();
                }
            }
            if (current instanceof MessagingException messaging && messaging.getNextException() != null) {
                remaining.add(messaging.getNextException());
            }
            if (current.getCause() != null) { remaining.add(current.getCause()); }
        }
        return acceptanceEvidence ? null : rejection;
    }

    private static Reply reply(Throwable error) {
        for (Class<?> type = error.getClass(); type != null; type = type.getSuperclass()) {
            if (!type.getName().equals(SEND_FAILURE) && !type.getName().equals(ADDRESS_FAILURE)) { continue; }
            try {
                Object code = type.getMethod("getReturnCode").invoke(error);
                Object command = type.getMethod("getCommand").invoke(error);
                return code instanceof Integer number && command instanceof String text ? new Reply(number, text) : null;
            } catch (ReflectiveOperationException | SecurityException failure) {
                // An unavailable provider contract cannot prove rejection; preserve UNKNOWN at the boundary.
                return null;
            }
        }
        return null;
    }

    private record Reply(int code, String command) { }
}
