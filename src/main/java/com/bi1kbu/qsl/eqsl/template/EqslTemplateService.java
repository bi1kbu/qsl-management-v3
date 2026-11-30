package com.bi1kbu.qsl.eqsl.template;

import static run.halo.app.extension.index.query.Queries.equal;

import com.bi1kbu.qsl.api.InputText;
import com.bi1kbu.qsl.api.ApiModels;
import com.bi1kbu.qsl.api.RequestIdentity;
import com.bi1kbu.qsl.audit.AuditEvent;
import com.bi1kbu.qsl.audit.AuditWriter;
import com.bi1kbu.qsl.callsign.CallsignService;
import com.bi1kbu.qsl.callsign.PermissionNode;
import com.bi1kbu.qsl.card.CardImage;
import com.bi1kbu.qsl.card.CardImageService;
import com.bi1kbu.qsl.eqsl.EqslOperations;
import com.bi1kbu.qsl.eqsl.render.EqslFonts;
import com.bi1kbu.qsl.eqsl.render.EqslPngRenderer;
import com.bi1kbu.qsl.qso.QsoService;
import com.bi1kbu.qsl.security.AccessControl.Actor;
import java.io.IOException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.UUID;
import org.springframework.data.domain.Sort;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;
import run.halo.app.extension.ListOptions;
import run.halo.app.extension.ReactiveExtensionClient;
import tools.jackson.databind.json.JsonMapper;

@Component
public class EqslTemplateService {
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final Sort ORDER = Sort.by(Sort.Order.desc("metadata.creationTimestamp"), Sort.Order.asc("metadata.name"));
    private final ReactiveExtensionClient client;
    private final CallsignService callsigns;
    private final EqslOperations operations;
    private final AuditWriter audit;
    private final CardImageService images;
    private final EqslBackgrounds backgrounds;
    private final EqslTemplateLayout layouts;
    private final EqslFonts fonts;
    private final QsoService qsos;

    public EqslTemplateService(ReactiveExtensionClient client, CallsignService callsigns, EqslOperations operations,
                               AuditWriter audit, CardImageService images, EqslBackgrounds backgrounds,
                               EqslTemplateLayout layouts, EqslFonts fonts, QsoService qsos) {
        this.client = client; this.callsigns = callsigns; this.operations = operations; this.audit = audit;
        this.images = images; this.backgrounds = backgrounds; this.layouts = layouts; this.fonts = fonts; this.qsos = qsos;
    }

    public Mono<EqslTemplateModels.View> create(Actor actor, String scope, EqslTemplateModels.Create input) {
        return operations.run(() -> callsigns.requireManagement(actor, scope, PermissionNode.P03).flatMap(instance -> {
            if (input == null) { throw InputText.invalid("须提供电子卡模板"); }
            var command = command(input.name(), input.enabled(), input.imageAttachmentName(), input.layout());
            String id = RequestIdentity.name("eqsl-template", scope + ":" + actor.username(), input.requestId());
            String digest = digest(command);
            return client.fetch(EqslTemplate.class, id).flatMap(existing -> {
                if (!scope.equals(existing.getSpec().callsignId()) || !actor.username().equals(existing.getSpec().createdBy())
                    || !digest.equals(existing.getCreationDigest())) {
                    return Mono.error(conflict("此请求编号已用于其他电子卡模板内容，请重新发起"));
                }
                // A replay can finish its CREATE, but must not complete or overwrite a subsequent edit.
                return existing.getPendingAudit() != null && "CREATE".equals(existing.getPendingAudit().action())
                    ? savePendingAudit(existing) : Mono.just(existing);
            }).switchIfEmpty(Mono.defer(() -> fonts.requireSelectable(EqslTemplateLayout.fontIds(command.layout()))
                .then(Mono.defer(() -> backgrounds.select(actor, command.attachment()))).flatMap(image -> {
                Instant now = Instant.now();
                var template = new EqslTemplate();
                template.setMetadata(RequestIdentity.metadata(id));
                template.setSpec(new EqslTemplate.Spec(scope, command.name(), command.enabled(), command.layout(),
                    actor.username(), now, actor.username(), now));
                template.setImage(image);
                template.setBusinessRevision(UUID.randomUUID().toString());
                template.setCreationDigest(digest);
                template.setPendingAudit(new AuditEvent(id + ":create", now, actor.username(), scope,
                    "EqslTemplate", id, "CREATE", changes(null, null, template.getSpec(), image)));
                return operations.write(client.create(template)).flatMap(this::savePendingAudit);
            }))).flatMap(this::view);
        }));
    }

