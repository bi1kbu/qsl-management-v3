package com.bi1kbu.qsl.eqsl.mail;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import jakarta.mail.Message;
import jakarta.mail.Multipart;
import jakarta.mail.Part;
import jakarta.mail.Session;
import jakarta.mail.internet.ContentType;
import jakarta.mail.internet.InternetAddress;
import jakarta.mail.internet.MimeMessage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.util.Arrays;
import java.util.Base64;
import java.util.Properties;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

class EqslMimeComposerTest {
    private static final byte[] PNG = Base64.getDecoder().decode(
        "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAwMCAO+j/mQAAAAASUVORK5CYII=");
    private final EqslMimeComposer composer = new EqslMimeComposer();
    private final Session session = Session.getInstance(new Properties());

    @Test
    void serializesExactlyOneRecipientAndUtf8TextWithAnUnchangedPngAttachment() throws Exception {
        var message = compose("sender@example.test", "业余无线电台", "recipient@example.test",
            "通联确认：BI1KBU / JA1ABC", "感谢通联！\r\n73 de BI1KBU", "电子卡-BI1KBU-日本.png", PNG);

        var parsed = roundTrip(message);
        assertThat(parsed.getSubject()).isEqualTo("通联确认：BI1KBU / JA1ABC");
        var sender = (InternetAddress) parsed.getFrom()[0];
        assertThat(sender.getAddress()).isEqualTo("sender@example.test");
        assertThat(sender.getPersonal()).isEqualTo("业余无线电台");
        assertThat(parsed.getAllRecipients()).hasSize(1);
        assertThat(((InternetAddress) parsed.getRecipients(Message.RecipientType.TO)[0]).getAddress())
            .isEqualTo("recipient@example.test");
        assertThat(parsed.getRecipients(Message.RecipientType.CC)).isNull();
        assertThat(parsed.getRecipients(Message.RecipientType.BCC)).isNull();
        assertThat(parsed.isMimeType("multipart/mixed")).isTrue();
        var multipart = (Multipart) parsed.getContent();
        assertThat(multipart.getCount()).isEqualTo(2);
        Part body = multipart.getBodyPart(0);
        assertThat(body.isMimeType("text/plain")).isTrue();
        assertThat(new ContentType(body.getContentType()).getParameter("charset")).isEqualToIgnoringCase("UTF-8");
        assertThat(body.getContent()).isEqualTo("感谢通联！\r\n73 de BI1KBU");
        Part attachment = multipart.getBodyPart(1);
        assertThat(attachment.isMimeType("image/png")).isTrue();
        assertThat(attachment.getDisposition()).isEqualTo(Part.ATTACHMENT);
        assertThat(attachment.getFileName()).isEqualTo("电子卡-BI1KBU-日本.png");
        assertThat(attachment.getInputStream().readAllBytes()).isEqualTo(PNG);
    }

    @Test
    void serializesPlainNotificationWithUtf8AndNoAttachment() throws Exception {
        var message = composer.composeText(session, "sender@example.test", "业余无线电台",
            "recipient@example.test", "收卡回执：BI1KBU", "已收到您的来卡。\r\n编号：R-000007");
        var parsed = roundTrip(message);
        assertThat(parsed.isMimeType("text/plain")).isTrue();
        assertThat(new ContentType(parsed.getContentType()).getParameter("charset")).isEqualToIgnoringCase("UTF-8");
        assertThat(parsed.getContent()).isEqualTo("已收到您的来卡。\r\n编号：R-000007");
        assertThat(parsed.getSubject()).isEqualTo("收卡回执：BI1KBU");
        assertThat(parsed.getAllRecipients()).hasSize(1);
        assertThat(((InternetAddress) parsed.getAllRecipients()[0]).getAddress()).isEqualTo("recipient@example.test");
        assertThat(((InternetAddress) parsed.getFrom()[0]).getPersonal()).isEqualTo("业余无线电台");
        assertThat(parsed.getRecipients(Message.RecipientType.CC)).isNull();
        assertThat(parsed.getRecipients(Message.RecipientType.BCC)).isNull();
        assertThat(parsed.getDisposition()).isNull();
    }

    @Test
    void keepsAnEmptyBodyAndDoesNotRequireADisplayName() throws Exception {
        var parsed = roundTrip(compose("sender@example.test", null, "recipient@example.test",
            "eQSL", "", "card.png", PNG));
        var content = (Multipart) parsed.getContent();
        assertThat(content.getBodyPart(0).getContent()).isEqualTo("");
        assertThat(content.getBodyPart(1).getInputStream().readAllBytes()).isEqualTo(PNG);
        assertThat(((InternetAddress) parsed.getFrom()[0]).getPersonal()).isNull();
    }

    @Test
    void snapshotsImageBytesBeforeTheCallerChangesItsBuffer() throws Exception {
        byte[] image = PNG.clone();
        var message = compose("sender@example.test", "Station", "recipient@example.test", "eQSL", "73",
            "card.png", image);
        Arrays.fill(image, (byte) 0);

        var content = (Multipart) roundTrip(message).getContent();
        assertThat(content.getBodyPart(1).getInputStream().readAllBytes()).isEqualTo(PNG);
    }

