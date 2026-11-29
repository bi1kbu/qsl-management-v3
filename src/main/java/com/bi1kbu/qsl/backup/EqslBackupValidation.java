package com.bi1kbu.qsl.backup;

import com.bi1kbu.qsl.card.CardImage;
import com.bi1kbu.qsl.eqsl.card.EqslCard;
import com.bi1kbu.qsl.eqsl.card.EqslImages;
import com.bi1kbu.qsl.eqsl.mail.EqslMimeComposer;
import com.bi1kbu.qsl.eqsl.mailtemplate.EqslMailTemplate;
import com.bi1kbu.qsl.eqsl.mailtemplate.EqslMailTemplateText;
import com.bi1kbu.qsl.eqsl.send.EqslSendAttempt;
import com.bi1kbu.qsl.eqsl.send.EqslSendItem;
import com.bi1kbu.qsl.eqsl.send.EqslSendService;
import com.bi1kbu.qsl.eqsl.send.EqslSendTask;
import com.bi1kbu.qsl.eqsl.template.EqslTemplate;
import com.bi1kbu.qsl.eqsl.template.EqslTemplateLayout;
import com.bi1kbu.qsl.qso.Qso;
import com.fasterxml.jackson.databind.JsonNode;
import java.io.IOException;
import java.net.URI;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;
import run.halo.app.core.extension.attachment.Attachment;
import run.halo.app.extension.Extension;

/** Validates immutable eQSL history without requiring mutable source records to remain unchanged. */
final class EqslBackupValidation {
    private final Map<String, String> imagePaths;
    private final Map<String, String> qsoScopes = new HashMap<>();
    private final Map<String, String> imageTemplateScopes = new HashMap<>();
    private final Map<String, String> mailTemplateScopes = new HashMap<>();
    private final Map<String, EqslCard> cards = new HashMap<>();
    private final Map<String, EqslSendTask> tasks = new HashMap<>();
    private final Map<String, EqslSendItem> items = new HashMap<>();
    private final Map<String, EqslSendAttempt> attempts = new HashMap<>();
    private final Map<String, EqslCard.Png> pngs = new HashMap<>();
    private final List<Link> links = new ArrayList<>();
    private final EqslTemplateLayout layouts = new EqslTemplateLayout();
    private final Set<String> fontReferences = new HashSet<>();

    EqslBackupValidation(Map<String, String> imagePaths) { this.imagePaths = imagePaths; }

    Set<String> fontReferences() { return fontReferences; }

