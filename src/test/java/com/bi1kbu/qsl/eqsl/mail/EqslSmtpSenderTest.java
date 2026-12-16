package com.bi1kbu.qsl.eqsl.mail;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import jakarta.mail.Address;
import jakarta.mail.AuthenticationFailedException;
import jakarta.mail.Message;
import jakarta.mail.MessagingException;
import jakarta.mail.NoSuchProviderException;
import jakarta.mail.SendFailedException;
import jakarta.mail.Session;
import jakarta.mail.Transport;
import jakarta.mail.URLName;
import jakarta.mail.event.TransportEvent;
import jakarta.mail.internet.InternetAddress;
import jakarta.mail.internet.MimeMessage;
import jakarta.mail.internet.MimeMultipart;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import javax.imageio.ImageIO;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import reactor.core.publisher.Mono;
import run.halo.app.extension.ReactiveExtensionClient;
import run.halo.app.extension.Secret;
import tools.jackson.databind.json.JsonMapper;

class EqslSmtpSenderTest {
    private EqslMailConfiguration.Configuration configuration;
    private byte[] png;
    private FakeTransport transport;
    private EqslSmtpSender sender;

    @BeforeEach
    void setUp() throws Exception {
        var client = mock(ReactiveExtensionClient.class);
        var secret = new Secret();
        var fields = EqslMailConfigurationTest.fields(); fields.put("displayName", "中文电台"); fields.put("sender", "from@example.invalid");
        secret.setStringData(Map.of("default-email-notifier.json", JsonMapper.builder().build().writeValueAsString(Map.of("sender", fields))));
        when(client.fetch(Secret.class, "notifier-setting-secret")).thenReturn(Mono.just(secret));
        configuration = new EqslMailConfiguration(client).load().block();
        var output = new ByteArrayOutputStream();
        ImageIO.write(new BufferedImage(8, 6, BufferedImage.TYPE_INT_RGB), "png", output); png = output.toByteArray();
        sender = new EqslSmtpSender(session -> { transport = new FakeTransport(session); return transport; });
    }

    @Test
    void normalReturnIsAcceptedWithOneRecipientSystemSenderAndExactPng() throws Exception {
        Instant before = Instant.now();
        var result = sender.send(configuration, delivery());
        assertThat(result.outcome()).isEqualTo(EqslSmtpSender.Outcome.ACCEPTED);
        assertThat(result.reason()).isEqualTo(EqslSmtpSender.Reason.SERVER_ACCEPTED);
        assertThat(result.acceptedAt()).isBetween(before, Instant.now());
        assertThat(result.smtpCode()).isNull(); assertThat(result.closeFailed()).isFalse();
        assertThat(transport.steps).containsExactly("connect", "send", "close");
        assertThat(transport.host).isEqualTo("smtp.example.invalid");
        assertThat(transport.port).isEqualTo(465);
        assertThat(transport.username).isEqualTo("account@example.invalid");
        assertThat(transport.password).isEqualTo("SYNTHETIC_SECRET_VALUE");
        assertThat(transport.recipients).hasSize(1);
        assertThat(((InternetAddress) transport.recipients[0]).getAddress()).isEqualTo("to@example.invalid");
        var from = (InternetAddress) transport.message.getFrom()[0];
        assertThat(from.getAddress()).isEqualTo("from@example.invalid"); assertThat(from.getPersonal()).isEqualTo("中文电台");
        assertThat(transport.message.getSubject()).isEqualTo("通联确认");
        var content = (MimeMultipart) transport.message.getContent();
        assertThat(content.getBodyPart(0).getContent()).isEqualTo("感谢通联\n73");
        assertThat(content.getBodyPart(1).getInputStream().readAllBytes()).containsExactly(png);
    }

