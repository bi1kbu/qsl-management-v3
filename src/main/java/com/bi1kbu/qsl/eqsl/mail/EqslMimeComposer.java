package com.bi1kbu.qsl.eqsl.mail;

import jakarta.activation.DataHandler;
import jakarta.mail.Message;
import jakarta.mail.MessagingException;
import jakarta.mail.Part;
import jakarta.mail.Session;
import jakarta.mail.internet.AddressException;
import jakarta.mail.internet.ContentDisposition;
import jakarta.mail.internet.InternetAddress;
import jakarta.mail.internet.MimeBodyPart;
import jakarta.mail.internet.MimeMessage;
import jakarta.mail.internet.MimeMultipart;
import jakarta.mail.internet.ParameterList;
import jakarta.mail.util.ByteArrayDataSource;
import java.io.UnsupportedEncodingException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Locale;

/** Composes a fixed mail body, with a required PNG for eQSL, without opening a connection. */
public final class EqslMimeComposer {
    public static final int MAX_PNG_BYTES = 20 * 1024 * 1024;
    private static final int MAX_DIMENSION = 4096;
    private static final long MAX_PIXELS = 16_777_216L;
    private static final byte[] PNG_SIGNATURE = {(byte) 137, 80, 78, 71, 13, 10, 26, 10};
    private static final String UTF_8 = StandardCharsets.UTF_8.name();

    public MimeMessage compose(Session session, String senderAddress, String senderDisplayName,
                               String recipientAddress, String subject, String body,
                               String attachmentFileName, byte[] png)
        throws MessagingException, UnsupportedEncodingException {
        var message = message(session, senderAddress, senderDisplayName, recipientAddress, subject, body);
        fileName(attachmentFileName);
        byte[] image = png(png);

        var text = new MimeBodyPart();
        text.setText(body, UTF_8);
        var attachment = new MimeBodyPart();
        attachment.setDataHandler(new DataHandler(new ByteArrayDataSource(image, "image/png")));
        var parameters = new ParameterList();
        parameters.set("filename", attachmentFileName, UTF_8);
        attachment.setHeader("Content-Disposition", new ContentDisposition(Part.ATTACHMENT, parameters).toString());
        var content = new MimeMultipart("mixed");
        content.addBodyPart(text);
        content.addBodyPart(attachment);
        message.setContent(content);
        message.saveChanges();
        return message;
    }

    public MimeMessage composeText(Session session, String senderAddress, String senderDisplayName,
                                   String recipientAddress, String subject, String body)
        throws MessagingException, UnsupportedEncodingException {
        var message = message(session, senderAddress, senderDisplayName, recipientAddress, subject, body);
        message.setText(body, UTF_8);
        message.saveChanges();
        return message;
    }

    private static MimeMessage message(Session session, String senderAddress, String senderDisplayName,
                                       String recipientAddress, String subject, String body)
        throws MessagingException, UnsupportedEncodingException {
        if (session == null) { throw new IllegalArgumentException("Mail session is required"); }
        InternetAddress sender = mailbox(senderAddress);
        InternetAddress recipient = mailbox(recipientAddress);
        header(subject);
        if (senderDisplayName != null) {
            header(senderDisplayName);
            sender.setPersonal(senderDisplayName, UTF_8);
        }
        if (body == null) { throw new IllegalArgumentException("Mail body is required"); }
        var message = new MimeMessage(session);
        message.setFrom(sender);
        message.setRecipient(Message.RecipientType.TO, recipient);
        message.setSubject(subject, UTF_8);
        return message;
    }

    private static InternetAddress mailbox(String value) {
        header(value);
        String address = value.strip();
        if (address.isEmpty()) { throw new IllegalArgumentException("A single mailbox is required"); }
        try {
            var parsed = InternetAddress.parse(address, true);
            if (parsed.length != 1 || parsed[0].isGroup() || parsed[0].getPersonal() != null
                || !address.equals(parsed[0].getAddress())) {
                throw new IllegalArgumentException("A single mailbox is required");
            }
            parsed[0].validate();
            return parsed[0];
        } catch (AddressException error) {
            // AddressException retains the original address, so do not expose it as a cause.
            throw new IllegalArgumentException("A single valid mailbox is required");
        }
    }

    private static void header(String value) {
        if (value == null || value.chars().anyMatch(character -> character < 32 || character == 127)) {
            throw new IllegalArgumentException("Mail header contains missing or unsupported text");
        }
    }

    private static void fileName(String value) {
        header(value);
        if (value.length() > 255 || value.indexOf('/') >= 0 || value.indexOf('\\') >= 0
            || !value.toLowerCase(Locale.ROOT).endsWith(".png") || value.length() <= 4) {
            throw new IllegalArgumentException("A PNG attachment file name is required");
        }
    }

    private static byte[] png(byte[] value) {
        if (value == null || value.length < 33 || value.length > MAX_PNG_BYTES) {
            throw new IllegalArgumentException("PNG attachment size is outside the supported range");
        }
        byte[] image = value.clone();
        if (!Arrays.equals(image, 0, PNG_SIGNATURE.length, PNG_SIGNATURE, 0, PNG_SIGNATURE.length)
            || ByteBuffer.wrap(image, 8, 4).getInt() != 13
            || image[12] != 'I' || image[13] != 'H' || image[14] != 'D' || image[15] != 'R') {
            throw new IllegalArgumentException("PNG attachment header is invalid");
        }
        int width = ByteBuffer.wrap(image, 16, 4).getInt();
        int height = ByteBuffer.wrap(image, 20, 4).getInt();
        if (width < 1 || height < 1 || width > MAX_DIMENSION || height > MAX_DIMENSION
            || (long) width * height > MAX_PIXELS) {
            throw new IllegalArgumentException("PNG attachment dimensions are outside the supported range");
        }
        // These bounds are not complete PNG validation: callers supply output from the validated renderer.
        return image;
    }
}