    void accept(Extension value, Path source) throws IOException {
        String id = value.getMetadata().getName();
        if (value instanceof Qso qso && qso.getSpec() != null) { qsoScopes.put(id, qso.getSpec().callsignId()); }
        if (value instanceof EqslTemplate template) { imageTemplateScopes.put(id, template.getSpec().callsignId()); }
        if (value instanceof EqslMailTemplate template) { mailTemplateScopes.put(id, template.getSpec().callsignId()); }
        if (!(value instanceof EqslCard || value instanceof EqslSendTask || value instanceof EqslSendItem
            || value instanceof EqslSendAttempt)) { return; }
        validateRaw(BackupJson.read(source, JsonNode.class));
        if (value instanceof EqslCard card) {
            require(card.getSpec() != null && card.getCurrentSnapshot() != null && card.getRetainedSnapshots() != null,
                "电子卡缺少归属或卡面快照");
            String scope = text(card.getSpec().callsignId());
            text(card.getSpec().qsoId()); text(card.getBusinessRevision());
            links.add(new Link("Qso", card.getSpec().qsoId(), scope));
            var snapshotIds = new HashSet<String>();
            for (var snapshot : snapshots(card)) {
                snapshot(snapshot, scope, card.getSpec().qsoId());
                require(snapshotIds.add(snapshot.snapshotId()), "电子卡当前与历史快照编号重复");
            }
            if (card.getVoided()) { text(card.getVoidReason()); text(card.getVoidedBy()); require(card.getVoidedAt() != null, "电子卡作废时间缺失"); }
            cards.put(id, card);
        } else if (value instanceof EqslSendTask task) {
            require(task.getSpec() != null && task.getState() != null, "电子卡发送任务缺少资料或状态");
            require(task.getState() != EqslSendTask.State.CANCELLED || task.kind() == EqslSendTask.Kind.BUILD,
                "仅制卡任务可以为已取消状态");
            var spec = task.getSpec(); String scope = text(spec.callsignId());
            text(task.getBusinessRevision()); text(spec.requestDigest());
            require(spec.plan() != null && !spec.plan().isEmpty(), "电子卡发送任务缺少计划");
            var selected = task.getSelectedItemNumbers();
            if (selected != null) {
                require(task.kind() == EqslSendTask.Kind.BUILD && task.getState() != EqslSendTask.State.DRAFT
                    && !selected.isEmpty() && new HashSet<>(selected).size() == selected.size()
                    && selected.stream().allMatch(number -> number > 0 && number <= spec.plan().size()),
                    "已确认的制卡项目序号无效");
            }
            var qsoIds = new HashSet<String>();
            for (int index = 0; index < spec.plan().size(); index++) {
                var plan = spec.plan().get(index);
                require(plan != null && plan.number() == index + 1, "发送计划编号必须从1连续且不重复");
                qso(plan.qso(), scope);
                require(qsoIds.add(plan.qso().qsoId()), "发送计划重复包含同一通联");
                template(plan.imageTemplate(), scope);
                require((plan.existingCardId() == null) == (plan.existingSnapshot() == null), "重发计划的电子卡和快照须同时存在");
                if (task.kind() == EqslSendTask.Kind.BUILD) {
                    require(plan.mailTemplate() == null && plan.recipientAddress() == null && plan.subject() == null
                        && plan.body() == null && plan.missingFields().isEmpty() && plan.existingCardId() == null
                        && !plan.confirmDuplicateRisk(), "制卡计划不能包含邮件或已有卡");
                } else {
                    mail(plan.mailTemplate(), plan.qso(), scope, plan.subject(), plan.body(), plan.missingFields());
                    recipient(plan.recipientAddress());
                    require(task.kind() != EqslSendTask.Kind.SEND || plan.existingCardId() != null, "发卡计划须引用已生成的电子卡");
                }
                if (plan.existingSnapshot() != null) {
                    snapshot(plan.existingSnapshot(), scope, plan.qso().qsoId());
                    require(plan.qso().equals(plan.existingSnapshot().qso())
                        && plan.imageTemplate().equals(plan.existingSnapshot().template()), "重发计划与已有电子卡冻结快照不一致");
                }
            }
            tasks.put(id, task);
        } else if (value instanceof EqslSendItem item) {
            require(item.getSpec() != null && item.getState() != null && item.getSpec().number() > 0, "发送条目资料或序号无效");
            text(item.getSpec().callsignId()); text(item.getSpec().taskId());
            items.put(id, item);
        } else if (value instanceof EqslSendAttempt attempt) {
            require(attempt.getSpec() != null && attempt.getState() != null, "发送尝试资料或状态缺失");
            var spec = attempt.getSpec(); String scope = text(spec.callsignId());
            text(spec.cardId()); text(spec.taskId()); text(spec.actor());
            require(spec.itemNumber() > 0 && spec.startedAt() != null, "发送尝试序号或开始时间无效");
            snapshot(spec.cardSnapshot(), scope, null);
            mail(spec.mailTemplate(), spec.cardSnapshot().qso(), scope, spec.subject(), spec.body(), null);
            recipient(spec.recipientAddress()); recipient(spec.senderAddress());
            require(spec.senderDisplayName() == null || spec.senderDisplayName().codePoints().noneMatch(Character::isISOControl), "发件显示名称含控制字符");
            if (attempt.getState() == EqslSendAttempt.State.ACCEPTED) { require(attempt.getAcceptedAt() != null, "已接受发送尝试缺少接受时间"); }
            attempts.put(id, attempt);
        }
    }