    @Test
    void plainTextSubmissionIsOneAttemptAndCloseFailureCannotEraseAcceptance() throws Exception {
        use(null, null, new MessagingException("synthetic close failure"));
        var delivery = new EqslSmtpSender.PlainTextDelivery("to@example.invalid", "收卡回执", "已收到 R-000007\n73");
        var result = sender.sendText(configuration, delivery);
        assertThat(result.outcome()).isEqualTo(EqslSmtpSender.Outcome.ACCEPTED);
        assertThat(result.reason()).isEqualTo(EqslSmtpSender.Reason.SERVER_ACCEPTED);
        assertThat(result.acceptedAt()).isNotNull();
        assertThat(result.closeFailed()).isTrue();
        assertThat(transport.steps).containsExactly("connect", "send", "close");
        assertThat(transport.message.isMimeType("text/plain")).isTrue();
        assertThat(transport.message.getContent()).isEqualTo("已收到 R-000007\n73");
        assertThat(transport.message.getSubject()).isEqualTo("收卡回执");
        assertThat(transport.recipients).hasSize(1);
        assertThat(((InternetAddress) transport.recipients[0]).getAddress()).isEqualTo("to@example.invalid");
        assertThat(((InternetAddress) transport.message.getFrom()[0]).getAddress()).isEqualTo("from@example.invalid");
        assertThat(delivery.toString()).isEqualTo("PlainTextDelivery[redacted]");
    }

    @ParameterizedTest
    @ValueSource(strings = {"CONNECTION", "REJECTION", "UNKNOWN"})
    void plainTextFailuresNeverRetryOrCreateASecondTransport(String phase) throws Exception {
        var attempts = new AtomicInteger();
        Exception rejection = sendFailure("DATA", 550, null, null);
        sender = new EqslSmtpSender(session -> {
            attempts.incrementAndGet();
            transport = new FakeTransport(session);
            if (phase.equals("CONNECTION")) { transport.connectFailure = new AuthenticationFailedException("synthetic"); }
            else { transport.sendFailure = phase.equals("REJECTION") ? rejection : new MessagingException("connection lost"); }
            return transport;
        });
        var result = sender.sendText(configuration, new EqslSmtpSender.PlainTextDelivery("to@example.invalid", "纸卡通知", "73"));
        assertThat(attempts).hasValue(1);
        assertThat(result.outcome()).isEqualTo(phase.equals("UNKNOWN") ? EqslSmtpSender.Outcome.UNKNOWN : EqslSmtpSender.Outcome.FAILED);
        if (phase.equals("CONNECTION")) { assertThat(transport.steps).containsExactly("connect", "close"); }
        else { assertThat(transport.steps).containsExactly("connect", "send", "close"); }
    }

    @Test
    void invalidPlainTextHeaderFailsBeforeAnyTransportIsCreated() {
        var result = sender.sendText(configuration,
            new EqslSmtpSender.PlainTextDelivery("to@example.invalid", "subject\r\nBcc: private@example.invalid", "73"));
        assertThat(result.outcome()).isEqualTo(EqslSmtpSender.Outcome.FAILED);
        assertThat(result.reason()).isEqualTo(EqslSmtpSender.Reason.PREPARATION_FAILED);
        assertThat(transport).isNull();
        assertThat(result.toString()).doesNotContain("private@example.invalid");
    }

    @Test
    void closeFailureNeverErasesAcceptanceAndSensitiveInputsHaveRedactedRepresentations() {
        use(null, null, new MessagingException("SYNTHETIC_SECRET_VALUE account@example.invalid"));
        var result = sender.send(configuration, delivery());
        assertThat(result.outcome()).isEqualTo(EqslSmtpSender.Outcome.ACCEPTED);
        assertThat(result.acceptedAt()).isNotNull(); assertThat(result.closeFailed()).isTrue();
        assertThat(transport.steps).containsExactly("connect", "send", "close");
        assertThat(result.toString()).doesNotContain("SYNTHETIC_SECRET_VALUE", "example.invalid");
        assertThat(delivery().toString()).isEqualTo("EqslDelivery[redacted]");
    }