    public Mono<EqslTemplateModels.View> update(Actor actor, String scope, String id, EqslTemplateModels.Update input) {
        return operations.run(() -> callsigns.requireManagement(actor, scope, PermissionNode.P03)
            .then(Mono.defer(() -> requireTemplate(scope, id))).flatMap(template -> {
                if (input == null || input.version() == null || input.version() < 0
                    || input.businessRevision() == null || input.businessRevision().isBlank()) {
                    throw InputText.invalid("须提供模板当前版本和业务修订标识");
                }
                if (template.getPendingAudit() != null) { throw conflict("模板尚有审计待补记，请先补记"); }
                if (!input.version().equals(template.getMetadata().getVersion())
                    || !input.businessRevision().equals(template.getBusinessRevision())) {
                    throw conflict("电子卡模板已改变，请重新读取后编辑");
                }
                var command = command(input.name(), input.enabled(), input.imageAttachmentName(), input.layout());
                CardImage previousImage = template.getImage();
                return fonts.requireSelectable(EqslTemplateLayout.newFontIds(command.layout(), template.getSpec().layout()))
                    .then(Mono.defer(() -> chooseImage(actor, command.attachment(), template))).flatMap(image -> {
                    var before = template.getSpec();
                    Instant now = Instant.now();
                    var after = new EqslTemplate.Spec(scope, command.name(), command.enabled(), command.layout(),
                        before.createdBy(), before.createdAt(), actor.username(), now);
                    var changes = changes(before, previousImage, after, image);
                    if (changes.isEmpty()) { return Mono.just(template); }
                    if (!Objects.equals(previousImage, image)) { template.retainCurrentImage(); }
                    template.setImage(image);
                    template.setSpec(after);
                    template.setBusinessRevision(UUID.randomUUID().toString());
                    template.setPendingAudit(new AuditEvent(id + ":update:" + UUID.randomUUID(), now, actor.username(),
                        scope, "EqslTemplate", id, "UPDATE", changes));
                    return operations.write(client.update(template)).flatMap(this::savePendingAudit);
                }).flatMap(this::view);
            }));
    }

    public Mono<EqslTemplateModels.View> get(Actor actor, String scope, String id) {
        return operations.run(() -> callsigns.requireCardContinuation(actor, scope)
            .then(Mono.defer(() -> requireTemplate(scope, id))).flatMap(this::view));
    }

    /** Caller holds EqslOperations while fixing a send plan; do not reacquire its queue here. */
    public Mono<EqslTemplate.Snapshot> snapshot(Actor actor, String scope, String id) {
        return callsigns.requireOperation(actor, scope, PermissionNode.P03).then(Mono.defer(() -> enabledSnapshot(scope, id)))
            .flatMap(snapshot -> images.view(snapshot.image()).filter(EqslTemplateService::hasAvailableBackground)
                .switchIfEmpty(Mono.error(conflict("卡图模板的底图不可用，请刷新模板列表后重选")))
                .thenReturn(snapshot));
    }

    /** Existing cards may continue after an instance is blocked; template editing remains restricted. */
    public Mono<EqslTemplate.Snapshot> snapshotForContinuation(Actor actor, String scope, String id) {
        return callsigns.requireCardContinuation(actor, scope).then(Mono.defer(() -> enabledSnapshot(scope, id)));
    }