    void finish(Set<String> instances) {
        var active = new HashSet<String>();
        for (var card : cards.values()) {
            require(instances.contains(card.getSpec().callsignId()), "电子卡所属实例不在备份中");
            if (!card.getVoided()) { require(active.add(card.activeQsoKey()), "备份中同一通联存在多张有效电子卡"); }
        }
        for (var task : tasks.values()) {
            String scope = task.getSpec().callsignId();
            require(instances.contains(scope), "发送任务所属实例不在备份中");
            for (var plan : task.getSpec().plan()) {
                if (plan.existingCardId() != null) { history(plan.existingCardId(), plan.existingSnapshot(), scope); }
            }
        }
        var positions = new HashSet<String>();
        for (var item : items.values()) {
            var s = item.getSpec(); var plan = plan(s.taskId(), s.number(), s.callsignId());
            require(positions.add(s.taskId() + ":" + s.number()), "同一发送计划位置存在重复条目");
            if (tasks.get(s.taskId()).kind() == EqslSendTask.Kind.BUILD) {
                require(tasks.get(s.taskId()).includesItem(s.number()), "制卡条目不在已确认的选择中");
                require(item.getAttemptId() == null && (item.getState() == EqslSendItem.State.SKIPPED
                    || item.getState() == EqslSendItem.State.GENERATED && item.getCardId() != null), "制卡条目状态或结果无效");
            }
            if (item.getCardId() != null) {
                var card = card(item.getCardId(), s.callsignId());
                require(plan.qso().qsoId().equals(card.getSpec().qsoId()), "发送条目电子卡不属于计划通联");
            }
            if (item.getAttemptId() != null) {
                var attempt = attempts.get(item.getAttemptId());
                require(attempt != null && s.callsignId().equals(attempt.getSpec().callsignId())
                    && s.taskId().equals(attempt.getSpec().taskId()) && s.number() == attempt.getSpec().itemNumber()
                    && Objects.equals(item.getCardId(), attempt.getSpec().cardId()), "发送条目关联的尝试缺失或不一致");
            }
        }
        for (var attempt : attempts.values()) {
            var s = attempt.getSpec(); var plan = plan(s.taskId(), s.itemNumber(), s.callsignId());
            require(tasks.get(s.taskId()).kind() != EqslSendTask.Kind.BUILD, "制卡任务不能引用发信尝试");
            history(s.cardId(), s.cardSnapshot(), s.callsignId());
            require(plan.qso().equals(s.cardSnapshot().qso()) && plan.imageTemplate().equals(s.cardSnapshot().template())
                && plan.mailTemplate().equals(s.mailTemplate()) && plan.recipientAddress().equals(s.recipientAddress())
                && plan.subject().equals(s.subject()) && plan.body().equals(s.body()), "发送尝试与冻结发送计划不一致");
        }
        for (var link : links) {
            Map<String, String> targets = switch (link.kind) {
                case "Qso" -> qsoScopes;
                case "EqslTemplate" -> imageTemplateScopes;
                default -> mailTemplateScopes;
            };
            require(link.scope.equals(targets.get(link.id)), "电子卡历史引用缺失或跨实例: " + link.kind + "/" + link.id);
        }
    }

    boolean attachment(Attachment attachment, BackupManifest.AttachmentFile entry) {
        var annotations = attachment.getMetadata().getAnnotations();
        boolean marked = annotations != null && EqslImages.MARKER.equals(annotations.get(EqslImages.MARKER_KEY));
        var expected = pngs.get(entry.name());
        if (marked || expected != null) {
            String hash = annotations == null ? null : annotations.get(EqslImages.HASH_KEY);
            require(marked && hash != null && hash.matches("[a-f0-9]{64}") && attachment.getSpec() != null
                && "image/png".equalsIgnoreCase(attachment.getSpec().getMediaType()), "电子卡PNG附件标记或摘要无效");
            require(entry.missingReason() != null || hash.equals(entry.sha256()), "电子卡PNG文件摘要与附件标记不一致");
            if (expected != null) {
                require(expected.sha256().equals(hash), "电子卡PNG快照与附件摘要不一致");
                require(entry.missingReason() != null || expected.bytes() == entry.size(), "电子卡PNG快照与文件大小不一致");
            }
        }
        return marked;
    }

    private void snapshot(EqslCard.Snapshot snapshot, String scope, String expectedQso) {
        require(snapshot != null, "电子卡快照缺失");
        text(snapshot.snapshotId()); text(snapshot.requestDigest()); text(snapshot.createdBy());
        require(snapshot.createdAt() != null, "电子卡快照生成时间缺失");
        qso(snapshot.qso(), scope);
        require(expectedQso == null || expectedQso.equals(snapshot.qso().qsoId()), "电子卡历史快照通联不一致");
        template(snapshot.template(), scope);
        var png = snapshot.png();
        require(png != null && png.sha256() != null && png.sha256().matches("[a-f0-9]{64}")
            && png.bytes() >= 33 && png.bytes() <= EqslMimeComposer.MAX_PNG_BYTES, "电子卡PNG快照大小或摘要无效");
        image(png.image());
        var previous = pngs.putIfAbsent(png.image().attachmentName(), png);
        require(previous == null || previous.equals(png), "同一PNG附件对应不同电子卡快照内容");
    }

    private void qso(EqslCard.QsoSnapshot snapshot, String scope) {
        require(snapshot != null && snapshot.data() != null, "电子卡通联快照缺失");
        text(snapshot.qsoId()); text(snapshot.businessRevision());
        var data = snapshot.data();
        require(scope.equals(data.callsignId()) && snapshot.qsoId().equals(data.qsoId()), "通联快照编号或归属不一致");
        text(data.stationCallsign()); text(data.call()); text(data.qsoDate()); text(data.timeOn());
        links.add(new Link("Qso", snapshot.qsoId(), scope));
    }

