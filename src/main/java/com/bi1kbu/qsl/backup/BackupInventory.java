package com.bi1kbu.qsl.backup;

import com.bi1kbu.qsl.QslStorage;
import com.bi1kbu.qsl.application.CardApplication;
import com.bi1kbu.qsl.audit.AuditEvent;
import com.bi1kbu.qsl.audit.AuditWriter;
import com.bi1kbu.qsl.audit.DailyAudit;
import com.bi1kbu.qsl.callsign.Activity;
import com.bi1kbu.qsl.callsign.CallsignInstance;
import com.bi1kbu.qsl.callsign.CallsignProfile;
import com.bi1kbu.qsl.callsign.ContestPreset;
import com.bi1kbu.qsl.callsign.SharedContestPreset;
import com.bi1kbu.qsl.card.Card;
import com.bi1kbu.qsl.card.CardDesign;
import com.bi1kbu.qsl.eqsl.render.EqslFont;
import com.bi1kbu.qsl.eqsl.render.EqslFontFiles;
import com.bi1kbu.qsl.eqsl.render.EqslFonts;
import com.bi1kbu.qsl.eqsl.template.EqslTemplate;
import com.bi1kbu.qsl.eqsl.template.EqslTemplateLayout;
import com.bi1kbu.qsl.printing.PrintConfiguration;
import com.bi1kbu.qsl.printing.PrintTemplateBinding;
import com.bi1kbu.qsl.telemetry.TelemetryReportLog;
import com.bi1kbu.qsl.telemetry.TelemetrySettings;
import com.fasterxml.jackson.databind.JsonNode;
import java.io.IOException;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.springframework.data.domain.Sort;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;
import run.halo.app.core.extension.attachment.Attachment;
import run.halo.app.extension.Extension;
import run.halo.app.extension.ListOptions;
import run.halo.app.extension.ReactiveExtensionClient;

/** Streams individual Extensions to disk; no database-specific storage is exposed. */
public final class BackupInventory {
    private final ReactiveExtensionClient client;
    private final BackupFiles files;

    public BackupInventory(ReactiveExtensionClient client, BackupFiles files) {
        this.client = client;
        this.files = files;
    }

    public BackupManifest export(Path stage, Runnable checkRunning) throws IOException {
        Files.createDirectory(stage);
        Files.createDirectory(stage.resolve("data"));
        Files.createDirectory(stage.resolve("attachments"));
        Files.createDirectory(stage.resolve("files"));
        var records = new ArrayList<BackupManifest.RecordFile>();
        var names = new LinkedHashSet<String>();
        long size = 0;
        com.bi1kbu.qsl.telemetry.TelemetrySettings telemetrySettings = null;
        for (var type : BackupCatalog.types()) {
            String kind = BackupCatalog.kind(type);
            Files.createDirectory(stage.resolve("data").resolve(kind));
            for (var value : client.listAll(type, ListOptions.builder().build(),
                Sort.by("metadata.name")).toIterable()) {
                checkRunning.run();
                if (value instanceof com.bi1kbu.qsl.telemetry.TelemetrySettings settings) {
                    if (telemetrySettings != null) { throw invalid("统计参与设置应为单例"); }
                    telemetrySettings = settings;
                }
                String name = name(value.getMetadata().getName());
                String relative = "data/" + kind + "/" + name + ".json";
                Path target = stage.resolve(relative);
                BackupJson.write(target, BackupCatalog.exportValue(value));
                long length = Files.size(target);
                size = add(size, length);
                records.add(new BackupManifest.RecordFile(kind, name, relative, length,
                    BackupArchive.sha256(target)));
                names.addAll(BackupCatalog.collectAttachmentNames(value));
                if (value instanceof EqslFont font) { size = add(size, files.exportFont(font, stage)); }
            }
        }
        // Upload can succeed before its card reference is committed. Preserve those marked PNGs too.
        for (var attachment : client.listAll(Attachment.class, ListOptions.builder().build(), Sort.by("metadata.name")).toIterable()) {
            checkRunning.run();
            var annotations = attachment.getMetadata().getAnnotations();
            if (attachment.getMetadata().getDeletionTimestamp() == null && annotations != null
                && com.bi1kbu.qsl.eqsl.card.EqslImages.MARKER.equals(annotations.get(com.bi1kbu.qsl.eqsl.card.EqslImages.MARKER_KEY))) {
                names.add(name(attachment.getMetadata().getName()));
            }
        }
        var attachments = new ArrayList<BackupManifest.AttachmentFile>();
        for (String name : names) {
            checkRunning.run();
            var entry = files.exportAttachment(name, stage);
            attachments.add(entry);
            size = add(size, entry.size());
            if (entry.metadataPath() != null) { size = add(size, Files.size(stage.resolve(entry.metadataPath()))); }
        }
        var credential = new TelemetryBackup(client).export(stage, telemetrySettings);
        if (credential != null) { size = add(size, credential.size()); }
        var manifest = new BackupManifest(BackupManifest.FORMAT, Instant.now(), "2.23.2", records, attachments, credential);
        BackupJson.write(stage.resolve("manifest.json"), manifest);
        add(size, Files.size(stage.resolve("manifest.json")));
        return manifest;
    }