    private Mono<EqslTemplate.Snapshot> enabledSnapshot(String scope, String id) {
        return requireTemplate(scope, id).map(template -> {
                if (!enabledForBuild(template)) {
                    throw conflict("电子卡模板已停用或有审计待补记，不能用于制卡");
                }
                return new EqslTemplate.Snapshot(id, template.getBusinessRevision(), template.getSpec().name(),
                    layouts.validate(template.getSpec().layout()), template.getImage());
            });
    }

    /** Renders the frozen plan, not the current mutable template. The caller owns authorization. */
    public Mono<byte[]> renderSnapshot(EqslTemplate.Snapshot snapshot, ApiModels.QsoView qso) {
        return Mono.defer(() -> {
            var layout = layouts.validate(snapshot.layout());
            return render(layout, qso, backgrounds.load(snapshot.image()));
        });
    }

    public Mono<EqslTemplateModels.Templates> list(Actor actor, String scope, int page, int size, String keyword,
                                                   boolean availableOnly) {
        return operations.run(() -> (availableOnly
            ? callsigns.requireOperation(actor, scope, PermissionNode.P03)
            : callsigns.requireCardContinuation(actor, scope)).flatMap(instance -> {
            if (page < 1 || size < 1 || size > 100) { throw InputText.invalid("页码须大于 0，每页条数须为 1–100"); }
            String query = InputText.optional(keyword, "搜索文字", 128);
            var options = ListOptions.builder().andQuery(equal("spec.callsignId", scope)).build();
            var matching = client.listAll(EqslTemplate.class, options, ORDER)
                .filter(template -> scope.equals(template.getSpec().callsignId()))
                .filter(template -> query == null || template.getSpec().name().toLowerCase(Locale.ROOT)
                    .contains(query.toLowerCase(Locale.ROOT)));
            long offset = (long) (page - 1) * size;
            if (availableOnly) {
                return matching.filter(EqslTemplateService::enabledForBuild).concatMap(this::view)
                    .filter(template -> hasAvailableBackground(template.image())).collectList()
                    .map(all -> new EqslTemplateModels.Templates(
                        all.stream().skip(offset).limit(size).toList(), page, size, all.size()));
            }
            return matching.collectList()
                .flatMap(all -> Flux.fromIterable(all.stream().skip(offset).limit(size).toList()).concatMap(this::view)
                    .collectList().map(items -> new EqslTemplateModels.Templates(items, page, size, all.size())));
        }));
    }

    private static boolean enabledForBuild(EqslTemplate template) {
        return template.getSpec().enabled() && template.getPendingAudit() == null;
    }

    private static boolean hasAvailableBackground(CardImageService.ImageView image) {
        return image != null && image.url() != null && image.unavailableReason() == null;
    }

    public Mono<EqslTemplateModels.View> retryAudit(Actor actor, String scope, String id) {
        return operations.run(() -> callsigns.requireManagement(actor, scope, PermissionNode.P03)
            .then(Mono.defer(() -> requireTemplate(scope, id))).flatMap(this::savePendingAudit).flatMap(this::view));
    }

    public Mono<EqslTemplateModels.Options> options(Actor actor, String scope) {
        return callsigns.requireOperation(actor, scope, PermissionNode.P03).then(Mono.defer(fonts::options))
            .map(options -> new EqslTemplateModels.Options(
            options, EqslTemplateText.FIELDS, new EqslTemplateModels.Limits(EqslPngRenderer.MAX_DIMENSION,
                EqslPngRenderer.MAX_PIXELS, EqslPngRenderer.MAX_TEXT_BOXES, EqslPngRenderer.MAX_TEXT_LENGTH,
                EqslPngRenderer.MAX_TOTAL_TEXT_LENGTH, EqslPngRenderer.MAX_FONT_SIZE), true));
    }

    public Mono<EqslTemplateModels.ValidatedDraft> validateJson(Actor actor, String scope, String templateId, String text) {
        return operations.run(() -> callsigns.requireManagement(actor, scope, PermissionNode.P03).flatMap(instance -> {
            var input = EqslTemplateJson.read(text, EqslTemplateModels.Draft.class);
            String id = InputText.optional(templateId, "模板编号", 128);
            return id == null ? validateDraft(actor, input, null)
                : requireTemplate(scope, id).flatMap(template -> validateDraft(actor, input, template));
        }));
    }

