package com.bi1kbu.qsl.eqsl.render;

import com.bi1kbu.qsl.api.InputText;
import com.bi1kbu.qsl.api.RequestIdentity;
import com.bi1kbu.qsl.audit.AuditEvent;
import com.bi1kbu.qsl.audit.AuditWriter;
import com.bi1kbu.qsl.eqsl.EqslOperations;
import com.bi1kbu.qsl.security.AccessControl;
import com.bi1kbu.qsl.security.AccessControl.Actor;
import java.awt.Font;
import java.io.IOException;
import java.time.Instant;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import org.springframework.data.domain.Sort;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;
import run.halo.app.extension.ListOptions;
import run.halo.app.extension.ReactiveExtensionClient;

@Component
public final class EqslFonts {
    public static final String DEFAULT_ID = "font-ec04cc376b34887cedbdf84074e2e226ed2761eeabdcb9173fc1dd7bfd153ef7";
    private static final String DEFAULT_RESOURCE = "/eqsl/fonts/NotoSansMonoCJKsc-Regular.otf";
    private static final View DEFAULT_VIEW = new View(DEFAULT_ID, "Noto 中文等宽黑体", "Noto Sans Mono CJK SC",
        16_393_784, true, null, false, true);
    private final ReactiveExtensionClient client;
    private final EqslFontFiles files;
    private final AccessControl access;
    private final EqslOperations operations;
    private final AuditWriter audit;
    private final Mono<Font> defaultFont = Mono.fromCallable(EqslFonts::loadDefault)
        .subscribeOn(Schedulers.boundedElastic()).cache();

    public EqslFonts(ReactiveExtensionClient client, EqslFontFiles files, AccessControl access,
                     EqslOperations operations, AuditWriter audit) {
        this.client = client;
        this.files = files;
        this.access = access;
        this.operations = operations;
        this.audit = audit;
    }

    public record Option(String id, String label, String family) { }
    public record View(String id, String label, String family, int size, boolean enabled,
                       Instant createdAt, boolean auditPending, boolean builtIn) { }

    public Mono<List<View>> list(Actor actor) {
        return operations.run(() -> requireSuperuser(actor)
            .thenMany(uploadedRecords().map(EqslFonts::view).startWith(DEFAULT_VIEW)).collectList());
    }

    public Mono<List<Option>> options() {
        return operations.run(() -> uploadedRecords().filter(font -> font.getSpec().enabled() && font.getPendingAudit() == null)
            .map(font -> new Option(font.getMetadata().getName(), font.getSpec().label(), font.getSpec().family()))
            .startWith(new Option(DEFAULT_ID, DEFAULT_VIEW.label() + "（默认）", DEFAULT_VIEW.family()))
            .collectList());
    }

    public Mono<View> upload(Actor actor, Mono<byte[]> body) {
        return requireSuperuser(actor).then(body).flatMap(bytes -> operations.run(() -> requireSuperuser(actor)
            .then(Mono.defer(() -> {
                String id = EqslFontFiles.identity(bytes);
                if (DEFAULT_ID.equals(id)) { return Mono.just(DEFAULT_VIEW); }
                return client.fetch(EqslFont.class, id).flatMap(existing -> Mono.fromCallable(() -> files.read(existing))
                    .subscribeOn(Schedulers.boundedElastic()).then(Mono.defer(() ->
                        existing.getPendingAudit() != null && "UPLOAD".equals(existing.getPendingAudit().action())
                            ? finish(existing) : Mono.just(existing))))
                    .switchIfEmpty(Mono.defer(() -> Mono.fromCallable(() -> {
                        Font physical = EqslFontFiles.parse(bytes);
                        Instant now = Instant.now();
                        var font = new EqslFont();
                        font.setMetadata(RequestIdentity.metadata(id));
                        font.setSpec(new EqslFont.Spec(physical.getFontName(Locale.ROOT), physical.getFamily(Locale.ROOT),
                            bytes.length, true, now));
                        files.save(font, bytes);
                        font.setPendingAudit(event(actor, font, now, "UPLOAD",
                            new AuditEvent.Change("label", null, font.getSpec().label())));
                        return font;
                    }).subscribeOn(Schedulers.boundedElastic())
                        .flatMap(font -> operations.write(client.create(font))).flatMap(this::finish)))
                    .map(EqslFonts::view);
            }))));
    }