    @Test
    void connectionFailureIsDefiniteFailureAndAlwaysAttemptsClose() {
        use(new AuthenticationFailedException("SYNTHETIC_SECRET_VALUE account@example.invalid"), null,
            new MessagingException("close also failed"));
        var result = sender.send(configuration, delivery());
        assertThat(result.outcome()).isEqualTo(EqslSmtpSender.Outcome.FAILED);
        assertThat(result.reason()).isEqualTo(EqslSmtpSender.Reason.CONNECTION_FAILED);
        assertThat(result.acceptedAt()).isNull(); assertThat(result.closeFailed()).isTrue();
        assertThat(transport.steps).containsExactly("connect", "close");
        assertThat(result.toString()).doesNotContain("SYNTHETIC_SECRET_VALUE", "example.invalid");
    }

    @Test
    void preparationAndProviderFailureNeverConnectOrAttemptSend() {
        var created = new AtomicBoolean();
        var isolated = new EqslSmtpSender(session -> { created.set(true); throw new NoSuchProviderException("secret provider detail"); });
        var invalid = isolated.send(configuration, new EqslSmtpSender.Delivery("a@example.invalid,b@example.invalid",
            "subject", "", "card.png", png));
        assertThat(invalid.outcome()).isEqualTo(EqslSmtpSender.Outcome.FAILED);
        assertThat(invalid.reason()).isEqualTo(EqslSmtpSender.Reason.PREPARATION_FAILED);
        assertThat(created).isFalse();
        var missing = isolated.send(configuration, delivery());
        assertThat(created).isTrue();
        assertThat(missing.reason()).isEqualTo(EqslSmtpSender.Reason.PREPARATION_FAILED);
        assertThat(missing.closeFailed()).isFalse();
        assertThat(missing.toString()).doesNotContain("secret provider detail");
    }

    @ParameterizedTest
    @CsvSource({"MAIL FROM:<from@example.invalid>,550", "DATA,451", ".,552"})
    void explicitAngusMessageRejectionIsFailed(String command, int code) throws Exception {
        use(null, sendFailure(command, code, null, null), null);
        var result = sender.send(configuration, delivery());
        assertThat(result.outcome()).isEqualTo(EqslSmtpSender.Outcome.FAILED);
        assertThat(result.reason()).isEqualTo(EqslSmtpSender.Reason.SMTP_REJECTED);
        assertThat(result.smtpCode()).isEqualTo(code);
        assertThat(result.acceptedAt()).isNull();
        assertThat(transport.steps).containsExactly("connect", "send", "close");
    }

    @Test
    void explicitRecipientRejectionInsideJakartaNextExceptionIsFailed() throws Exception {
        var address = new InternetAddress("to@example.invalid");
        var rejected = (MessagingException) Class.forName("org.eclipse.angus.mail.smtp.SMTPAddressFailedException")
            .getConstructor(InternetAddress.class, String.class, int.class, String.class)
            .newInstance(address, "RCPT TO:<to@example.invalid>", 550, "SYNTHETIC_SECRET_VALUE");
        use(null, new SendFailedException("addresses rejected", rejected, null, null, new Address[] {address}), null);
        var result = sender.send(configuration, delivery());
        assertThat(result.outcome()).isEqualTo(EqslSmtpSender.Outcome.FAILED);
        assertThat(result.smtpCode()).isEqualTo(550);
    }

    @Test
    void lostDataReplyAndNotDeliveredEventRemainUnknown() {
        use(null, new MessagingException("550 response in untrusted exception text", new IOException("connection lost")), null);
        var result = sender.send(configuration, delivery());
        assertThat(result.outcome()).isEqualTo(EqslSmtpSender.Outcome.UNKNOWN);
        assertThat(result.reason()).isEqualTo(EqslSmtpSender.Reason.SEND_OUTCOME_UNKNOWN);
        assertThat(result.smtpCode()).isNull(); assertThat(result.acceptedAt()).isNull();
        assertThat(transport.steps).containsExactly("connect", "send", "close");
    }

    @Test
    void unsentAddressArrayAloneDoesNotProveFailure() throws Exception {
        use(null, new SendFailedException("MESSAGE_NOT_DELIVERED", null, null,
            new Address[] {new InternetAddress("to@example.invalid")}, null), null);
        assertThat(sender.send(configuration, delivery()).outcome()).isEqualTo(EqslSmtpSender.Outcome.UNKNOWN);
    }

