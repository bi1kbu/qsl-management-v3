package com.bi1kbu.qsl.backup;

import com.bi1kbu.qsl.card.Card;
import com.bi1kbu.qsl.papermail.PaperMailNotice;
import com.bi1kbu.qsl.papermail.PaperMailSettings;
import com.bi1kbu.qsl.papermail.PaperMailSiteSettings;
import com.bi1kbu.qsl.parcel.Parcel;
import com.bi1kbu.qsl.received.ReceivedItem;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;
import run.halo.app.extension.Extension;

/** Checks immutable notification facts and source ownership before any restore writes. */
final class PaperMailBackupValidation {
    private final Map<String, Set<String>> sources = new HashMap<>();
    private final Map<String, String> receivedNumbers = new HashMap<>();
    private final List<PaperMailNotice> notices = new ArrayList<>();
    private final Set<String> scopes = new HashSet<>();
    private final Set<String> events = new HashSet<>();

    void accept(Extension value) {
        String id = value.getMetadata().getName();
        if (value instanceof Card card && card.getSpec() != null) {
            sources.put("PRODUCED/" + id, Set.of(card.getSpec().callsignId()));
        }
        if (value instanceof ReceivedItem item && item.getSpec() != null) {
            sources.put("RECEIVED/" + id, Set.of(item.getSpec().callsignId()));
            Long sequence = item.getSpec().sequence();
            if (sequence != null && sequence > 0) { receivedNumbers.put(id, ReceivedItem.number(sequence)); }
            if (item.getPaperMailEvent() != null) {
                require(receivedNumbers.containsKey(id)
                    && receivedNumbers.get(id).equals(item.getPaperMailEvent().receivedNumber()),
                    "收卡邮件事件编号与收到实物编号不一致");
            }
        }
        if (value instanceof Parcel parcel && parcel.getSpec() != null) {
            sources.put("DISPATCHED/" + id, parcel.callsignIds());
        }
        if (value instanceof PaperMailSettings settings) {
            var spec = settings.getSpec();
            require(spec != null && text(spec.callsignId()) && spec.produced() != null
                && spec.dispatched() != null && spec.received() != null && text(spec.updatedBy())
                && spec.updatedAt() != null, "纸卡邮件策略缺少所属实例、策略或修改资料");
            require(PaperMailSettings.idFor(spec.callsignId()).equals(id), "纸卡邮件策略编号与所属实例不一致");
            scopes.add(spec.callsignId());
        }
        if (value instanceof PaperMailSiteSettings settings) {
            var spec = settings.getSpec();
            require(PaperMailSiteSettings.ID.equals(id) && spec != null
                && text(spec.updatedBy()) && spec.updatedAt() != null, "纸卡邮件全站开关记录无效");
        }
        if (value instanceof PaperMailNotice notice) {
            var spec = notice.getSpec();
            require(spec != null && spec.event() != null && spec.policy() != null
                && text(spec.subject()) && text(spec.body()) && text(spec.createdBy())
                && spec.createdAt() != null && notice.getState() != null, "纸卡邮件记录缺少事件、内容或状态");
            require(events.add(spec.event().callsignId() + "/" + spec.event().eventId()), "纸卡邮件事件重复");
            scopes.add(spec.event().callsignId());
            switch (notice.getState()) {
                case WAITING -> require(notice.getStartedAt() == null && notice.getFinishedAt() == null,
                    "待发送纸卡邮件包含发送结果");
                case STARTED -> require(notice.getStartedAt() != null && text(notice.getOriginSession())
                    && notice.getFinishedAt() == null, "纸卡邮件开始提交的事实不完整");
                case SUBMITTED_TO_SMTP -> require(notice.getStartedAt() != null
                    && notice.getFinishedAt() != null, "纸卡邮件提交结果缺少时间");
                case FAILED -> require(notice.getFinishedAt() != null, "纸卡邮件失败结果缺少时间");
                case UNKNOWN -> require(notice.getStartedAt() != null, "结果未知的纸卡邮件缺少开始时间");
                case SKIPPED -> require(notice.getStartedAt() == null && notice.getFinishedAt() != null,
                    "已跳过纸卡邮件包含矛盾的提交事实");
            }
            notices.add(notice);
        }
    }

    void finish(Set<String> instanceIds) {
        require(instanceIds.containsAll(scopes), "纸卡邮件所属呼号实例不在备份中");
        for (var notice : notices) {
            if (notice.getSpec().test()) { continue; }
            var event = notice.getSpec().event();
            var owners = sources.get(event.scene() + "/" + event.sourceId());
            require(owners != null && owners.contains(event.callsignId()), "纸卡邮件业务来源缺失或所属实例不一致");
            if (event.scene() == com.bi1kbu.qsl.papermail.PaperMailEvent.Scene.RECEIVED) {
                require(receivedNumbers.containsKey(event.sourceId())
                    && receivedNumbers.get(event.sourceId()).equals(event.receivedNumber()),
                    "收卡邮件编号与收到实物编号不一致");
            }
        }
    }

    private static boolean text(String value) { return value != null && !value.isBlank(); }
    private static void require(boolean condition, String message) {
        if (!condition) { throw new ResponseStatusException(HttpStatus.CONFLICT, message); }
    }
}
