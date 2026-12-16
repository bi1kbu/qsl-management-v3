package com.bi1kbu.qsl.eqsl.mail;

import jakarta.mail.MessagingException;
import jakarta.mail.Session;
import jakarta.mail.Transport;
import jakarta.mail.internet.MimeMessage;
import java.time.Instant;
import java.util.Objects;

/** One explicit blocking attempt. No retries, background execution, persistence, or HTTP entry point. */
public final class EqslSmtpSender {
    private final TransportFactory transports;
    private final EqslMimeComposer composer = new EqslMimeComposer();

    public EqslSmtpSender() { this(session -> session.getTransport("smtp")); }
    EqslSmtpSender(TransportFactory transports) { this.transports = Objects.requireNonNull(transports); }

    public Result send(EqslMailConfiguration.Configuration configuration, Delivery delivery) {
        return sendOnce(configuration, session -> composer.compose(session, configuration.senderAddress(), configuration.displayName(),
            delivery.recipientAddress, delivery.subject, delivery.body, delivery.fileName, delivery.png));
    }

    public Result sendText(EqslMailConfiguration.Configuration configuration, PlainTextDelivery delivery) {
        return sendOnce(configuration, session -> composer.composeText(session, configuration.senderAddress(), configuration.displayName(),
            delivery.recipientAddress, delivery.subject, delivery.body));
    }

    private Result sendOnce(EqslMailConfiguration.Configuration configuration, MessagePreparation preparation) {
        Transport transport = null;
        Phase phase = Phase.PREPARATION;
        Result result;
        boolean closeFailed = false;
        try {
            Session session = configuration.session();
            var message = preparation.compose(session);
            var recipients = message.getAllRecipients();
            transport = transports.create(session);
            phase = Phase.CONNECTION;
            transport.connect(configuration.host(), configuration.port(), configuration.username(), configuration.password());
            phase = Phase.SENDING;
            transport.sendMessage(message, recipients);
            // Angus finishData requires the final 250 before sendMessage can return normally.
            // A later QUIT/close error cannot erase that server acceptance.
            result = new Result(Outcome.ACCEPTED, Reason.SERVER_ACCEPTED, null, Instant.now(), false);
        } catch (Exception failure) {
            if (phase == Phase.SENDING) {
                Integer rejection = AngusSmtpReply.explicitRejection(failure);
                result = rejection == null
                    ? new Result(Outcome.UNKNOWN, Reason.SEND_OUTCOME_UNKNOWN, null, null, false)
                    : new Result(Outcome.FAILED, Reason.SMTP_REJECTED, rejection, null, false);
            } else {
                result = new Result(Outcome.FAILED, phase == Phase.PREPARATION
                    ? Reason.PREPARATION_FAILED : Reason.CONNECTION_FAILED, null, null, false);
            }
            // SMTP exceptions frequently contain addresses, account names, and raw replies; never retain them.
        } finally {
            if (transport != null) {
                try { transport.close(); }
                catch (Exception failure) { closeFailed = true; }
            }
        }
        return new Result(result.outcome(), result.reason(), result.smtpCode(), result.acceptedAt(), closeFailed);
    }

    public enum Outcome { ACCEPTED, FAILED, UNKNOWN }
    public enum Reason { SERVER_ACCEPTED, PREPARATION_FAILED, CONNECTION_FAILED, SMTP_REJECTED, SEND_OUTCOME_UNKNOWN }
    public record Result(Outcome outcome, Reason reason, Integer smtpCode, Instant acceptedAt, boolean closeFailed) { }
    private enum Phase { PREPARATION, CONNECTION, SENDING }

    /** Sensitive input intentionally has no generated toString or public credential-bearing object graph. */
    public static final class Delivery {
        private final String recipientAddress;
        private final String subject;
        private final String body;
        private final String fileName;
        private final byte[] png;

        public Delivery(String recipientAddress, String subject, String body, String fileName, byte[] png) {
            this.recipientAddress = recipientAddress; this.subject = subject; this.body = body; this.fileName = fileName;
            this.png = png == null ? null : png.clone();
        }

        @Override public String toString() { return "EqslDelivery[redacted]"; }
    }

    /** Plain business notifications intentionally carry neither attachments nor printable private fields. */
    public static final class PlainTextDelivery {
        private final String recipientAddress;
        private final String subject;
        private final String body;

        public PlainTextDelivery(String recipientAddress, String subject, String body) {
            this.recipientAddress = recipientAddress; this.subject = subject; this.body = body;
        }

        @Override public String toString() { return "PlainTextDelivery[redacted]"; }
    }

    @FunctionalInterface
    private interface MessagePreparation { MimeMessage compose(Session session) throws Exception; }

    @FunctionalInterface
    interface TransportFactory { Transport create(Session session) throws MessagingException; }
}