    private Mono<EqslTemplateModels.ValidatedDraft> validateDraft(Actor actor, EqslTemplateModels.Draft input,
                                                                  EqslTemplate template) {
        if (template != null && template.getPendingAudit() != null) { throw conflict("模板有审计待补记，请先补记"); }
        if (input.enabled() == null) { throw InputText.invalid("须明确是否启用模板"); }
        String name = EqslTemplateJson.name(input.name());
        var layout = layouts.validate(input.layout());
        var previousLayout = template == null ? null : template.getSpec().layout();
        var selectable = fonts.requireSelectable(EqslTemplateLayout.newFontIds(layout, previousLayout));
        var ignored = new EqslTemplateModels.ValidatedDraft(name, input.enabled(), layout, null, true);
        return selectable.then(Mono.defer(() -> {
            String attachment = InputText.optional(input.imageAttachmentName(), "底图附件编号", 253);
            if (attachment == null) {
                return Mono.just(new EqslTemplateModels.ValidatedDraft(name, input.enabled(), layout, null, false));
            }
            var selected = template == null ? backgrounds.select(actor, attachment) : chooseImage(actor, attachment, template);
            return selected.flatMap(images::view).filter(image -> image.url() != null)
                .map(image -> new EqslTemplateModels.ValidatedDraft(name, input.enabled(), layout, image, false))
                .defaultIfEmpty(ignored);
        }).onErrorResume(ResponseStatusException.class, failure -> {
            var status = failure.getStatusCode();
            // Only known attachment failures can be ignored. The layout and font checks run outside this fallback.
            if (status == HttpStatus.BAD_REQUEST || status == HttpStatus.CONFLICT
                || status == HttpStatus.SERVICE_UNAVAILABLE && failure.getCause() instanceof IOException) {
                return Mono.just(ignored);
            }
            return Mono.error(failure);
        }));
    }

    public Mono<byte[]> preview(Actor actor, String scope, EqslTemplateModels.Preview input) {
        return operations.run(() -> callsigns.requireOperation(actor, scope, PermissionNode.P03).flatMap(instance -> {
            if (input == null) { throw InputText.invalid("须提供预览内容"); }
            var layout = layouts.validate(input.layout());
            String qsoId = InputText.required(input.qsoId(), "通联编号", 128);
            String attachment = InputText.required(input.imageAttachmentName(), "底图附件编号", 253);
            String templateId = InputText.optional(input.templateId(), "模板编号", 128);
            Mono<java.awt.image.BufferedImage> image = templateId == null
                ? fonts.requireSelectable(EqslTemplateLayout.fontIds(layout)).then(Mono.defer(() -> backgrounds.loadSelected(actor, attachment)))
                : requireTemplate(scope, templateId).flatMap(template -> {
                    if (template.getPendingAudit() != null) { throw conflict("模板有审计待补记，请先补记"); }
                    // Disabled templates may be inspected by maintainers while editing, but are not usable by operators.
                    return (template.getSpec().enabled() ? Mono.just(template)
                        : callsigns.requireManagement(actor, scope, PermissionNode.P03).thenReturn(template))
                        .flatMap(current -> fonts.requireSelectable(EqslTemplateLayout.newFontIds(layout, current.getSpec().layout()))
                            .then(Mono.defer(() -> current.getImage() != null && current.getImage().attachmentName().equals(attachment)
                                ? backgrounds.load(current.getImage()) : backgrounds.loadSelected(actor, attachment))));
                });
            // QsoService owns current instance-read access; no P02 operation permission is invented for a read.
            return qsos.get(actor, scope, qsoId).flatMap(qso -> {
                if (qso.deleted()) { throw conflict("已删除的通联不能用于电子卡预览"); }
                return render(layout, qso, image);
            });
        }));
    }

