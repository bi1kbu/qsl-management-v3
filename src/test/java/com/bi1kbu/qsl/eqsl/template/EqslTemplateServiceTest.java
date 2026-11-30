package com.bi1kbu.qsl.eqsl.template;

import static com.bi1kbu.qsl.eqsl.template.EqslTemplateLayoutTest.element;
import static com.bi1kbu.qsl.eqsl.template.EqslTemplateLayoutTest.layout;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.bi1kbu.qsl.api.RequestIdentity;
import com.bi1kbu.qsl.api.ApiModels;
import com.bi1kbu.qsl.audit.AuditEvent;
import com.bi1kbu.qsl.audit.AuditWriter;
import com.bi1kbu.qsl.backup.QslMaintenance;
import com.bi1kbu.qsl.callsign.ActivityService;
import com.bi1kbu.qsl.callsign.CallsignInstance;
import com.bi1kbu.qsl.callsign.CallsignService;
import com.bi1kbu.qsl.callsign.PermissionNode;
import com.bi1kbu.qsl.card.CardImage;
import com.bi1kbu.qsl.card.CardImageService;
import com.bi1kbu.qsl.eqsl.EqslOperations;
import com.bi1kbu.qsl.eqsl.render.EqslFonts;
import com.bi1kbu.qsl.eqsl.render.EqslTestFonts;
import com.bi1kbu.qsl.eqsl.render.EqslPngRenderer.Alignment;
import com.bi1kbu.qsl.qso.Qso;
import com.bi1kbu.qsl.qso.QsoFields;
import com.bi1kbu.qsl.qso.QsoOperations;
import com.bi1kbu.qsl.qso.QsoReferences;
import com.bi1kbu.qsl.qso.QsoService;
import com.bi1kbu.qsl.security.AccessControl.Actor;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import javax.imageio.ImageIO;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.dao.OptimisticLockingFailureException;
import org.springframework.data.domain.Sort;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import run.halo.app.extension.ListOptions;
import run.halo.app.extension.ReactiveExtensionClient;
import run.halo.app.infra.utils.JsonUtils;

class EqslTemplateServiceTest {
    private final EqslFonts fonts = mock(EqslFonts.class);
    private final ReactiveExtensionClient client = mock(ReactiveExtensionClient.class);
    private final CallsignService callsigns = mock(CallsignService.class);
    private final AuditWriter audit = mock(AuditWriter.class);
    private final CardImageService images = mock(CardImageService.class);
    private final EqslBackgrounds backgrounds = mock(EqslBackgrounds.class);
    private final QslMaintenance maintenance = new QslMaintenance();
    private final EqslOperations operations = new EqslOperations(maintenance);
    private final QsoService qsos = new QsoService(client, callsigns, audit, new QsoOperations(maintenance),
        mock(QsoReferences.class), mock(ActivityService.class));
    private final EqslTemplateService service = new EqslTemplateService(client, callsigns, operations, audit,
        images, backgrounds, new EqslTemplateLayout(), fonts, qsos);
    private final Actor alice = new Actor("alice", false, true, true);
    private final Actor bob = new Actor("bob", false, false, true);
    private final Map<String, EqslTemplate> stored = new HashMap<>();
    private final Map<String, Qso> logs = new HashMap<>();
    private final Map<String, AuditEvent> events = new LinkedHashMap<>();
    private final CardImage firstImage = new CardImage("image-a", "/upload/a.png");
    private boolean revoked;