    public BackupManifest validate(Path stage) throws IOException {
        var manifest = BackupJson.read(stage.resolve("manifest.json"), BackupManifest.class);
        if (manifest.format() != BackupManifest.FORMAT || manifest.createdAt() == null
            || manifest.records() == null || manifest.attachments() == null) {
            throw invalid("备份格式版本或清单无效");
        }
        var paths = new HashSet<String>();
        paths.add("manifest.json");
        var references = new HashSet<String>();
        var callsignOwners = new HashMap<String, String>();
        var instanceIds = new HashSet<String>();
        var printInstances = new HashMap<String, String>();
        var calibrationKeys = new HashSet<String>();
        var printTemplates = new HashSet<String>();
        var designInstances = new HashMap<String, String>();
        var bindings = new ArrayList<PrintTemplateBinding.Spec>();
        var bindingKeys = new HashSet<String>();
        var templateInstances = new HashMap<String, String>();
        var templateImages = new HashMap<String, String>();
        var eqslInstances = new HashMap<String, String>();
        var eqsl = new EqslBackupValidation(templateImages);
        var selfProfiles = new SelfProfileBackupValidation();
        var paperMail = new PaperMailBackupValidation();
        var templateLayouts = new EqslTemplateLayout();
        com.bi1kbu.qsl.telemetry.TelemetrySettings telemetrySettings = null;
        var fontIds = new HashSet<String>();
        var fontReferences = new HashSet<String>();
        var telemetryLogSites = new HashSet<String>();
        for (var record : manifest.records()) {
            var type = BackupCatalog.byKind(record.kind());
            String expected = "data/" + record.kind() + "/" + name(record.name()) + ".json";
            if (!expected.equals(record.path()) || !paths.add(expected) || record.size() < 0) {
                throw invalid("业务清单路径重复或无效");
            }
            var path = stage.resolve(expected);
            if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS) || Files.size(path) != record.size()
                || !BackupArchive.sha256(path).equals(record.sha256())) {
                throw invalid("业务记录大小或摘要不一致: " + record.kind() + "/" + record.name());
            }
            // Halo derives a typed Extension's identity from @GVK, so check the original JSON first.
            var raw = BackupJson.read(path, JsonNode.class);
            if (!QslStorage.API_VERSION.equals(raw.path("apiVersion").textValue())
                || !record.kind().equals(raw.path("kind").textValue())) {
                throw invalid("备份记录的数据分组、版本或类型不匹配: " + record.kind() + "/" + record.name());
            }
            var value = BackupJson.convert(raw, type);
            if (value.getMetadata() == null || !record.name().equals(value.getMetadata().getName())
                || value.getMetadata().getDeletionTimestamp() != null) {
                throw invalid("业务记录身份或删除状态无效");
            }
            if (value instanceof SharedContestPreset shared) {
                var spec = shared.getSpec();
                if (spec == null || spec.name() == null || spec.name().isBlank()) {
                    throw invalid("备份缺少共享竞赛预设名称: " + record.name());
                }
                validateContestPreset(spec.preset(), record.name());
            }
            if (value instanceof Activity activity) {
                var details = activity.details();
                if (activity.effectiveMode() == Activity.Mode.CONTEST) {
                    validateContestPreset(details.contestPreset(), record.name());
                    if (details.regularPreset() != null) {
                        throw invalid("备份中的竞赛活动含常规活动字段预设: " + record.name());
                    }
                } else if (details.regularPreset() != null) {
                    validateRegularPreset(details.regularPreset(), record.name());
                }
            }
            if (value instanceof CallsignInstance instance) {
                instanceIds.add(record.name());
                String callsign = instance.getSpec() == null ? null : instance.getSpec().callsign();
                if (callsign == null || callsign.isBlank()) {
                    throw invalid("呼号实例缺少主呼号: " + record.name());
                }
                String key = CallsignProfile.mainCallsignKey(callsign);
                if (key.equals("ALL")) {
                    throw invalid("呼号实例使用全站网格统计保留主呼号 all: " + record.name());
                }
                String previous = callsignOwners.putIfAbsent(key, record.name());
                if (previous != null) {
                    throw invalid("备份中主呼号重复: " + key + " (" + previous + ", " + record.name() + ")");
                }
            }
            if (value instanceof CardApplication application && application.getConfirmedCallSubject() != null) {
                if (application.getSpec() == null) { throw invalid("备份中的申请资料缺失: " + record.name()); }
                try { application.requireValidConfirmedCallSubject(); }
                catch (ResponseStatusException badSubject) {
                    throw invalid("备份中的申请呼号主体无效: " + record.name());
                }
            }
            if (value instanceof EqslFont font) {
                Path fontPath = BackupFiles.fontArchivePath(stage, font);
                if (!fontIds.add(record.name()) || !paths.add("fonts/" + record.name())) {
                    throw invalid("备份中的电子卡字体编号重复");
                }
                try { EqslFontFiles.parse(EqslFontFiles.readAt(fontPath, font)); }
                catch (ResponseStatusException invalidFont) {
                    throw invalid("备份中的电子卡字体文件无效: " + record.name());
                }
            }
            if (value instanceof CardDesign design && design.getSpec() != null) {
                designInstances.put(record.name(), design.getSpec().callsignId());
            }
            if (value instanceof Card card) {
                String key = card.getDesignLayoutKey();
                if (key == null ? card.getPrintSide() != null || card.getPrintImage() != null
                    : card.getPrintSide() == null || !key.matches("dl1-[a-f0-9]{64}")) {
                    throw invalid("备份中的卡片打印版式快照不完整: " + record.name());
                }
            }
            if (value instanceof PrintTemplateBinding binding) {
                try { binding.validateStored(); }
                catch (ResponseStatusException | IllegalArgumentException error) {
                    throw invalid("备份中的套打关联无效: " + record.name());
                }
                String key = binding.activeKey();
                if (key != null && !bindingKeys.add(key)) {
                    throw invalid("同一卡款用途的套打关联重复: " + record.name());
                }
                bindings.add(binding.getSpec());
            }
            if (value instanceof PrintConfiguration configuration) {
                try { configuration.validateStored(); }
                catch (ResponseStatusException | IllegalArgumentException invalidConfiguration) {
                    throw invalid("备份中的打印配置无效: " + record.name());
                }
                var spec = configuration.getSpec();
                printInstances.put(record.name(), spec.callsignId());
                if (spec.kind() == PrintConfiguration.Kind.TEMPLATE) { printTemplates.add(record.name()); }
                String key = spec.calibrationKey();
                if (key != null && !calibrationKeys.add(key)) {
                    throw invalid("同一呼号实例中打印机标定重复: " + record.name());
                }
            }
            if (value instanceof EqslTemplate template) {
                validateTemplateInput(path);
                validateTemplate(template, templateLayouts, templateImages);
                fontReferences.addAll(EqslTemplateLayout.fontIds(template.getSpec().layout()));
                templateInstances.put(record.name(), template.getSpec().callsignId());
            }
            if (value instanceof com.bi1kbu.qsl.eqsl.mailtemplate.EqslMailTemplate mail) {
                var spec = mail.getSpec();
                if (spec == null || spec.callsignId() == null || spec.callsignId().isBlank()
                    || spec.name() == null || spec.name().isBlank() || spec.name().length() > 128) {
                    throw invalid("邮件模板缺少必需资料或所属实例: " + record.name());
                }
                try { com.bi1kbu.qsl.eqsl.mailtemplate.EqslMailTemplateText.validate(spec.subject(), spec.body()); }
                catch (ResponseStatusException badText) { throw invalid("邮件模板文字无效: " + record.name()); }
                eqslInstances.put(record.kind() + "/" + record.name(), spec.callsignId());
            }
            if (value instanceof com.bi1kbu.qsl.eqsl.qrz.QrzSettings settings) {
                var spec = settings.getSpec();
                if (spec == null || spec.scope() == null || spec.scope().isBlank() || spec.method() == null) {
                    throw invalid("QRZ配置缺少所属实例或读取方式: " + record.name());
                }
            }
            if (value instanceof com.bi1kbu.qsl.telemetry.TelemetrySettings settings) {
                if (telemetrySettings != null) { throw invalid("统计参与设置应为单例"); }
                telemetrySettings = settings;
            }
            if (value instanceof com.bi1kbu.qsl.telemetry.TelemetryReportLog log) {
                TelemetryLogBackupValidation.validate(log);
                telemetryLogSites.add(log.getSpec().siteId());
            }
            eqsl.accept(value, path);
            selfProfiles.accept(value);
            paperMail.accept(value);
            TeamMailBackupValidation.validate(value);
            references.addAll(BackupCatalog.collectAttachmentNames(value));
        }
        TelemetryBackup.validate(stage, manifest.telemetryCredential(), telemetrySettings, paths);
        if (!telemetryLogSites.isEmpty() && (telemetrySettings == null
            || !telemetryLogSites.equals(Set.of(telemetrySettings.getSpec().siteId())))) {
            throw invalid("上报日志与备份中的统计身份不一致");
        }
        fontReferences.addAll(eqsl.fontReferences());
        fontReferences.remove(EqslFonts.DEFAULT_ID);
        if (!fontIds.containsAll(fontReferences)) { throw invalid("备份缺少电子卡模板或快照引用的字体"); }
        eqsl.finish(instanceIds);
        selfProfiles.finish();
        paperMail.finish(instanceIds);
        for (var entry : printInstances.entrySet()) {
            if (!instanceIds.contains(entry.getValue())) {
                throw invalid("打印配置所属呼号实例不在备份中: " + entry.getKey());
            }
        }
        // 允许保留已删除的目标和过期的确认依据，恢复后按当前内容重新判断状态。
        for (var binding : bindings) {
            if (!binding.callsignId().equals(designInstances.get(binding.cardDesignId()))
                || !printTemplates.contains(binding.templateId())
                || !binding.callsignId().equals(printInstances.get(binding.templateId()))) {
                throw invalid("套打关联缺少同一实例的卡款或模板: " + binding.cardDesignId());
            }
        }
        for (var template : templateInstances.entrySet()) {
            if (!instanceIds.contains(template.getValue())) {
                throw invalid("电子卡模板所属呼号实例不在备份中: " + template.getKey());
            }
        }
        for (var entry : eqslInstances.entrySet()) {
            if (!instanceIds.contains(entry.getValue())) { throw invalid("电子卡资料所属实例不在备份中: " + entry.getKey()); }
        }
        var attachmentNames = new HashSet<String>();
        var physicalPaths = new HashSet<String>();
        for (var attachment : manifest.attachments()) {
            if (!attachmentNames.add(name(attachment.name()))) { throw invalid("附件清单名称重复"); }
            if (attachment.metadataPath() != null && !paths.add(attachment.metadataPath())) {
                throw invalid("附件清单路径重复");
            }
            if (attachment.filePath() != null && !paths.add(attachment.filePath())) { throw invalid("附件文件路径重复"); }
            if (attachment.relativePath() != null && !physicalPaths.add(attachment.relativePath())) {
                throw invalid("多个附件占用同一本地文件路径，请先整理源站附件");
            }
            files.validateArchiveAttachment(attachment, stage);
            if (attachment.metadataPath() != null) {
                var source = BackupJson.read(stage.resolve(attachment.metadataPath()), Attachment.class);
                if (eqsl.attachment(source, attachment)) { references.add(attachment.name()); }
            }
            String templateImagePath = templateImages.get(attachment.name());
            if (templateImagePath != null && attachment.metadataPath() != null) {
                var source = BackupJson.read(stage.resolve(attachment.metadataPath()), Attachment.class);
                String permalink = source.getStatus() == null ? null : source.getStatus().getPermalink();
                String savedPath = null;
                try { if (permalink != null) { savedPath = URI.create(permalink).getRawPath(); } }
                catch (IllegalArgumentException malformed) {
                    throw invalid("电子卡底图附件访问地址无效: " + attachment.name());
                }
                if (!templateImagePath.equals(savedPath)) {
                    throw invalid("电子卡底图保存路径与附件不一致: " + attachment.name());
                }
            }
        }
        if (!references.equals(attachmentNames)) { throw invalid("附件清单未完整对应业务的当前和历史引用"); }
        try (var actual = Files.walk(stage)) {
            Set<String> present = new HashSet<>();
            for (var path : actual.filter(Files::isRegularFile).toList()) {
                present.add(stage.relativize(path).toString().replace('\\', '/'));
            }
            if (!paths.equals(present)) { throw invalid("备份包含未列入清单的文件或缺少必要文件"); }
        }
        return manifest;
    }

    private static void validateContestPreset(ContestPreset preset, String name) {
        final ContestPreset normalized;
        try { normalized = ContestPreset.validated(preset); }
        catch (ResponseStatusException failure) { throw invalid("备份中的竞赛预设无效: " + name); }
        if (!normalized.equals(preset)) throw invalid("备份中的竞赛预设格式尚未规范化: " + name);
    }

    private static void validateRegularPreset(ContestPreset preset, String name) {
        final ContestPreset normalized;
        try { normalized = ContestPreset.validatedRegularPreset(preset); }
        catch (ResponseStatusException failure) { throw invalid("备份中的常规活动字段预设无效: " + name); }
        if (!normalized.equals(preset)) throw invalid("备份中的常规活动字段预设格式尚未规范化: " + name);
    }

    private static void validateTemplate(EqslTemplate template, EqslTemplateLayout layouts,
                                         Map<String, String> imagePaths) {
        String id = template.getMetadata().getName();
        var spec = template.getSpec();
        if (spec == null || spec.callsignId() == null || spec.callsignId().isBlank()
            || spec.name() == null || spec.name().isBlank()) {
            throw invalid("电子卡模板缺少必需资料或所属呼号实例: " + id);
        }
        try { layouts.validate(spec.layout()); }
        catch (ResponseStatusException invalidLayout) {
            throw new ResponseStatusException(HttpStatus.CONFLICT,
                "电子卡模板布局无效: " + id + " (" + invalidLayout.getReason() + ")", invalidLayout);
        }
        if (template.getImage() == null || template.getRetainedImages() == null
            || template.getRetainedImages().stream().anyMatch(java.util.Objects::isNull)) {
            throw invalid("电子卡模板缺少底图或历史图片引用无效: " + id);
        }
        for (var image : template.imagesForRetention()) {
            String attachmentName = name(image.attachmentName());
            String path = image.path();
            try {
                if (path == null || !path.startsWith("/") || path.startsWith("//") || path.length() < 2
                    || !path.equals(URI.create(path).getRawPath())) {
                    throw invalid("电子卡模板图片路径无效: " + id);
                }
            } catch (IllegalArgumentException malformed) {
                throw invalid("电子卡模板图片路径无效: " + id);
            }
            String previous = imagePaths.putIfAbsent(attachmentName, path);
            if (previous != null && !previous.equals(path)) {
                throw invalid("同一电子卡底图附件存在不同保存路径: " + attachmentName);
            }
        }
    }

    private static void validateTemplateInput(Path path) throws IOException {
        // Backup uses Jackson 2, which does not apply the API's Jackson 3 input annotations.
        // Inspect original tokens before accepting dimensions or vertical-alignment coercion.
        JsonNode layout = BackupJson.read(path, JsonNode.class).path("spec").path("layout");
        validateLayoutInput(layout);
    }

    static void validateLayoutInput(JsonNode layout) {
        if (layout.isMissingNode() || layout.isNull()) { return; }
        requireTemplateInteger(layout.path("width"));
        requireTemplateInteger(layout.path("height"));
        for (JsonNode element : layout.path("elements")) {
            for (String field : List.of("x", "y", "width", "height")) {
                requireTemplateInteger(element.path(field));
            }
            JsonNode vertical = element.path("verticalAlignment");
            if (!vertical.isMissingNode() && !vertical.isNull()
                && (!vertical.isTextual() || !Set.of("TOP", "MIDDLE", "BOTTOM").contains(vertical.textValue()))) {
                throw invalid("电子卡模板垂直对齐必须使用 TOP、MIDDLE 或 BOTTOM 字符串");
            }
        }
    }

    private static void requireTemplateInteger(JsonNode value) {
        if (!value.isIntegralNumber() || !value.canConvertToLong()) {
            throw invalid("电子卡模板画布尺寸、文本框位置和尺寸必须使用 JSON 整数");
        }
    }

    public Extension read(Path stage, BackupManifest.RecordFile record) throws IOException {
        return BackupJson.read(stage.resolve(record.path()), BackupCatalog.byKind(record.kind()));
    }

    public void requireEmpty() {
        requireEmpty(BackupCatalog.types());
    }

    public void requireEmptyBusiness() {
        // 两代插件共用站点遥测。迁移只创建独立业务对象，不能因遥测阻断，也不能覆盖其历史。
        requireEmpty(BackupCatalog.businessTypes().stream().filter(type ->
            type != TelemetrySettings.class && type != TelemetryReportLog.class && type != DailyAudit.class).toList());
        if (Boolean.TRUE.equals(client.listAll(DailyAudit.class, ListOptions.builder().build(), Sort.unsorted())
            .any(day -> !telemetryOnly(day)).block())) {
            throw invalid("目标已有QSL业务数据，不能迁移: DailyAudit");
        }
    }

    private static boolean telemetryOnly(DailyAudit day) {
        var spec = day.getSpec();
        return spec != null && spec.date() != null && !spec.entries().isEmpty()
            && day.getMetadata() != null && day.getMetadata().getName() != null
            && day.getMetadata().getName().matches(AuditWriter.dayName(spec.date()) + "-[0-9]{10}")
            && spec.entries().stream().allMatch(event -> event.recordedAt() != null
                && spec.date().equals(AuditWriter.dayOf(event.recordedAt())) && telemetryDecision(event));
    }

    private static boolean telemetryDecision(AuditEvent event) {
        if (event.callsignId() != null || !"TelemetrySettings".equals(event.resource())
            || !TelemetrySettings.NAME.equals(event.objectId()) || !"UPDATE".equals(event.action())
            || event.id() == null || !event.id().startsWith("telemetry:")
            || !TelemetryBackup.uuid(event.id().substring("telemetry:".length()))
            || event.actor() == null || event.actor().isBlank() || event.occurredAt() == null) { return false; }
        // 第 1 版参与审计没有授权协议字段，其他字段与第 2 版一致。
        var fields = new HashSet<String>();
        for (var change : event.changes()) {
            if (change.field() == null || !fields.add(change.field())) { return false; }
            boolean valid = switch (change.field()) {
                case "enabled", "included" -> booleanText(change.before()) && booleanText(change.after());
                case "siteUrl" -> (change.before() == null || TelemetryBackup.url(change.before()))
                    && TelemetryBackup.url(change.after());
                case "consentProtocolVersion" -> (change.before() == null || "2".equals(change.before()))
                    && (change.after() == null || "2".equals(change.after()));
                default -> false;
            };
            if (!valid) { return false; }
        }
        return fields.containsAll(Set.of("enabled", "included", "siteUrl"));
    }

    private static boolean booleanText(String value) {
        return "true".equals(value) || "false".equals(value);
    }

    private void requireEmpty(List<Class<? extends Extension>> types) {
        for (var type : types) {
            if (Boolean.TRUE.equals(client.listAll(type, ListOptions.builder().build(), Sort.unsorted()).hasElements().block())) {
                throw invalid("目标已有QSL业务数据，不能恢复: " + BackupCatalog.kind(type));
            }
        }
    }

    private static long add(long total, long size) {
        if (size < 0 || size > BackupArchive.DEFAULT_LIMIT - total) { throw invalid("备份内容超过1 GiB上限"); }
        return total + size;
    }

    private static String name(String name) {
        if (name == null || !name.matches("[A-Za-z0-9][A-Za-z0-9._-]{0,252}") || name.endsWith(".")) {
            throw invalid("备份对象名称无效");
        }
        return name;
    }

    private static ResponseStatusException invalid(String message) {
        return new ResponseStatusException(HttpStatus.CONFLICT, message);
    }
}