    private Mono<byte[]> render(EqslTemplateModels.Layout layout, ApiModels.QsoView qso,
                                Mono<java.awt.image.BufferedImage> image) {
        return image.flatMap(background -> fonts.load(EqslTemplateLayout.fontIds(layout)).flatMap(loaded ->
                Mono.fromCallable(() -> new EqslPngRenderer().render(layout.width().intValue(), layout.height().intValue(),
                    background, layout.backgroundFit(), layouts.resolve(layout, EqslTemplateText.values(qso), loaded)))
                    .subscribeOn(Schedulers.boundedElastic())))
            .onErrorMap(EqslPngRenderer.TextBoxException.class, error -> InputText.invalid(error.getMessage()));
    }

    private Mono<CardImage> chooseImage(Actor actor, String attachment, EqslTemplate template) {
        CardImage existing = template.getImage();
        if (existing != null && existing.attachmentName().equals(attachment)) {
            return backgrounds.load(existing).thenReturn(existing);
        }
        return backgrounds.select(actor, attachment).map(image -> {
            if (existing != null && !existing.equals(image) && existing.path().equals(image.path())) {
                throw conflict("更换底图须选择不同路径的文件");
            }
            return image;
        });
    }

    private Mono<EqslTemplate> requireTemplate(String scope, String id) {
        return client.fetch(EqslTemplate.class, id).filter(template -> scope.equals(template.getSpec().callsignId()))
            .switchIfEmpty(Mono.error(new ResponseStatusException(HttpStatus.NOT_FOUND, "当前实例中不存在此电子卡模板")));
    }

    private Mono<EqslTemplateModels.View> view(EqslTemplate template) {
        return images.view(template.getImage()).map(image -> EqslTemplateModels.View.from(template, image))
            .defaultIfEmpty(EqslTemplateModels.View.from(template, null));
    }

    private Mono<EqslTemplate> savePendingAudit(EqslTemplate template) {
        if (template.getPendingAudit() == null) { return Mono.just(template); }
        return audit.append(template.getPendingAudit()).then(Mono.defer(() -> {
            template.setPendingAudit(null);
            return operations.write(client.update(template));
        })).onErrorMap(error -> new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,
            "电子卡模板已保存，审计追加或确认失败；请打开原记录补记，勿重新新增", error));
    }

    private Command command(String name, Boolean enabled, String attachment, EqslTemplateModels.Layout layout) {
        if (enabled == null) { throw InputText.invalid("须明确是否启用模板"); }
        return new Command(InputText.required(name, "模板名称", 128), enabled,
            InputText.required(attachment, "底图附件编号", 253), layouts.validate(layout));
    }

    private static String digest(Command command) {
        return RequestIdentity.digest(command.name(), Boolean.toString(command.enabled()), command.attachment(), json(command.layout()));
    }

    private static List<AuditEvent.Change> changes(EqslTemplate.Spec before, CardImage oldImage,
                                                  EqslTemplate.Spec after, CardImage image) {
        var changes = new ArrayList<AuditEvent.Change>();
        change(changes, "name", before == null ? null : before.name(), after.name());
        change(changes, "enabled", before == null ? null : Boolean.toString(before.enabled()), Boolean.toString(after.enabled()));
        change(changes, "layout", before == null ? null : json(before.layout()), json(after.layout()));
        change(changes, "imageAttachmentName", oldImage == null ? null : oldImage.attachmentName(), image.attachmentName());
        change(changes, "imagePath", oldImage == null ? null : oldImage.path(), image.path());
        return changes;
    }

    private static void change(List<AuditEvent.Change> changes, String field, String before, String after) {
        if (!Objects.equals(before, after)) { changes.add(new AuditEvent.Change(field, before, after)); }
    }
    private static String json(Object value) { return JSON.writeValueAsString(value); }
    private static ResponseStatusException conflict(String message) { return new ResponseStatusException(HttpStatus.CONFLICT, message); }
    private record Command(String name, boolean enabled, String attachment, EqslTemplateModels.Layout layout) { }
}