    public Mono<View> disable(Actor actor, String id) {
        return operations.run(() -> requireSuperuser(actor).then(Mono.defer(() -> {
            if (DEFAULT_ID.equals(id)) { return Mono.error(conflict("内置默认字体不能停用")); }
            return require(id);
        })).flatMap(font -> {
            var before = font.getSpec();
            if (!before.enabled()) { return finish(font); }
            if (font.getPendingAudit() != null) { throw conflict("请先补记字体上传审计"); }
            font.setSpec(new EqslFont.Spec(before.label(), before.family(), before.size(), false, before.createdAt()));
            font.setPendingAudit(event(actor, font, Instant.now(), "DISABLE", new AuditEvent.Change("enabled", "true", "false")));
            return operations.write(client.update(font)).flatMap(this::finish);
        }).map(EqslFonts::view));
    }

    public Mono<View> retryAudit(Actor actor, String id) {
        return operations.run(() -> requireSuperuser(actor).then(Mono.defer(() -> require(id)))
            .flatMap(this::finish).map(EqslFonts::view));
    }

    /** Caller owns authorization. Only newly assigned font IDs must still be selectable. */
    public Mono<Void> requireSelectable(Set<String> ids) {
        return Flux.fromIterable(ids).filter(id -> !DEFAULT_ID.equals(id)).concatMap(id -> require(id).map(font -> {
            if (!font.getSpec().enabled() || font.getPendingAudit() != null) {
                throw conflict("电子卡字体已停用或有审计待补记，请重新选择字体");
            }
            return font;
        })).then();
    }

    public Mono<Map<String, Font>> load(Set<String> ids) {
        return Flux.fromIterable(ids).concatMap(id -> DEFAULT_ID.equals(id)
                ? defaultFont.map(font -> Map.entry(id, font))
                : require(id).flatMap(font -> Mono.fromCallable(() -> Map.entry(id, EqslFontFiles.parse(files.read(font))))
                    .subscribeOn(Schedulers.boundedElastic())))
            .collectMap(Map.Entry::getKey, Map.Entry::getValue);
    }

    private Flux<EqslFont> uploadedRecords() {
        return client.listAll(EqslFont.class, ListOptions.builder().build(), Sort.by("metadata.name"))
            .filter(font -> !DEFAULT_ID.equals(font.getMetadata().getName()));
    }

    private static Font loadDefault() throws IOException {
        try (var source = EqslFonts.class.getResourceAsStream(DEFAULT_RESOURCE)) {
            if (source == null) { throw new IllegalStateException("内置默认字体文件缺失"); }
            byte[] bytes = source.readNBytes(EqslFontFiles.MAX_BYTES + 1);
            if (!DEFAULT_ID.equals(EqslFontFiles.identity(bytes))) {
                throw new IllegalStateException("内置默认字体文件摘要不一致");
            }
            return EqslFontFiles.parse(bytes);
        }
    }

    private Mono<EqslFont> require(String id) {
        if (!EqslFontFiles.validId(id)) { return Mono.error(InputText.invalid("须选择有效的电子卡字体")); }
        return client.fetch(EqslFont.class, id).filter(font -> font.getMetadata().getDeletionTimestamp() == null)
            .switchIfEmpty(Mono.error(conflict("电子卡字体不存在，请重新选择字体")));
    }

    private Mono<Actor> requireSuperuser(Actor actor) {
        return access.actorFor(actor.username()).filter(Actor::superuser).switchIfEmpty(Mono.error(
            new ResponseStatusException(HttpStatus.FORBIDDEN, "需要站点超级管理员权限")));
    }

    private Mono<EqslFont> finish(EqslFont font) {
        if (font.getPendingAudit() == null) { return Mono.just(font); }
        return audit.append(font.getPendingAudit()).then(Mono.defer(() -> {
            font.setPendingAudit(null);
            return operations.write(client.update(font));
        })).onErrorMap(error -> new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,
            "字体状态已保存，审计待补记，请重新读取原记录", error));
    }

    private static AuditEvent event(Actor actor, EqslFont font, Instant now, String action, AuditEvent.Change change) {
        String id = font.getMetadata().getName();
        return new AuditEvent(id + ":" + action, now, actor.username(), null, "EqslFont", id, action, List.of(change));
    }

    private static View view(EqslFont font) {
        var spec = font.getSpec();
        return new View(font.getMetadata().getName(), spec.label(), spec.family(), spec.size(), spec.enabled(),
            spec.createdAt(), font.getPendingAudit() != null, false);
    }

    private static ResponseStatusException conflict(String message) {
        return new ResponseStatusException(HttpStatus.CONFLICT, message);
    }
}
