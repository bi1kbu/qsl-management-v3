package com.bi1kbu.qsl.papermail;

import com.bi1kbu.qsl.api.InputText;
import java.net.URI;

/** Fixed defaults, rendered from the captured public business facts only. */
public final class PaperMailText {
    private PaperMailText() { }
    public record Rendered(String subject, String body, String receiptUrl) { }
    public static Rendered render(PaperMailEvent event, URI siteUrl, boolean test) {
        String label = switch (event.scene()) {
            case PRODUCED -> "制卡通知";
            case DISPATCHED -> "发卡通知";
            case RECEIVED -> "收卡回执";
        };
        String intro = switch (event.scene()) {
            case PRODUCED -> event.senderCallsign() + " 给您的卡片已完成制卡。";
            case DISPATCHED -> event.senderCallsign() + " 给您的以下卡片已完成投递。";
            case RECEIVED -> event.senderCallsign() + " 已登记收到您的来卡，感谢交换。";
        };
        String subject = (test ? "【测试】" : "") + "【QSL】" + label + "：" + event.senderCallsign();
        var body = new StringBuilder();
        if (test) { body.append("这是一封纸卡通知测试邮件，不代表真实业务发生。\n\n"); }
        body.append(event.recipientCallsign()).append("：\n").append(intro).append("\n\n")
            .append("我方呼号：").append(event.senderCallsign()).append('\n')
            .append("对方呼号：").append(event.recipientCallsign()).append('\n');
        if (!event.cardIds().isEmpty()) { body.append("卡片编号：").append(String.join("、", event.cardIds())).append('\n'); }
        if (event.scene() == PaperMailEvent.Scene.RECEIVED) {
            body.append("收到实物编号：").append(event.receivedNumber()).append('\n')
                .append("收到日期（UTC）：").append(event.receivedDate() == null ? "未知" : event.receivedDate()).append('\n');
        }
        body.append("事件时间（UTC）：").append(event.occurredAt()).append('\n');
        String receiptUrl = null;
        if (event.scene() == PaperMailEvent.Scene.DISPATCHED) {
            if (test) {
                body.append("实际投递通知会附本确认组专属收件链接；本测试不提供可办理业务的链接。\n");
            } else {
                if (siteUrl == null || siteUrl.getHost() == null
                    || !("http".equals(siteUrl.getScheme()) || "https".equals(siteUrl.getScheme()))) {
                    throw InputText.invalid("站点外部地址无效，无法生成收件确认链接");
                }
                receiptUrl = siteUrl.resolve(event.receiptPath()).toASCIIString();
                body.append("收到卡片后，请通过本次专属链接确认：\n").append(receiptUrl)
                    .append("\n此链接仅适用于本组卡片，请妥善保管。\n");
            }
        }
        return new Rendered(subject, body.toString(), receiptUrl);
    }
}
