package com.bi1kbu.qsl.papermail;

import com.bi1kbu.qsl.api.InputText;
import com.bi1kbu.qsl.reference.ReferenceText;
import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.mail.internet.AddressException;
import jakarta.mail.internet.InternetAddress;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;
import tools.jackson.databind.annotation.JsonDeserialize;

/** Saved by the business owner in the same write as the event's business fact. */
public record PaperMailEvent(String eventId, String callsignId, Scene scene, String sourceId,
                             String senderCallsign, String recipientCallsign, List<String> cardIds,
                             String email, Instant occurredAt,
                             @Schema(nullable = true) String receivedDate,
                             @Schema(nullable = true) String receivedNumber,
                             @Schema(nullable = true) String receiptPath, String originSession) {
    private static final String SESSION = UUID.randomUUID().toString();
    public static String currentSession() { return SESSION; }
    @JsonDeserialize(using = PaperMailSceneInput.class)
    public enum Scene { PRODUCED, DISPATCHED, RECEIVED }

    public PaperMailEvent {
        eventId = line(eventId, "邮件事件编号", 300);
        callsignId = line(callsignId, "呼号实例编号", 128);
        sourceId = line(sourceId, "业务记录编号", 253);
        originSession = line(originSession, "邮件事件会话", 64);
        senderCallsign = line(senderCallsign, "我方呼号", 64);
        recipientCallsign = line(recipientCallsign, "对方呼号", 64);
        if (scene == null || occurredAt == null) { throw InputText.invalid("须提供邮件场景和业务发生时间"); }
        email = normalizeEmail(email);
        if (email == null) { throw InputText.invalid("须明确本次通知邮箱"); }
        if (cardIds == null || cardIds.size() > 5000) { throw InputText.invalid("邮件卡片清单无效"); }
        cardIds = cardIds.stream().map(value -> line(value, "卡片编号", 253)).distinct().toList();
        if (scene == Scene.RECEIVED) {
            receivedNumber = line(receivedNumber, "收到实物编号", 64);
            if (!cardIds.isEmpty()) { throw InputText.invalid("收卡通知不能携带发出卡片编号"); }
        } else if (receivedNumber != null) {
            throw InputText.invalid("只有收卡通知可以携带收到实物编号");
        }
        if (receivedDate != null) {
            try { LocalDate.parse(receivedDate); }
            catch (java.time.DateTimeException error) { throw InputText.invalid("收到日期须为有效的 ISO 日期"); }
        }
        if (scene == Scene.DISPATCHED) {
            if (receiptPath == null || !receiptPath.startsWith("/receipt#")
                || receiptPath.codePoints().anyMatch(Character::isWhitespace)
                || receiptPath.codePoints().anyMatch(Character::isISOControl)) {
                throw InputText.invalid("投递通知须使用本次确认组的专属收件链接");
            }
        } else if (receiptPath != null) {
            throw InputText.invalid("只有投递通知可以携带收件确认链接");
        }
    }

    public static String normalizeEmail(String value) {
        String email = ReferenceText.email(value);
        if (email == null) { return null; }
        try {
            InternetAddress[] addresses = InternetAddress.parse(email, true);
            if (addresses.length != 1 || addresses[0].isGroup() || addresses[0].getPersonal() != null
                || !email.equals(addresses[0].getAddress())
                || email.codePoints().anyMatch(Character::isISOControl)) {
                throw InputText.invalid("通知邮箱须为单个有效邮箱地址");
            }
            addresses[0].validate();
            return email;
        } catch (AddressException error) {
            throw InputText.invalid("通知邮箱须为单个有效邮箱地址");
        }
    }

    private static String line(String value, String label, int max) {
        String text = InputText.required(value, label, max);
        if (text.codePoints().anyMatch(Character::isISOControl)) { throw InputText.invalid(label + "不能含控制字符"); }
        return text;
    }
}