    @BeforeEach
    void setUp() {
        operations.indexesReady();
        when(fonts.options()).thenReturn(Mono.just(java.util.List.of()));
        when(fonts.requireSelectable(any())).thenReturn(Mono.empty());
        when(fonts.load(any())).thenReturn(Mono.just(EqslTestFonts.RENDER_FONTS));
        when(callsigns.requireAccessible(any(Actor.class), anyString())).thenAnswer(call ->
            revoked ? denied() : Mono.just(instance(call.getArgument(1))));
        when(callsigns.requireOperation(any(Actor.class), anyString(), any(PermissionNode.class)))
            .thenAnswer(call -> call.getArgument(2) == PermissionNode.P03
                ? callsigns.requireAccessible(call.getArgument(0), call.getArgument(1)) : denied());
        when(callsigns.requireManagement(any(Actor.class), anyString(), any(PermissionNode.class)))
            .thenAnswer(call -> alice.equals(call.getArgument(0))
                ? callsigns.requireAccessible(call.getArgument(0), call.getArgument(1)) : denied());
        when(callsigns.requireCardContinuation(any(Actor.class), anyString())).thenAnswer(call ->
            callsigns.requireAccessible(call.getArgument(0), call.getArgument(1)));
        var managerPermissions = mock(ApiModels.InstancePermissions.class);
        when(managerPermissions.p02Manage()).thenReturn(true);
        when(callsigns.permissions(eq(alice), any(CallsignInstance.class))).thenReturn(Mono.just(managerPermissions));
        when(client.fetch(eq(EqslTemplate.class), anyString())).thenAnswer(call -> Mono.fromSupplier(() -> copy(stored.get(call.getArgument(1)))));
        when(client.fetch(eq(Qso.class), anyString())).thenAnswer(call -> Mono.fromSupplier(() -> logs.get(call.getArgument(1))));
        when(client.listAll(eq(EqslTemplate.class), any(ListOptions.class), any(Sort.class)))
            .thenAnswer(call -> Flux.defer(() -> Flux.fromIterable(stored.values().stream().map(EqslTemplateServiceTest::copy).toList())));
        when(client.create(any(EqslTemplate.class))).thenAnswer(call -> Mono.fromSupplier(() -> {
            EqslTemplate value = call.getArgument(0);
            value.getMetadata().setVersion(1L);
            stored.put(value.getMetadata().getName(), copy(value));
            return value;
        }));
        successfulUpdates();
        successfulAudit();
        when(images.view(any(CardImage.class))).thenAnswer(call -> {
            CardImage value = call.getArgument(0);
            return Mono.just(new CardImageService.ImageView(value.attachmentName(), value.path(), value.path(), null));
        });
        when(backgrounds.select(alice, "image-a")).thenReturn(Mono.just(firstImage));
        when(backgrounds.load(any(CardImage.class))).thenReturn(Mono.fromSupplier(EqslTemplateServiceTest::background));
        when(backgrounds.loadSelected(any(Actor.class), anyString())).thenReturn(Mono.fromSupplier(EqslTemplateServiceTest::background));
        logs.put("qso-a", qso("qso-a", "instance-a"));
    }

    @Test
    void jsonDraftValidatesLayoutAndImageWithoutChangingTheSavedTemplate() {
        var existing = service.create(alice, "instance-a", create("原模板")).block();
        var shape = layout(element("box-a", "对方 {{call}}"));
        String draft = tools.jackson.databind.json.JsonMapper.builder().build().writeValueAsString(
            new EqslTemplateModels.Draft(" 排版草稿 ", false, "image-a", shape));
        var validated = service.validateJson(alice, "instance-a", existing.id(), draft).block();
        assertThat(validated.name()).isEqualTo("排版草稿");
        assertThat(validated.enabled()).isFalse();
        assertThat(validated.layout()).isEqualTo(shape);
        assertThat(validated.image().url()).isEqualTo("/upload/a.png");
        assertThat(validated.imageIgnored()).isFalse();
        assertThat(service.get(alice, "instance-a", existing.id()).block()).isEqualTo(existing);
        assertThat(events).hasSize(1);
        fails(404, () -> service.validateJson(alice, "instance-b", existing.id(), draft).block());
        fails(403, () -> service.validateJson(bob, "instance-a", existing.id(), draft).block());
    }

    @Test
    void jsonDraftSupportsAnEmptyBackgroundAndRejectsABadCanvas() {
        String draft = """
            {"name":"","enabled":true,"imageAttachmentName":null,
             "layout":{"width":800,"height":500,"backgroundFit":"COVER","elements":[]}}
            """;
        var validated = service.validateJson(alice, "instance-a", null, draft).block();
        assertThat(validated.layout().width()).isEqualTo(800);
        assertThat(validated.image()).isNull();
        assertThat(validated.imageIgnored()).isFalse();
        fails(400, () -> service.validateJson(alice, "instance-a", null, draft.replace("800", "1.5")).block());
        fails(400, () -> service.validateJson(alice, "instance-a", null, draft.replace("800", "9000")).block());
        fails(400, () -> service.validateJson(alice, "instance-a", null, draft.replace("\"imageAttachmentName\":null,", "")).block());
        assertThat(stored).isEmpty();
        assertThat(events).isEmpty();
    }