    @ParameterizedTest
    @ValueSource(strings = {"\r", "\n", "\r\n", "\u0000"})
    void rejectsHeaderInjectionInEverySuppliedHeader(String control) {
        for (int field = 0; field < 5; field++) {
            String[] values = {"sender@example.test", "Station", "recipient@example.test", "eQSL", "card.png"};
            values[field] += control + "Bcc: private@example.test";
            assertThatThrownBy(() -> compose(values[0], values[1], values[2], values[3], "73", values[4], PNG))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageNotContaining("private@example.test")
                .hasNoCause();
            if (field < 4) {
                assertThatThrownBy(() -> composer.composeText(session, values[0], values[1], values[2], values[3], "73"))
                    .isInstanceOf(IllegalArgumentException.class).hasMessageNotContaining("private@example.test").hasNoCause();
            }
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "missing-domain", "a@example.test,b@example.test", "a@example.test b@example.test",
        "Friends:a@example.test;", "Person <a@example.test>", "a@example.test (Person)", "a@@example.test"})
    void rejectsInvalidOrMultipleMailboxesForBothSenderAndRecipient(String address) {
        assertThatThrownBy(() -> compose(address, "Station", "recipient@example.test", "eQSL", "", "card.png", PNG))
            .isInstanceOf(IllegalArgumentException.class).hasNoCause();
        assertThatThrownBy(() -> compose("sender@example.test", "Station", address, "eQSL", "", "card.png", PNG))
            .isInstanceOf(IllegalArgumentException.class).hasNoCause();
        assertThatThrownBy(() -> composer.composeText(session, address, "Station", "recipient@example.test", "纸卡", ""))
            .isInstanceOf(IllegalArgumentException.class).hasNoCause();
        assertThatThrownBy(() -> composer.composeText(session, "sender@example.test", "Station", address, "纸卡", ""))
            .isInstanceOf(IllegalArgumentException.class).hasNoCause();
    }

    @Test
    void doesNotRetainAnInvalidPrivateMailboxInItsError() {
        assertThatThrownBy(() -> compose("private-address-without-domain", "Station", "recipient@example.test",
            "eQSL", "", "card.png", PNG))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageNotContaining("private-address-without-domain").hasNoCause();
    }

    @ParameterizedTest
    @ValueSource(strings = {"card.jpg", "../card.png", "folder/card.png", "folder\\card.png", ".png"})
    void rejectsNonPngNamesAndPaths(String fileName) {
        assertThatThrownBy(() -> compose("sender@example.test", "Station", "recipient@example.test", "eQSL", "",
            fileName, PNG)).isInstanceOf(IllegalArgumentException.class);
    }

    @ParameterizedTest
    @MethodSource("invalidImages")
    void rejectsMissingMalformedOversizedOrOutOfBoundsPngHeaders(byte[] image) {
        assertThatThrownBy(() -> compose("sender@example.test", "Station", "recipient@example.test", "eQSL", "",
            "card.png", image)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void acceptsResourceBoundariesWithoutClaimingToValidateTheEncodedPixels() throws Exception {
        byte[] image = Arrays.copyOf(PNG, EqslMimeComposer.MAX_PNG_BYTES);
        ByteBuffer.wrap(image, 16, 8).putInt(4096).putInt(4096);

        // The renderer validates pixels; the composer only bounds trusted renderer output before attaching it.
        var message = compose("sender@example.test", "Station", "recipient@example.test", "eQSL", "",
            "card.PNG", image);
        var content = (Multipart) message.getContent();
        assertThat(content.getBodyPart(1).getInputStream().readAllBytes()).isEqualTo(image);
    }

    @Test
    void rejectsMissingCompositionContextWithoutExposingSessionProperties() {
        assertThatThrownBy(() -> composer.compose(null, "sender@example.test", "Station", "recipient@example.test",
            "eQSL", "", "card.png", PNG)).isInstanceOf(IllegalArgumentException.class).hasNoCause();
        assertThatThrownBy(() -> compose("sender@example.test", "Station", "recipient@example.test", "eQSL", null,
            "card.png", PNG)).isInstanceOf(IllegalArgumentException.class).hasNoCause();
    }

    private static Stream<Arguments> invalidImages() {
        byte[] signature = PNG.clone();
        signature[0] = 0;
        byte[] chunkType = PNG.clone();
        chunkType[12] = 'J';
        byte[] chunkLength = PNG.clone();
        ByteBuffer.wrap(chunkLength, 8, 4).putInt(12);
        return Stream.of(null, new byte[0], Arrays.copyOf(PNG, 32), signature, chunkType, chunkLength,
            dimensions(0, 1), dimensions(1, 0), dimensions(-1, 1), dimensions(1, -1),
            dimensions(4097, 1), dimensions(1, 4097), new byte[EqslMimeComposer.MAX_PNG_BYTES + 1])
            .map(image -> Arguments.of((Object) image));
    }

    private static byte[] dimensions(int width, int height) {
        byte[] image = PNG.clone();
        ByteBuffer.wrap(image, 16, 8).putInt(width).putInt(height);
        return image;
    }

    private MimeMessage compose(String sender, String displayName, String recipient, String subject, String body,
                                String fileName, byte[] image) throws Exception {
        return composer.compose(session, sender, displayName, recipient, subject, body, fileName, image);
    }

    private MimeMessage roundTrip(MimeMessage message) throws Exception {
        var bytes = new ByteArrayOutputStream();
        message.writeTo(bytes);
        return new MimeMessage(session, new ByteArrayInputStream(bytes.toByteArray()));
    }
}