    @Test
    void exceptionContaining250OrConflictingAcceptanceNeverBecomesSuccessOrDefiniteFailure() throws Exception {
        use(null, sendFailure(".", 250, null, null), null);
        assertThat(sender.send(configuration, delivery()).outcome()).isEqualTo(EqslSmtpSender.Outcome.UNKNOWN);
        var accepted = new Address[] {new InternetAddress("to@example.invalid")};
        use(null, sendFailure("DATA", 550, null, accepted), null);
        assertThat(sender.send(configuration, delivery()).outcome()).isEqualTo(EqslSmtpSender.Outcome.UNKNOWN);
        use(null, sendFailure(".", 250, sendFailure("DATA", 550, null, null), null), null);
        assertThat(sender.send(configuration, delivery()).outcome()).isEqualTo(EqslSmtpSender.Outcome.UNKNOWN);
        use(null, sendFailure("QUIT", 550, null, null), null);
        assertThat(sender.send(configuration, delivery()).outcome()).isEqualTo(EqslSmtpSender.Outcome.UNKNOWN);
    }

    @Test
    void unknownRuntimeFailureAndCloseFailurePreserveUnknownWithoutExceptionData() {
        use(null, new IllegalStateException("SYNTHETIC_SECRET_VALUE account@example.invalid"), new MessagingException("close"));
        var result = sender.send(configuration, delivery());
        assertThat(result.outcome()).isEqualTo(EqslSmtpSender.Outcome.UNKNOWN);
        assertThat(result.closeFailed()).isTrue();
        assertThat(result.toString()).doesNotContain("SYNTHETIC_SECRET_VALUE", "example.invalid");
    }

    private void use(Exception connecting, Exception sending, Exception closing) {
        sender = new EqslSmtpSender(session -> {
            transport = new FakeTransport(session);
            transport.connectFailure = connecting; transport.sendFailure = sending; transport.closeFailure = closing;
            return transport;
        });
    }

    private EqslSmtpSender.Delivery delivery() {
        return new EqslSmtpSender.Delivery("to@example.invalid", "通联确认", "感谢通联\n73", "电子卡.png", png);
    }

    private static MessagingException sendFailure(String command, int code, Exception next, Address[] sent) throws Exception {
        return (MessagingException) Class.forName("org.eclipse.angus.mail.smtp.SMTPSendFailedException")
            .getConstructor(String.class, int.class, String.class, Exception.class, Address[].class, Address[].class, Address[].class)
            .newInstance(command, code, "SYNTHETIC_SECRET_VALUE account@example.invalid", next, sent, null, null);
    }

    /** Overrides every network-capable method; never delegates connect/send/close to the provider. */
    private static final class FakeTransport extends Transport {
        private final List<String> steps = new ArrayList<>();
        private Exception connectFailure, sendFailure, closeFailure;
        private String host, username, password;
        private int port;
        private MimeMessage message;
        private Address[] recipients;

        private FakeTransport(Session session) { super(session, new URLName("smtp", null, -1, null, null, null)); }

        @Override public void connect(String host, int port, String username, String password) throws MessagingException {
            steps.add("connect"); this.host = host; this.port = port; this.username = username; this.password = password;
            fail(connectFailure);
        }
        @Override public void sendMessage(Message message, Address[] recipients) throws MessagingException {
            steps.add("send"); this.message = (MimeMessage) message; this.recipients = recipients;
            if (sendFailure != null) {
                notifyTransportListeners(TransportEvent.MESSAGE_NOT_DELIVERED, null, recipients, null, message);
            }
            fail(sendFailure);
        }
        @Override public void close() throws MessagingException { steps.add("close"); fail(closeFailure); }

        private static void fail(Exception failure) throws MessagingException {
            if (failure instanceof MessagingException messaging) { throw messaging; }
            if (failure instanceof RuntimeException runtime) { throw runtime; }
            if (failure != null) { throw new MessagingException("synthetic", failure); }
        }
    }
}