    @Test
    void unusableImportedImageIsIgnoredButValidationAndStorageFailuresAreStillReported() {
        String draft = """
            {"name":"排版","enabled":true,"imageAttachmentName":"unusable",
             "layout":{"width":960,"height":540,"backgroundFit":"COVER","elements":[]}}
            """;
        when(backgrounds.select(alice, "unusable")).thenReturn(
            Mono.error(new ResponseStatusException(HttpStatus.BAD_REQUEST, "请选择本人附件中的有效图片")));
        var validated = service.validateJson(alice, "instance-a", null, draft).block();
        assertThat(validated.imageIgnored()).isTrue();
        assertThat(validated.image()).isNull();
        assertThat(validated.layout().width()).isEqualTo(960);
        fails(400, () -> service.validateJson(alice, "instance-a", null, draft.replace("960", "-1")).block());

        when(backgrounds.select(alice, "unusable")).thenReturn(
            Mono.error(new ResponseStatusException(HttpStatus.CONFLICT, "底图文件不存在")));
        assertThat(service.validateJson(alice, "instance-a", null, draft).block().imageIgnored()).isTrue();
        when(backgrounds.select(alice, "unusable")).thenReturn(
            Mono.error(new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "附件服务暂不可用")));
        fails(503, () -> service.validateJson(alice, "instance-a", null, draft).block());
        assertThat(stored).isEmpty();
        assertThat(events).isEmpty();
    }

    @Test
    void createReplayKeepsCurrentEditedStateAndRejectsChangedRequestContent() {
        var input = create("原模板");
        var created = service.create(alice, "instance-a", input).block();
        assertThat(created.version()).isEqualTo(2L);
        assertThat(created.businessRevision()).isNotBlank();
        assertThat(created.auditPending()).isFalse();
        assertThat(service.create(alice, "instance-a", input).block()).isEqualTo(created);
        var updated = service.update(alice, "instance-a", created.id(), update(created, "更正模板", "image-a")).block();
        assertThat(service.create(alice, "instance-a", input).block()).isEqualTo(updated);
        assertThat(updated.createdBy()).isEqualTo(created.createdBy());
        assertThat(updated.createdAt()).isEqualTo(created.createdAt());
        assertThat(updated.businessRevision()).isNotEqualTo(created.businessRevision());
        fails(409, () -> service.create(alice, "instance-a", new EqslTemplateModels.Create(input.requestId(),
            "改变请求", true, "image-a", input.layout())).block());
        verify(backgrounds, times(1)).select(alice, "image-a");
        assertThat(stored).hasSize(1);
        assertThat(events).hasSize(2);
    }

    @Test
    void editRequiresBothObjectVersionAndBusinessRevisionAndDoesNotRewriteNoOp() {
        var view = service.create(alice, "instance-a", create("模板")).block();
        assertThat(service.update(alice, "instance-a", view.id(), update(view, view.name(), "image-a")).block()).isEqualTo(view);
        fails(400, () -> service.update(alice, "instance-a", view.id(), new EqslTemplateModels.Update(null,
            view.businessRevision(), "模板", true, "image-a", view.layout())).block());
        fails(400, () -> service.update(alice, "instance-a", view.id(), new EqslTemplateModels.Update(view.version(),
            null, "模板", true, "image-a", view.layout())).block());
        fails(409, () -> service.update(alice, "instance-a", view.id(), new EqslTemplateModels.Update(view.version(),
            UUID.randomUUID().toString(), "模板", true, "image-a", view.layout())).block());
        fails(409, () -> service.update(alice, "instance-a", view.id(), new EqslTemplateModels.Update(view.version() - 1,
            view.businessRevision(), "模板", true, "image-a", view.layout())).block());
        assertThat(events).hasSize(1);
        assertThat(stored.get(view.id()).getMetadata().getVersion()).isEqualTo(view.version());
    }

    @Test
    void changedImageRetainsHistoryAndAuditAndCollaboratorCanReuseOriginalImage() {
        var created = service.create(alice, "instance-a", create("模板")).block();
        when(callsigns.requireManagement(bob, "instance-a", PermissionNode.P03)).thenReturn(Mono.just(instance("instance-a")));
        var shared = service.update(bob, "instance-a", created.id(), update(created, "协作者更正", "image-a")).block();
        verify(backgrounds, never()).select(bob, "image-a");
        var next = new CardImage("image-b", "/upload/b.jpg");
        when(backgrounds.select(alice, "image-b")).thenReturn(Mono.just(next));
        var changed = service.update(alice, "instance-a", shared.id(), update(shared, shared.name(), "image-b")).block();
        assertThat(stored.get(changed.id()).imagesForRetention()).containsExactlyInAnyOrder(next, firstImage);
        assertThat(events.values()).flatExtracting(AuditEvent::changes)
            .contains(new AuditEvent.Change("imageAttachmentName", "image-a", "image-b"),
                new AuditEvent.Change("imagePath", "/upload/a.png", "/upload/b.jpg"));
    }

    @Test
    void auditFailureLeavesOnePersistedRecordAndRetryCompletesOriginalEvent() {
        var input = create("审计待补");
        when(audit.append(any(AuditEvent.class))).thenReturn(Mono.error(new IllegalStateException("audit unavailable")));
        fails(503, () -> service.create(alice, "instance-a", input).block());
        assertThat(stored).hasSize(1);
        var pending = stored.values().iterator().next();
        String eventId = pending.getPendingAudit().id();
        var view = service.get(alice, "instance-a", pending.getMetadata().getName()).block();
        assertThat(view.auditPending()).isTrue();
        fails(409, () -> service.update(alice, "instance-a", view.id(), update(view, "不能覆盖", "image-a")).block());
        successfulAudit();
        var recovered = service.retryAudit(alice, "instance-a", view.id()).block();
        assertThat(recovered.auditPending()).isFalse();
        assertThat(events).containsOnlyKeys(eventId);
        assertThat(service.create(alice, "instance-a", input).block()).isEqualTo(recovered);
        assertThat(stored).hasSize(1);
    }

    @Test
    void auditConfirmationUnknownFencesUntilRebuildAndDeduplicatedRecovery() {
        when(client.update(any(EqslTemplate.class))).thenReturn(Mono.error(new IllegalStateException("commit unknown")));
        fails(503, () -> service.create(alice, "instance-a", create("模板")).block());
        var pending = stored.values().iterator().next();
        assertThat(events).hasSize(1);
        fails(503, () -> service.get(alice, "instance-a", pending.getMetadata().getName()).block());
        successfulUpdates(); operations.indexesReady();
        when(fonts.requireSelectable(any())).thenReturn(Mono.empty());
        when(fonts.load(any())).thenReturn(Mono.just(EqslTestFonts.RENDER_FONTS));
        assertThat(service.retryAudit(alice, "instance-a", pending.getMetadata().getName()).block().auditPending()).isFalse();
        assertThat(events).hasSize(1);
    }

    @Test
    void scopeFilteringPermissionsAndQueryFailureCannotLeakOrReturnFalseSuccess() {
        var view = service.create(alice, "instance-a", create("中文模板")).block();
        service.create(alice, "instance-b", create("另一实例")).block();
        assertThat(service.list(bob, "instance-a", 1, 20, "中文", false).block().items()).extracting(EqslTemplateModels.View::id)
            .containsExactly(view.id());
        fails(404, () -> service.get(alice, "instance-b", view.id()).block());
        fails(403, () -> service.update(bob, "instance-a", view.id(), update(view, "越权", "image-a")).block());
        fails(403, () -> service.retryAudit(bob, "instance-a", view.id()).block());
        assertThat(service.options(bob, "instance-a").block().canPreview()).isTrue();
        revoked = true;
        fails(403, () -> service.get(alice, "instance-a", view.id()).block());
        fails(403, () -> service.list(bob, "instance-a", 1, 20, null, false).block());
        fails(403, () -> service.options(bob, "instance-a").block());
        fails(403, () -> service.preview(bob, "instance-a", preview(view.id(), "qso-a", view.layout())).block());
        revoked = false;
        var failure = new IllegalStateException("database unavailable");
        when(client.listAll(eq(EqslTemplate.class), any(ListOptions.class), any(Sort.class))).thenReturn(Flux.error(failure));
        assertThatThrownBy(() -> service.list(alice, "instance-a", 1, 20, null, false).block()).isSameAs(failure);
    }

    @Test
    void buildListFiltersBeforePagingAndPreparationRejectsDeletedBackground() {
        var first = service.create(alice, "instance-a", create("卡图甲")).block();
        var second = service.create(alice, "instance-a", create("卡图乙")).block();
        var disabled = create("停用");
        service.create(alice, "instance-a", new EqslTemplateModels.Create(disabled.requestId(), disabled.name(),
            false, disabled.imageAttachmentName(), disabled.layout())).block();
        var pending = service.create(alice, "instance-a", create("待补记")).block();
        stored.get(pending.id()).setPendingAudit(events.values().iterator().next());
        var deletedBackground = service.create(alice, "instance-a", create("底图已删除")).block();
        var deletedImage = new CardImage("missing", "/upload/missing.png");
        stored.get(deletedBackground.id()).setImage(deletedImage);
        when(images.view(deletedImage)).thenReturn(Mono.just(
            new CardImageService.ImageView(deletedImage.attachmentName(), deletedImage.path(), null, "原图片附件已删除")));
        service.create(alice, "instance-b", create("另一实例")).block();

        var page1 = service.list(bob, "instance-a", 1, 1, null, true).block();
        var page2 = service.list(bob, "instance-a", 2, 1, null, true).block();
        assertThat(page1.total()).isEqualTo(2);
        assertThat(page2.total()).isEqualTo(2);
        assertThat(page1.items()).hasSize(1);
        assertThat(page2.items()).hasSize(1);
        assertThat(java.util.List.of(page1.items().getFirst().id(), page2.items().getFirst().id()))
            .containsExactlyInAnyOrder(first.id(), second.id());
        assertThat(service.list(bob, "instance-a", 1, 20, "卡图甲", true).block().items())
            .extracting(EqslTemplateModels.View::id).containsExactly(first.id());
        assertThat(service.list(bob, "instance-a", 1, 20, null, false).block().total()).isEqualTo(5);
        fails(409, () -> service.snapshot(bob, "instance-a", deletedBackground.id()).block());
        revoked = true;
        fails(403, () -> service.list(bob, "instance-a", 1, 20, null, true).block());
    }

    @Test
    void actualQsoPreviewHonorsReadScopeAndAllowsPaperHoldWithoutBusinessWrites() throws Exception {
        var view = service.create(alice, "instance-a", create("模板")).block();
        logs.get("qso-a").setCardSuppressed(true);
        var png = service.preview(bob, "instance-a", preview(view.id(), "qso-a", layout(element("a", "{{call}} 感谢通联 {{freq}} MHz")))).block();
        var decoded = ImageIO.read(new ByteArrayInputStream(png));
        assertThat(decoded.getWidth()).isEqualTo(400);
        assertThat(decoded.getHeight()).isEqualTo(250);
        assertThat(stored.get(view.id()).getMetadata().getVersion()).isEqualTo(view.version());
        assertThat(events).hasSize(1);
        verify(backgrounds, times(1)).load(firstImage);
        verify(backgrounds, never()).loadSelected(bob, "image-a");
        verify(callsigns, never()).requireOperation(bob, "instance-a", PermissionNode.P02);
        fails(404, () -> service.preview(bob, "instance-a", preview(view.id(), "missing", view.layout())).block());
        logs.put("foreign", qso("foreign", "instance-b"));
        fails(404, () -> service.preview(bob, "instance-a", preview(view.id(), "foreign", view.layout())).block());
        logs.get("qso-a").setDeleted(true);
        fails(409, () -> service.preview(alice, "instance-a", preview(view.id(), "qso-a", view.layout())).block());
    }

    @Test
    void previewRejectsMissingGlyphOverflowAndIllegalPlaceholderWithoutWriting() {
        var small = new EqslTemplateModels.Element("tight", "A", 0L, 0L, 1L, 1L,
            EqslTestFonts.ID, 30d, "#000000", false, false, Alignment.LEFT, null);
        fails(400, () -> service.preview(alice, "instance-a", preview(null, "qso-a", layout(small))).block());
        fails(400, () -> service.preview(alice, "instance-a", preview(null, "qso-a", layout(element("missing", "\u0378")))).block());
        fails(400, () -> service.preview(alice, "instance-a", preview(null, "qso-a", layout(element("private", "{{address}}")))).block());
        assertThat(stored).isEmpty(); assertThat(events).isEmpty();
        verify(client, never()).create(any(EqslTemplate.class));
    }

    @Test
    void knownStorageVersionRaceLeavesCurrentTemplateAndDoesNotFenceReads() {
        var view = service.create(alice, "instance-a", create("模板")).block();
        when(client.update(any(EqslTemplate.class))).thenReturn(Mono.error(new OptimisticLockingFailureException("changed")));
        fails(409, () -> service.update(alice, "instance-a", view.id(), update(view, "更正", "image-a")).block());
        assertThat(service.get(alice, "instance-a", view.id()).block()).isEqualTo(view);
        assertThat(events).hasSize(1);
    }

    private void successfulUpdates() {
        when(client.update(any(EqslTemplate.class))).thenAnswer(call -> Mono.fromSupplier(() -> {
            EqslTemplate value = call.getArgument(0);
            value.getMetadata().setVersion(value.getMetadata().getVersion() + 1);
            stored.put(value.getMetadata().getName(), copy(value));
            return value;
        }));
    }

    private void successfulAudit() {
        when(audit.append(any(AuditEvent.class))).thenAnswer(call -> Mono.fromRunnable(() -> {
            AuditEvent event = call.getArgument(0); events.putIfAbsent(event.id(), event);
        }));
    }

    private static EqslTemplateModels.Create create(String name) {
        return new EqslTemplateModels.Create(UUID.randomUUID().toString(), name, true, "image-a", layout(element("a", "感谢 {{call}}")));
    }
    private static EqslTemplateModels.Update update(EqslTemplateModels.View view, String name, String image) {
        return new EqslTemplateModels.Update(view.version(), view.businessRevision(), name, true, image, view.layout());
    }
    private static EqslTemplateModels.Preview preview(String templateId, String qsoId, EqslTemplateModels.Layout layout) {
        return new EqslTemplateModels.Preview(templateId, qsoId, "image-a", layout);
    }
    private static EqslTemplate copy(EqslTemplate value) {
        return value == null ? null : JsonUtils.jsonToObject(JsonUtils.objectToJson(value), EqslTemplate.class);
    }
    private static CallsignInstance instance(String scope) {
        var instance = new CallsignInstance(); instance.setMetadata(RequestIdentity.metadata(scope));
        instance.setSpec(new CallsignInstance.Spec("BI1KBU", "alice", "activity", true, false,
            "alice", Instant.EPOCH, "alice", Instant.EPOCH, null, 0));
        return instance;
    }
    private static Qso qso(String id, String scope) {
        var qso = new Qso(); qso.setMetadata(RequestIdentity.metadata(id)); qso.getMetadata().setVersion(1L);
        var fields = new QsoFields(LocalDate.of(2026, 11, 23), "120000", "BI1KBU", "BG1ABC", "SSB", "20m",
            new BigDecimal("14.270"), "北京", "OM89", "上海", "不公开的通信地址", "PM01", null,
            "IC-7300", null, null, new BigDecimal("100"), null, null, null, null);
        qso.setSpec(new Qso.Spec(scope, "activity", fields, "alice", Instant.EPOCH, "alice", Instant.EPOCH));
        return qso;
    }
    private static BufferedImage background() { return new BufferedImage(8, 6, BufferedImage.TYPE_INT_RGB); }
    private static <T> Mono<T> denied() { return Mono.error(new ResponseStatusException(HttpStatus.FORBIDDEN, "无权或已封锁")); }
    private static void fails(int status, org.assertj.core.api.ThrowableAssert.ThrowingCallable action) {
        assertThatThrownBy(action).isInstanceOfSatisfying(ResponseStatusException.class,
            error -> assertThat(error.getStatusCode().value()).isEqualTo(status));
    }
}