    private void template(EqslTemplate.Snapshot snapshot, String scope) {
        require(snapshot != null, "电子卡图模板快照缺失");
        text(snapshot.templateId()); text(snapshot.businessRevision()); text(snapshot.name());
        try { fontReferences.addAll(EqslTemplateLayout.fontIds(layouts.validate(snapshot.layout()))); }
        catch (IllegalArgumentException | ResponseStatusException error) { throw invalid("历史电子卡模板布局无效"); }
        image(snapshot.image()); links.add(new Link("EqslTemplate", snapshot.templateId(), scope));
    }

    private void mail(EqslMailTemplate.Snapshot template, EqslCard.QsoSnapshot qso, String scope,
                      String subject, String body, List<String> missing) {
        require(template != null, "邮件模板快照缺失");
        text(template.templateId()); text(template.businessRevision()); text(template.name());
        try {
            var rendered = EqslMailTemplateText.render(template.subject(), template.body(), qso.data());
            require(Objects.equals(rendered.subject(), subject) && Objects.equals(rendered.body(), body)
                && (missing == null || missing.equals(rendered.missingFields())), "冻结邮件文字或缺项与原模板和通联快照不一致");
        } catch (ResponseStatusException error) { throw invalid("历史邮件内容或安全渲染校验失败"); }
        links.add(new Link("EqslMailTemplate", template.templateId(), scope));
    }

    private void image(CardImage image) {
        require(image != null && image.attachmentName() != null
            && image.attachmentName().matches("[A-Za-z0-9][A-Za-z0-9._-]{0,252}") && !image.attachmentName().endsWith("."), "电子卡图片引用无效");
        String path = image.path();
        try {
            require(path != null && path.startsWith("/") && !path.startsWith("//") && path.length() > 1
                && path.equals(URI.create(path).getRawPath()), "电子卡历史图片路径无效");
        } catch (IllegalArgumentException error) { throw invalid("电子卡历史图片路径无效"); }
        var previous = imagePaths.putIfAbsent(image.attachmentName(), path);
        require(previous == null || previous.equals(path), "同一电子卡附件保存路径不一致");
    }

    private EqslSendTask.Plan plan(String id, int number, String scope) {
        var task = tasks.get(id);
        require(task != null && scope.equals(task.getSpec().callsignId()) && number > 0
            && number <= task.getSpec().plan().size(), "发送任务引用缺失、跨实例或计划序号无效");
        return task.getSpec().plan().get(number - 1);
    }
    private EqslCard card(String id, String scope) {
        var card = cards.get(id);
        require(card != null && scope.equals(card.getSpec().callsignId()), "发送电子卡引用缺失或跨实例");
        return card;
    }
    private void history(String id, EqslCard.Snapshot snapshot, String scope) {
        require(snapshots(card(id, scope)).contains(snapshot), "发送快照不在对应电子卡当前或保留历史中");
    }
    private static List<EqslCard.Snapshot> snapshots(EqslCard card) {
        var result = new ArrayList<>(card.getRetainedSnapshots()); result.add(card.getCurrentSnapshot()); return result;
    }
    private static void recipient(String value) {
        try { require(Objects.equals(value, EqslSendService.validateRecipient(value)), "邮件地址未规范化"); }
        catch (ResponseStatusException error) { throw invalid("发送快照邮件地址无效"); }
    }
    private static void validateRaw(JsonNode node) {
        if (node.isObject()) {
            var fields = node.fields();
            while (fields.hasNext()) {
                var field = fields.next(); String key = field.getKey(); JsonNode value = field.getValue();
                if (key.equals("layout") && !value.isNull()) { BackupInventory.validateLayoutInput(value); }
                if (Set.of("number", "itemNumber", "bytes").contains(key)) {
                    require(value.isIntegralNumber() && value.canConvertToLong(), "电子卡发送序号和PNG大小必须使用JSON整数");
                }
                if (key.equals("selectedItemNumbers") && !value.isNull()) {
                    require(value.isArray(), "已确认的制卡项目须使用整数数组");
                    for (var number : value) {
                        require(number.isIntegralNumber() && number.canConvertToInt(), "已确认的制卡项目须使用整数序号");
                    }
                }
                validateRaw(value);
            }
        } else if (node.isArray()) { node.forEach(EqslBackupValidation::validateRaw); }
    }
    private record Link(String kind, String id, String scope) { }
    private static String text(String value) { require(value != null && !value.isBlank(), "电子卡历史缺少必需标识或资料"); return value; }
    private static void require(boolean condition, String message) { if (!condition) { throw invalid(message); } }
    private static ResponseStatusException invalid(String message) { return new ResponseStatusException(HttpStatus.CONFLICT, message); }
}
