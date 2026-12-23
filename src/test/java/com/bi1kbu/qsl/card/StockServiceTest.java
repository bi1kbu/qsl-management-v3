package com.bi1kbu.qsl.card;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static run.halo.app.extension.index.query.Queries.equal;

import com.bi1kbu.qsl.api.RequestIdentity;
import com.bi1kbu.qsl.application.ApplicationAllocation;
import com.bi1kbu.qsl.application.ApplicationReservations;
import com.bi1kbu.qsl.application.CardApplication;
import com.bi1kbu.qsl.application.PublicQsoFields;
import com.bi1kbu.qsl.audit.AuditEvent;
import com.bi1kbu.qsl.audit.AuditWriter;
import com.bi1kbu.qsl.callsign.CallsignInstance;
import com.bi1kbu.qsl.callsign.CallsignService;
import com.bi1kbu.qsl.callsign.PermissionNode;
import com.bi1kbu.qsl.cardbuild.CardBuildTask;
import com.bi1kbu.qsl.security.AccessControl.Actor;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.List;
import java.util.UUID;
import java.util.stream.Stream;
import org.springframework.data.domain.Sort;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Mono;
import reactor.core.publisher.Flux;
import run.halo.app.extension.ListOptions;
import run.halo.app.extension.ReactiveExtensionClient;
import run.halo.app.infra.utils.JsonUtils;

class StockServiceTest {
    private final ReactiveExtensionClient client = mock(ReactiveExtensionClient.class);
    private final CallsignService callsigns = mock(CallsignService.class);
    private final CardOperations operations = new CardOperations(new com.bi1kbu.qsl.backup.QslMaintenance());
    private final AuditWriter audit = mock(AuditWriter.class);
    private final CardImageService images = mock(CardImageService.class);
    private final ApplicationReservations reservations = mock(ApplicationReservations.class);
    private final StockService service = new StockService(client, callsigns, operations, audit, images, reservations);
    private final Map<String, AuditEvent> events = new LinkedHashMap<>();
    private final Actor alice = new Actor("alice", false, true, true);
    private final Map<String, CardDesign> designs = new HashMap<>();

    @BeforeEach
    void storage() {
        when(callsigns.requireAccessible(any(Actor.class), any(String.class))).thenReturn(
            Mono.error(new org.springframework.web.server.ResponseStatusException(
                org.springframework.http.HttpStatus.FORBIDDEN, "无权访问此呼号实例")));
        when(callsigns.requireOperation(any(Actor.class), any(String.class), any(PermissionNode.class)))
            .thenAnswer(call -> callsigns.requireAccessible(call.getArgument(0), call.getArgument(1)));
        when(callsigns.requireAuditRecovery(any(Actor.class), any(String.class), any(PermissionNode.class)))
            .thenAnswer(call -> callsigns.requireOperation(call.getArgument(0), call.getArgument(1), call.getArgument(2)));
        when(callsigns.requireManagement(any(Actor.class), any(String.class), any(PermissionNode.class)))
            .thenAnswer(call -> callsigns.requireAccessible(call.getArgument(0), call.getArgument(1)));
        operations.indexesReady();
        successfulAudit();
        when(images.view(null)).thenReturn(Mono.empty());
        when(client.fetch(eq(CardDesign.class), anyString())).thenAnswer(invocation ->
            Mono.fromSupplier(() -> copy(designs.get(invocation.getArgument(1)))));
        when(client.fetch(eq(CardDesignOrder.class), anyString())).thenReturn(Mono.empty());
        when(client.listAll(eq(CardDesign.class), any(ListOptions.class), any(Sort.class)))
            .thenAnswer(invocation -> reactor.core.publisher.Flux.defer(() ->
                reactor.core.publisher.Flux.fromIterable(designs.values().stream().map(StockServiceTest::copy).toList())));
        when(client.create(any(CardDesign.class))).thenAnswer(invocation -> Mono.fromSupplier(() -> {
            CardDesign design = invocation.getArgument(0);
            design.getMetadata().setVersion(1L);
            designs.put(design.getMetadata().getName(), copy(design));
            return design;
        }));
        successfulUpdates();
        when(reservations.remaining(anyString(), anyString())).thenReturn(Mono.just(0L));
        when(reservations.unconverted(anyString(), anyString())).thenReturn(Mono.just(List.of()));
        when(client.countBy(eq(Card.class), any(ListOptions.class))).thenReturn(Mono.just(0L));
        for (String id : new String[] {"instance-a", "instance-b"}) {
            var instance = new CallsignInstance();
            instance.setMetadata(RequestIdentity.metadata(id));
            instance.setSpec(new CallsignInstance.Spec("BI1KBU", "alice", "default-" + id,
                true, false, "alice", Instant.now(), "alice", Instant.now(), null, 0));
            when(callsigns.requireAccessible(alice, id)).thenReturn(Mono.just(instance));
        }
    }

    @Test
    void designRetryReturnsOriginalIdentityActorAndTimeButRejectsChangedContent() {
        var request = new StockModels.CreateDesign(UUID.randomUUID().toString(), " 测试卡款 ", null, new CardDesign.Usages(true, false, false), null, null, null, 20L);
        var first = service.createDesign(alice, "instance-a", request).block();
        var retry = service.createDesign(alice, "instance-a",
            new StockModels.CreateDesign(request.requestId(), "测试卡款", null, new CardDesign.Usages(true, false, false), null, null, null, 20L)).block();

        assertThat(retry).isEqualTo(first);
        assertThat(service.getDesign(alice, "instance-a", first.cardDesignId()).block())
            .isEqualTo(first);
        assertThat(first.createdBy()).isEqualTo("alice");
        assertThat(first.updatedAt()).isEqualTo(first.createdAt());
        assertThat(first.version()).isEqualTo(2L);
        assertThat(events).hasSize(1);
        assertThat(first.auditPending()).isFalse();
        assertThat(designs).hasSize(1);
        assertThatThrownBy(() -> service.createDesign(alice, "instance-a",
            new StockModels.CreateDesign(request.requestId(), "另一卡款", null, new CardDesign.Usages(true, false, false), null, null, null, 20L)).block())
            .hasMessageContaining("409");
    }

    @Test
    void designCapacityDefaultsToOneAndCanBeChangedWithoutChangingOriginalCreateReceipt() {
        String requestId = UUID.randomUUID().toString();
        var created = service.createDesign(alice, "instance-a",
            new StockModels.CreateDesign(requestId, "测试卡款", null, new CardDesign.Usages(true, false, false), null, null, null, 20L)).block();
        assertThat(created.qsoCapacity()).isEqualTo(1);
        var updated = service.updateDesign(alice, "instance-a", created.cardDesignId(),
            new StockModels.UpdateDesign(created.version(), "测试卡款", new CardDesign.Usages(true, false, false), null, true, null, 3L, 20L)).block();
        assertThat(updated.qsoCapacity()).isEqualTo(3);
        assertThat(service.createDesign(alice, "instance-a",
            new StockModels.CreateDesign(requestId, "测试卡款", null, new CardDesign.Usages(true, false, false), null, null, null, 20L)).block().qsoCapacity()).isEqualTo(3);
        assertThatThrownBy(() -> service.createDesign(alice, "instance-a",
            new StockModels.CreateDesign(requestId, "测试卡款", null, new CardDesign.Usages(true, false, false), null, null, 2L, 20L)).block())
            .hasMessageContaining("409");
    }

    @Test
    void designCapacityMustBePositive() {
        assertThatThrownBy(() -> service.createDesign(alice, "instance-a",
            new StockModels.CreateDesign(UUID.randomUUID().toString(), "测试卡款", null, new CardDesign.Usages(true, false, false), null, null, 0L, 20L)).block()).hasMessageContaining("400");
        assertThat(designs).isEmpty();
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {" ", "\t"})
    void missingDesignNameCannotCreate(String name) {
        assertThatThrownBy(() -> service.createDesign(alice, "instance-a",
            new StockModels.CreateDesign(UUID.randomUUID().toString(), name, null, new CardDesign.Usages(true, false, false), null, null, null, 20L)).block())
            .hasMessageContaining("400");
        assertThat(designs).isEmpty();
    }

    @Test
    void designImageKeepsSelectedPathAndOriginalRetryDoesNotSelectAgain() {
        var image = new CardImage("attachment-a", "2026/card-a.png");
        var view = mock(CardImageService.ImageView.class);
        when(images.select(alice, "attachment-a")).thenReturn(Mono.just(image));
        when(images.view(image)).thenReturn(Mono.just(view));
        var request = new StockModels.CreateDesign(UUID.randomUUID().toString(), "带图卡款", " attachment-a ", new CardDesign.Usages(true, false, false), null, null, null, 20L);

        var created = service.createDesign(alice, "instance-a", request).block();

        assertThat(created.image()).isSameAs(view);
        assertThat(designs.get(created.cardDesignId()).getImage()).isEqualTo(image);
        assertThat(events.values().iterator().next().changes()).contains(
            new AuditEvent.Change("imageAttachmentName", null, "attachment-a"),
            new AuditEvent.Change("imagePath", null, "2026/card-a.png"));
        when(images.select(alice, "attachment-a")).thenReturn(Mono.error(
            new ResponseStatusException(HttpStatus.BAD_REQUEST, "附件现已不可选")));
        assertThat(service.createDesign(alice, "instance-a", request).block()).isEqualTo(created);
        assertThat(service.getDesign(alice, "instance-a", created.cardDesignId()).block()).isEqualTo(created);
        assertThat(service.retryDesignAudit(alice, "instance-a", created.cardDesignId()).block()).isEqualTo(created);
        verify(images, times(1)).select(alice, "attachment-a");
        assertThat(events).hasSize(1);
    }

    @Test
    void twoSidesAreSelectedIndependentlyAndOnlyThePrintLayoutChangesItsKey() {
        var front = registerImage("front");
        var back = registerImage("back");
        var replacement = registerImage("new-front");
        var usages = new CardDesign.Usages(true, true, true);
        String requestId = UUID.randomUUID().toString();
        var input = new StockModels.CreateDesign(requestId, "双面卡", null, usages, "初版", true, 2L, 20L,
            "front", "back", null, null);
        var created = service.createDesign(alice, "instance-a", input).block();
        assertThat(created.frontImage()).isEqualTo(front);
        assertThat(created.backImage()).isEqualTo(back);
        assertThat(created.image()).isEqualTo(front);
        assertThat(created.printImage()).isEqualTo(back);
        assertThat(created.displaySide()).isEqualTo(CardDesign.Side.FRONT);
        assertThat(created.printSide()).isEqualTo(CardDesign.Side.BACK);
        assertThat(created.designLayoutKey()).matches("dl1-[0-9a-f]{64}");
        assertThat(service.createDesign(alice, "instance-a", input).block()).isEqualTo(created);
        var conflicting = new StockModels.CreateDesign(requestId, "双面卡", null, usages, "初版", true, 2L, 20L,
            "front", "back", "FRONT", "FRONT");
        assertThatThrownBy(() -> service.createDesign(alice, "instance-a", conflicting).block()).hasMessageContaining("409");
        String id = created.cardDesignId();
        var changed = service.updateDesign(alice, "instance-a", id, new StockModels.UpdateDesign(
            created.version(), "更名", usages, "初版", true, null, 2L, 30L,
            "new-front", "back", "BACK", "BACK")).block();
        assertThat(changed.designLayoutKey()).isEqualTo(created.designLayoutKey());
        assertThat(changed.frontImage()).isEqualTo(replacement);
        assertThat(changed.image()).isEqualTo(back);
        assertThat(changed.printImage()).isEqualTo(back);
        assertThat(designs.get(id).imagesForRetention()).extracting(CardImage::attachmentName)
            .containsExactlyInAnyOrder("front", "back", "new-front");

        var oldClient = service.updateDesign(alice, "instance-a", id, new StockModels.UpdateDesign(
            changed.version(), "再次更名", usages, "初版", true, null, 2L, 30L)).block();
        assertThat(oldClient.frontImage()).isEqualTo(replacement);
        assertThat(oldClient.image()).isEqualTo(back);
        assertThat(oldClient.designLayoutKey()).isEqualTo(created.designLayoutKey());
        var switched = service.updateDesign(alice, "instance-a", id, new StockModels.UpdateDesign(
            oldClient.version(), "再次更名", usages, "初版", true, null, 2L, 30L,
            "new-front", "back", "BACK", "FRONT")).block();
        assertThat(switched.printImage()).isEqualTo(replacement);
        assertThat(switched.designLayoutKey()).isNotEqualTo(created.designLayoutKey());
        var cleared = service.updateDesign(alice, "instance-a", id, new StockModels.UpdateDesign(
            switched.version(), "再次更名", usages, "初版", true, null, 2L, 30L,
            null, "back", "BACK", "FRONT")).block();
        assertThat(cleared.printImage()).isNull();
        assertThat(cleared.image()).isEqualTo(back);
        assertThat(cleared.designLayoutKey()).isNotEqualTo(switched.designLayoutKey());
        verify(images, times(1)).select(alice, "back");
    }

    @Test
    void missingDisplaySideDoesNotExposeThePrintImageAndInvalidSidesOrImagesCannotBeSaved() {
        var back = registerImage("back");
        var usages = new CardDesign.Usages(true, false, false);
        var created = service.createDesign(alice, "instance-a", new StockModels.CreateDesign(
            UUID.randomUUID().toString(), "反面", null, usages, null, true, 1L, 20L,
            null, "back", null, null)).block();
        assertThat(created.image()).isNull();
        assertThat(created.printImage()).isEqualTo(back);
        String id = created.cardDesignId();
        var invalid = new StockModels.UpdateDesign(created.version(), "反面", usages, null, true, null, 1L, 20L,
            null, "back", "FRONT", "SIDEWAYS");
        assertThatThrownBy(() -> service.updateDesign(alice, "instance-a", id, invalid).block()).hasMessageContaining("400");
        when(images.select(alice, "private")).thenReturn(Mono.error(
            new ResponseStatusException(HttpStatus.BAD_REQUEST, "拒绝访问")));
        var denied = new StockModels.UpdateDesign(created.version(), "反面", usages, null, true, null, 1L, 20L,
            "back", "private", "BACK", "FRONT");
        assertThatThrownBy(() -> service.updateDesign(alice, "instance-a", id, denied).block()).hasMessageContaining("400");
        assertThat(service.getDesign(alice, "instance-a", id).block()).isEqualTo(created);
    }

    private CardImageService.ImageView registerImage(String name) {
        var image = new CardImage(name, "/" + name + ".png");
        var view = new CardImageService.ImageView(name, image.path(), "https://example.test" + image.path(), null);
        when(images.select(alice, name)).thenReturn(Mono.just(image));
        when(images.view(image)).thenReturn(Mono.just(view));
        return view;
    }

    @Test
    void sameDesignRequestCannotChangeOrRemoveImage() {
        var image = new CardImage("attachment-a", "2026/card-a.png");
        when(images.select(alice, "attachment-a")).thenReturn(Mono.just(image));
        when(images.view(image)).thenReturn(Mono.just(mock(CardImageService.ImageView.class)));
        String requestId = UUID.randomUUID().toString();
        service.createDesign(alice, "instance-a", new StockModels.CreateDesign(requestId, "原卡款", "attachment-a", new CardDesign.Usages(true, false, false), null, null, null, 20L)).block();

        assertThatThrownBy(() -> service.createDesign(alice, "instance-a",
            new StockModels.CreateDesign(requestId, "原卡款", "attachment-b", new CardDesign.Usages(true, false, false), null, null, null, 20L)).block()).hasMessageContaining("409");
        assertThatThrownBy(() -> service.createDesign(alice, "instance-a",
            new StockModels.CreateDesign(requestId, "原卡款", null, new CardDesign.Usages(true, false, false), null, null, null, 20L)).block()).hasMessageContaining("409");
        verify(images, never()).select(alice, "attachment-b");
        assertThat(designs).hasSize(1);
        assertThat(events).hasSize(1);
    }

    @Test
    void invalidImageSelectionCannotPersistDesignOrInventSuccess() {
        when(images.select(alice, "private-attachment")).thenReturn(Mono.error(
            new ResponseStatusException(HttpStatus.FORBIDDEN, "不是本人附件")));
        assertThatThrownBy(() -> service.createDesign(alice, "instance-a",
            new StockModels.CreateDesign(UUID.randomUUID().toString(), "被拒卡款", "private-attachment", new CardDesign.Usages(true, false, false), null, null, null, 20L)).block())
            .hasMessageContaining("403");
        assertThat(designs).isEmpty();
        assertThat(events).isEmpty();
    }

    @Test
    void imageLookupFailureAfterSaveStaysVisibleAndSameRequestRecoversStoredDesign() {
        var image = new CardImage("attachment-a", "2026/card-a.png");
        when(images.select(alice, "attachment-a")).thenReturn(Mono.just(image));
        when(images.view(image)).thenReturn(Mono.error(new IllegalStateException("image lookup unavailable")));
        var request = new StockModels.CreateDesign(UUID.randomUUID().toString(), "可恢复卡款", "attachment-a", new CardDesign.Usages(true, false, false), null, null, null, 20L);
        assertThatThrownBy(() -> service.createDesign(alice, "instance-a", request).block())
            .hasMessageContaining("image lookup unavailable");
        var saved = designs.values().iterator().next();
        assertThat(saved.getPendingAudit()).isNull();
        when(images.view(image)).thenReturn(Mono.just(mock(CardImageService.ImageView.class)));
        var recovered = service.createDesign(alice, "instance-a", request).block();
        assertThat(recovered.cardDesignId()).isEqualTo(saved.getMetadata().getName());
        assertThat(designs).hasSize(1);
        assertThat(events).hasSize(1);
        verify(images, times(1)).select(alice, "attachment-a");
    }

    @Test
    void oversizedDesignNameCannotCreate() {
        assertThatThrownBy(() -> service.createDesign(alice, "instance-a",
            new StockModels.CreateDesign(UUID.randomUUID().toString(), "卡".repeat(129), null, new CardDesign.Usages(true, false, false), null, null, null, 20L)).block())
            .hasMessageContaining("400");
        assertThat(designs).isEmpty();
    }

    @Test
    void sameRequestInDifferentInstancesHasSeparateIdentityAndCannotReadAcrossInstances() {
        var request = new StockModels.CreateDesign(UUID.randomUUID().toString(), "测试卡款", null, new CardDesign.Usages(true, false, false), null, null, null, 20L);
        var first = service.createDesign(alice, "instance-a", request).block();
        var second = service.createDesign(alice, "instance-b", request).block();

        assertThat(first.cardDesignId()).isNotEqualTo(second.cardDesignId());
        assertThat(designs).hasSize(2);
        assertThatThrownBy(() -> service.getDesign(alice, "instance-b", first.cardDesignId()).block())
            .hasMessageContaining("404");
        assertThatThrownBy(() -> service.getDesign(alice, "instance-b", "absent").block())
            .hasMessageContaining("404");
    }

    @Test
    void failedDesignWriteDoesNotReturnSuccess() {
        when(client.create(any(CardDesign.class)))
            .thenReturn(Mono.error(new IllegalStateException("storage unavailable")));

        assertThatThrownBy(this::createDesign).hasMessageContaining("503");
        assertThatThrownBy(this::createDesign).hasMessageContaining("503");
        assertThat(designs).isEmpty();
    }

    @Test
    void auditAcknowledgementFailurePreservesPendingAndPausesUntilRebuild() {
        when(client.update(any(CardDesign.class))).thenReturn(Mono.error(new IllegalStateException("write unknown")));
        assertThatThrownBy(this::createDesign).hasMessageContaining("503");
        var stored = designs.values().iterator().next();
        var original = stored.getPendingAudit();
        String id = stored.getMetadata().getName();
        assertThat(original).isNotNull();
        assertThat(events.values()).containsExactly(original);
        assertThat(service.getDesign(alice, "instance-a", id).block().auditPending()).isTrue();
        assertThatThrownBy(() -> service.retryDesignAudit(alice, "instance-a", id).block())
            .hasMessageContaining("503");
        successfulUpdates();
        operations.indexesReady();
        assertThat(service.retryDesignAudit(alice, "instance-a", id).block().auditPending()).isFalse();
        assertThat(events.values()).containsExactly(original);
    }

    @Test
    void designEditRetainsOriginalImageAndCreateRetryDoesNotOverwriteCurrentContent() {
        var firstImage = new CardImage("image-a", "/image-a.png");
        var secondImage = new CardImage("image-b", "/image-b.png");
        when(images.select(alice, "image-a")).thenReturn(Mono.just(firstImage));
        when(images.select(alice, "image-b")).thenReturn(Mono.just(secondImage));
        when(images.view(firstImage)).thenReturn(Mono.just(mock(CardImageService.ImageView.class)));
        when(images.view(secondImage)).thenReturn(Mono.just(mock(CardImageService.ImageView.class)));
        var request = new StockModels.CreateDesign(UUID.randomUUID().toString(), "原名", "image-a", new CardDesign.Usages(true, false, false), "一版", true, null, 20L);
        var created = service.createDesign(alice, "instance-a", request).block();

        var updated = service.updateDesign(alice, "instance-a", created.cardDesignId(),
            new StockModels.UpdateDesign(created.version(), "新名", new CardDesign.Usages(true, true, true), "二版", false, "image-b", null, 20L)).block();
        assertThat(updated.name()).isEqualTo("新名");
        assertThat(updated.enabled()).isFalse();
        assertThat(updated.usages()).isEqualTo(new CardDesign.Usages(true, true, true));
        assertThat(designs.get(created.cardDesignId()).imagesForRetention())
            .containsExactly(secondImage, firstImage);
        assertThat(service.createDesign(alice, "instance-a", request).block()).isEqualTo(updated);
        assertThatThrownBy(() -> service.createDesign(alice, "instance-a",
            new StockModels.CreateDesign(request.requestId(), "新名", "image-a", new CardDesign.Usages(true, false, false), null, null, null, 20L)).block())
            .hasMessageContaining("409");
        assertThat(events).hasSize(2);
    }

    @Test
    void designCannotReuseOldImagePathOrEditWithStaleVersion() {
        var original = new CardImage("image-a", "/same.png");
        when(images.select(alice, "image-a")).thenReturn(Mono.just(original));
        when(images.select(alice, "image-b")).thenReturn(Mono.just(new CardImage("image-b", "/same.png")));
        when(images.view(original)).thenReturn(Mono.just(mock(CardImageService.ImageView.class)));
        var created = service.createDesign(alice, "instance-a",
            new StockModels.CreateDesign(UUID.randomUUID().toString(), "卡款", "image-a", new CardDesign.Usages(true, false, false), null, null, null, 20L)).block();
        var changed = new StockModels.UpdateDesign(created.version(), "新名", new CardDesign.Usages(true, false, false), null, true, "image-b", null, 20L);
        assertThatThrownBy(() -> service.updateDesign(alice, "instance-a", created.cardDesignId(), changed).block())
            .hasMessageContaining("409");
        assertThat(designs.get(created.cardDesignId()).imagesForRetention()).containsExactly(original);
        assertThatThrownBy(() -> service.updateDesign(alice, "instance-a", created.cardDesignId(),
            new StockModels.UpdateDesign(1L, "新名", new CardDesign.Usages(true, false, false), null, true, "image-a", null, 20L)).block()).hasMessageContaining("409");
    }

    @Test
    void designNameEditKeepsCurrentAttachmentWithoutReselectingOwnership() {
        var image = new CardImage("image-a", "/image-a.png");
        when(images.select(alice, "image-a")).thenReturn(Mono.just(image));
        when(images.view(image)).thenReturn(Mono.just(mock(CardImageService.ImageView.class)));
        var created = service.createDesign(alice, "instance-a",
            new StockModels.CreateDesign(UUID.randomUUID().toString(), "原名", "image-a", new CardDesign.Usages(true, false, false), null, null, null, 20L)).block();
        when(images.select(alice, "image-a")).thenReturn(Mono.error(
            new ResponseStatusException(HttpStatus.BAD_REQUEST, "当前附件不再归本人")));

        var edited = service.updateDesign(alice, "instance-a", created.cardDesignId(),
            new StockModels.UpdateDesign(created.version(), "更名", new CardDesign.Usages(true, false, false), null, true, "image-a", null, 20L)).block();
        assertThat(edited.name()).isEqualTo("更名");
        assertThat(designs.get(created.cardDesignId()).imagesForRetention()).containsExactly(image);
        verify(images, times(1)).select(alice, "image-a");
    }

    @Test
    void designEditAuditFailureKeepsSavedEditAndBlocksAnotherEditUntilRecovery() {
        String id = createDesign();
        var original = service.getDesign(alice, "instance-a", id).block();
        when(audit.append(any())).thenReturn(Mono.error(new IllegalStateException("audit failed")));
        assertThatThrownBy(() -> service.updateDesign(alice, "instance-a", id,
            new StockModels.UpdateDesign(original.version(), "已保存", new CardDesign.Usages(true, false, false), null, true, null, null, 20L)).block()).hasMessageContaining("503");
        var pending = service.getDesign(alice, "instance-a", id).block();
        assertThat(pending.name()).isEqualTo("已保存");
        assertThat(pending.auditPending()).isTrue();
        assertThatThrownBy(() -> service.updateDesign(alice, "instance-a", id,
            new StockModels.UpdateDesign(pending.version(), "不能覆盖", new CardDesign.Usages(true, false, false), null, true, null, null, 20L)).block()).hasMessageContaining("409");
        successfulAudit();
        assertThat(service.retryDesignAudit(alice, "instance-a", id).block().auditPending()).isFalse();
        assertThat(events).hasSize(2);
    }

    @Test
    void designDirectoryPaginatesAfterCatalogOrder() {
        String lateId = createDesign();
        String earlyId = createDesign();
        var late = designs.get(lateId);
        var early = designs.get(earlyId);
        late.setSpec(new CardDesign.Spec("instance-a", late.getSpec().name(), new CardDesign.Usages(true, false, false), null, null, null, null, 20L, "alice", Instant.parse("2026-10-23T02:00:00Z"), "alice", late.getSpec().updatedAt()));
        early.setSpec(new CardDesign.Spec("instance-a", early.getSpec().name(), new CardDesign.Usages(true, false, false), null, null, null, null, 20L, "alice", Instant.parse("2026-10-23T01:00:00Z"), "alice", early.getSpec().updatedAt()));

        var first = service.listDesigns(alice, "instance-a", 1, 1).block();
        var second = service.listDesigns(alice, "instance-a", 2, 1).block();
        assertThat(first.total()).isEqualTo(2);
        assertThat(first.items()).extracting(StockModels.DesignView::cardDesignId).containsExactly(earlyId);
        assertThat(second.items()).extracting(StockModels.DesignView::cardDesignId).containsExactly(lateId);
    }

    @Test
    void summaryDoesNotLeakForeignOrHiddenDesignsAndValidatesSelection() {
        String id = createDesign();
        assertThatThrownBy(() -> service.summaries(alice, "instance-b", java.util.List.of(id)).block())
            .hasMessageContaining("404");
        assertThatThrownBy(() -> service.summaries(alice, "private-instance", java.util.List.of(id)).block())
            .hasMessageContaining("403");
        var d = service.getDesign(alice, "instance-a", id).block();
        service.softDeleteDesign(alice, "instance-a", id, new StockModels.ChangeStock(d.version())).block();
        when(callsigns.requireManagement(alice, "instance-a", PermissionNode.P03))
            .thenReturn(Mono.error(new ResponseStatusException(HttpStatus.FORBIDDEN)));
        assertThatThrownBy(() -> service.summaries(alice, "instance-a", java.util.List.of(id)).block())
            .hasMessageContaining("403");
        assertThatThrownBy(() -> service.summaries(alice, "instance-a", java.util.List.of())).hasMessageContaining("400");
        assertThatThrownBy(() -> service.summaries(alice, "instance-a", java.util.List.of(id, id))).hasMessageContaining("400");
        assertThatThrownBy(() -> service.summaries(alice, "instance-a", java.util.Collections.nCopies(101, id)))
            .hasMessageContaining("400");
    }

    @ParameterizedTest
    @EnumSource(value = Card.Type.class, names = {"EYEBALL_ONLINE", "EYEBALL_OFFLINE"})
    void selectableEyeballDesignsQueryTheExactUsage(Card.Type usage) {
        String id = createDesign();
        var original = service.getDesign(alice, "instance-a", id).block();
        service.updateDesign(alice, "instance-a", id, new StockModels.UpdateDesign(original.version(), original.name(), new CardDesign.Usages(false, true, true), null, true, null, null, 20L)).block();
        var options = ListOptions.builder().andQuery(equal("spec.callsignId", "instance-a"))
            .andQuery(equal("deleted", "false")).andQuery(equal("enabled", "true"))
            .andQuery(equal("usages", usage.name())).andQuery(equal("auditPending", "false")).build();
        when(client.listAll(eq(CardDesign.class), eq(options), any(Sort.class)))
            .thenReturn(reactor.core.publisher.Flux.just(copy(designs.get(id))));

        var result = service.listDesigns(alice, "instance-a", 1, 20, false, true, usage).block();
        assertThat(result.items()).extracting(StockModels.DesignView::cardDesignId).containsExactly(id);
        verify(client).listAll(CardDesign.class, options, Sort.unsorted());
    }

    @ParameterizedTest
    @ValueSource(longs = {0, 20, Long.MAX_VALUE})
    void createsDesignWithTheRequiredTotalAtQuantityBoundaries(long quantity) {
        var result = createDesign(quantity);
        var inventory = inventory(result.cardDesignId());
        assertThat(result.totalQuantity()).isEqualTo(quantity);
        assertThat(inventory.totalQuantity()).isEqualTo(quantity);
        assertThat(inventory.occupied()).isZero();
        assertThat(inventory.reserved()).isZero();
        assertThat(inventory.available()).isEqualTo(quantity);
        assertThat(inventory.creatable()).isEqualTo(quantity);
        assertThat(inventory.anomaly()).isFalse();
        assertThat(events.values()).singleElement().satisfies(event ->
            assertThat(event.changes()).contains(new AuditEvent.Change("totalQuantity", null, Long.toString(quantity))));
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(longs = {-1})
    void missingOrNegativeTotalCannotCreateOrEdit(Long quantity) {
        assertThatThrownBy(() -> service.createDesign(alice, "instance-a", command(quantity)).block())
            .hasMessageContaining("400");
        assertThat(designs).isEmpty();
        var existing = createDesign(20);
        String before = JsonUtils.objectToJson(designs.get(existing.cardDesignId()));
        assertThatThrownBy(() -> service.updateDesign(alice, "instance-a", existing.cardDesignId(),
            edit(existing, quantity)).block()).hasMessageContaining("400");
        assertThat(JsonUtils.objectToJson(designs.get(existing.cardDesignId()))).isEqualTo(before);
        assertThat(events).hasSize(1);
    }

    @Test
    void totalCannotDropBelowLiveOccupancyAndReservationsButMayEqualTheirSum() {
        var command = command(20L);
        var created = service.createDesign(alice, "instance-a", command).block();
        String id = created.cardDesignId();
        counts(id, 6, 2, 1);
        when(reservations.remaining("instance-a", id)).thenReturn(Mono.just(4L));
        assertThatThrownBy(() -> service.updateDesign(alice, "instance-a", id, edit(created, 9L)).block())
            .hasMessageContaining("409");
        assertThat(designs.get(id).getSpec().totalQuantity()).isEqualTo(20);
        var updated = service.updateDesign(alice, "instance-a", id, edit(created, 10L)).block();
        assertThat(updated.totalQuantity()).isEqualTo(10);
        assertThat(inventory(id).available()).isZero();
        assertThat(service.createDesign(alice, "instance-a", command).block()).isEqualTo(updated);
        assertThatThrownBy(() -> service.createDesign(alice, "instance-a", new StockModels.CreateDesign(
            command.requestId(), command.name(), null, new CardDesign.Usages(true, false, false), null, null, null, 10L)).block())
            .hasMessageContaining("409");
        assertThat(events.values()).filteredOn(event -> event.action().equals("UPDATE")).singleElement()
            .satisfies(event -> assertThat(event.changes()).contains(new AuditEvent.Change("totalQuantity", "20", "10")));
    }

    @Test
    void inventoryUsesAllUnreleasedCardsAndSubtractsReservationsExactlyOnce() {
        String id = createDesign();
        counts(id, 12, 4, 3);
        when(reservations.remaining("instance-a", id)).thenReturn(Mono.just(2L));
        var result = inventory(id);
        assertThat(result).isEqualTo(new StockModels.DesignInventory(id, 20, 12, 5, 4, 3, 2, 6, 6, false));
        // The query includes soft-deleted and voided cards, but excludes released cards.
        verify(client).countBy(Card.class, occupancyOptions(id, null));
        verify(client).countBy(Card.class, occupancyOptions(id, Card.Type.EYEBALL_ONLINE));
        verify(client).countBy(Card.class, occupancyOptions(id, Card.Type.EYEBALL_OFFLINE));
        verify(reservations).remaining("instance-a", id);
        assertThat(designs.get(id).getSpec().totalQuantity()).isEqualTo(20);
    }

    @Test
    void shortageRemainsNegativeAndBlocksNewCardsInsteadOfInventingAvailableStock() {
        var design = createDesign(20);
        counts(design.cardDesignId(), 21, 0, 0);
        when(reservations.remaining("instance-a", design.cardDesignId())).thenReturn(Mono.just(2L));
        var result = inventory(design.cardDesignId());
        assertThat(result.available()).isEqualTo(-3);
        assertThat(result.creatable()).isZero();
        assertThat(result.anomaly()).isTrue();
        assertThatThrownBy(() -> newCard(design, Card.Type.QSL)).hasMessageContaining("409");
    }

    @Test
    void reservationConsumesTheLastFreeCardForEveryOrdinaryCreationUsage() {
        var created = createDesign(20);
        var both = service.updateDesign(alice, "instance-a", created.cardDesignId(), new StockModels.UpdateDesign(
            created.version(), created.name(), new CardDesign.Usages(true, true, true), null, true, null, 1L, 20L)).block();
        counts(both.cardDesignId(), 18, 5, 3);
        when(reservations.remaining("instance-a", both.cardDesignId())).thenReturn(Mono.just(2L));
        for (var type : Card.Type.values()) {
            assertThatThrownBy(() -> newCard(both, type)).isInstanceOfSatisfying(CardCreationConflict.class,
                error -> assertThat(error.reasonCode()).isEqualTo(CardCreationConflict.Reason.STOCK_UNAVAILABLE));
        }
        when(reservations.remaining("instance-a", both.cardDesignId())).thenReturn(Mono.just(1L));
        for (var type : Card.Type.values()) {
            assertThat(newCard(both, type).design().getMetadata().getName()).isEqualTo(both.cardDesignId());
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"disabled", "deleted", "audit"})
    void unavailableDesignRetainsItsRealInventoryButHasNoCreatableQuantity(String state) {
        String id = createDesign();
        var design = designs.get(id);
        var s = design.getSpec();
        design.setSpec(new CardDesign.Spec(s.callsignId(), s.name(), s.usages(), s.designVersion(),
            !state.equals("disabled"), state.equals("deleted"), s.qsoCapacity(), s.totalQuantity(),
            s.createdBy(), s.createdAt(), s.updatedBy(), s.updatedAt()));
        if (state.equals("audit")) { design.setPendingAudit(event(id)); }
        counts(id, 3, 1, 1);
        when(reservations.remaining("instance-a", id)).thenReturn(Mono.just(2L));
        var result = inventory(id);
        assertThat(result.available()).isEqualTo(15);
        assertThat(result.reserved()).isEqualTo(2);
        assertThat(result.creatable()).isZero();
        assertThat(result.anomaly()).isFalse();
        assertThatThrownBy(() -> operations.run(() -> service.requireReservationCapacityWithinOperation(
            "instance-a", Map.of(id, 1L))).block()).hasMessageContaining("409");
    }

    @ParameterizedTest
    @ValueSource(strings = {"empty", "failed", "negative"})
    void unknownOrInvalidReservationCountCannotReturnInventoryOrPermitAnEdit(String result) {
        var design = createDesign(20);
        String id = design.cardDesignId();
        Mono<Long> answer = switch (result) {
            case "empty" -> Mono.empty();
            case "failed" -> Mono.error(new IllegalStateException("reservation index unavailable"));
            default -> Mono.just(-1L);
        };
        when(reservations.remaining("instance-a", id)).thenReturn(answer);
        assertThatThrownBy(() -> inventory(id)).hasMessageContaining("503");
        assertThatThrownBy(() -> service.forCardBuild(alice, "instance-a", id).block()).hasMessageContaining("503");
        assertThatThrownBy(() -> newCard(design, Card.Type.QSL)).hasMessageContaining("503");
        assertThatThrownBy(() -> service.updateDesign(alice, "instance-a", id, edit(design, 30L)).block())
            .hasMessageContaining("503");
        assertThat(designs.get(id).getSpec().totalQuantity()).isEqualTo(20);
        assertThat(events).hasSize(1);
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void failedOrAbsentOccupancyCountCannotBecomeZeroOrPermitAnEdit(boolean empty) {
        var design = createDesign(20);
        when(client.countBy(eq(Card.class), any(ListOptions.class))).thenReturn(empty ? Mono.empty()
            : Mono.error(new IllegalStateException("index unavailable")));
        assertThatThrownBy(() -> inventory(design.cardDesignId())).hasMessageContaining("503");
        assertThatThrownBy(() -> service.updateDesign(alice, "instance-a", design.cardDesignId(), edit(design, 30L)).block())
            .hasMessageContaining("503");
        assertThat(designs.get(design.cardDesignId()).getSpec().totalQuantity()).isEqualTo(20);
        assertThat(events).hasSize(1);
    }

    @ParameterizedTest
    @MethodSource("exactOccupancyCounts")
    void usageSubtotalsMayExactlyFillTheTotalWithoutOverflow(long total, long online, long offline) {
        var design = createDesign(Long.MAX_VALUE);
        counts(design.cardDesignId(), total, online, offline);
        var result = inventory(design.cardDesignId());
        assertThat(result.occupied()).isEqualTo(total);
        assertThat(result.qslOccupied()).isZero();
        assertThat(result.onlineEyeballOccupied()).isEqualTo(online);
        assertThat(result.offlineEyeballOccupied()).isEqualTo(offline);
        assertThat(result.available()).isEqualTo(Long.MAX_VALUE - total);
    }

    @Test
    void reservationArithmeticNeverWrapsIntoPositiveAvailability() {
        String id = createDesign(0).cardDesignId();
        counts(id, Long.MAX_VALUE, 0, 0);
        when(reservations.remaining("instance-a", id)).thenReturn(Mono.just(Long.MAX_VALUE));
        assertThatThrownBy(() -> inventory(id)).hasMessageContaining("503").hasRootCauseInstanceOf(ArithmeticException.class);
    }

    @ParameterizedTest
    @MethodSource("invalidOccupancyCounts")
    void inconsistentUsageCountsFailInsteadOfInventingAnInventory(long total, long online, long offline) {
        String id = createDesign();
        counts(id, total, online, offline);
        assertThatThrownBy(() -> inventory(id)).hasMessageContaining("503")
            .hasRootCauseMessage("卡片分类占用计数与总占用不一致");
    }

    @ParameterizedTest
    @EnumSource(value = Card.Type.class, names = {"EYEBALL_ONLINE", "EYEBALL_OFFLINE"})
    void missingOrFailedUsageCountNeverReturnsTheKnownTotalAsSuccess(Card.Type usage) {
        String id = createDesign();
        counts(id, 3, 0, 0);
        when(client.countBy(Card.class, occupancyOptions(id, usage))).thenReturn(Mono.empty());
        assertThatThrownBy(() -> inventory(id)).hasMessageContaining("503").hasRootCauseMessage("库存索引未返回计数");
        when(client.countBy(Card.class, occupancyOptions(id, usage)))
            .thenReturn(Mono.error(new IllegalStateException("usage index unavailable")));
        assertThatThrownBy(() -> inventory(id)).hasMessageContaining("503").hasRootCauseMessage("usage index unavailable");
    }

    @Test
    void stockReadsAndEditsRequireCurrentInstanceAccessAndCannotReadForeignDesigns() {
        var design = createDesign(20);
        assertThatThrownBy(() -> service.forCardBuild(alice, "instance-b", design.cardDesignId()).block())
            .hasMessageContaining("404");
        when(callsigns.requireAccessible(alice, "instance-a"))
            .thenReturn(Mono.error(new ResponseStatusException(HttpStatus.FORBIDDEN)));
        assertThatThrownBy(() -> service.getDesign(alice, "instance-a", design.cardDesignId()).block()).hasMessageContaining("403");
        assertThatThrownBy(() -> inventory(design.cardDesignId())).hasMessageContaining("403");
        assertThatThrownBy(() -> service.forCardBuild(alice, "instance-a", design.cardDesignId()).block()).hasMessageContaining("403");
        assertThatThrownBy(() -> service.updateDesign(alice, "instance-a", design.cardDesignId(), edit(design, 30L)).block())
            .hasMessageContaining("403");
        verify(client, never()).countBy(eq(Card.class), any(ListOptions.class));
        verify(reservations, never()).remaining(anyString(), anyString());
    }

    @Test
    void authorizationFailurePreventsStorageReadsAndWrites() {
        assertThatThrownBy(() -> service.createDesign(alice, "private-instance", command(20L)).block())
            .hasMessageContaining("403");
        assertThatThrownBy(() -> service.getDesign(alice, "private-instance", "design").block()).hasMessageContaining("403");
        assertThatThrownBy(() -> service.forCardBuild(alice, "private-instance", "design").block()).hasMessageContaining("403");
        assertThatThrownBy(() -> service.summaries(alice, "private-instance", List.of("design")).block()).hasMessageContaining("403");
        verify(client, never()).fetch(eq(CardDesign.class), anyString());
        verify(client, never()).create(any(CardDesign.class));
        verify(client, never()).countBy(eq(Card.class), any(ListOptions.class));
    }

    @Test
    void indexesNotReadyCannotReturnPreviouslyKnownInventory() {
        String id = createDesign();
        operations.indexesStopped();
        assertThatThrownBy(() -> inventory(id)).hasMessageContaining("503");
        assertThatThrownBy(() -> service.forCardBuild(alice, "instance-a", id).block()).hasMessageContaining("503");
        verify(client, never()).countBy(eq(Card.class), any(ListOptions.class));
    }

    @Test
    void lostDesignWriteAcknowledgementPausesThenRecoversOriginalObjectAfterRebuild() {
        when(client.create(any(CardDesign.class))).thenAnswer(call -> Mono.defer(() -> {
            CardDesign design = call.getArgument(0);
            design.getMetadata().setVersion(1L);
            designs.put(design.getMetadata().getName(), copy(design));
            return Mono.error(new IllegalStateException("acknowledgement lost"));
        }));
        var command = command(20L);
        assertThatThrownBy(() -> service.createDesign(alice, "instance-a", command).block()).hasMessageContaining("503");
        var saved = designs.values().iterator().next();
        var pending = saved.getPendingAudit();
        assertThatThrownBy(() -> inventory(saved.getMetadata().getName())).hasMessageContaining("503");
        operations.indexesReady();
        var recovered = service.createDesign(alice, "instance-a", command).block();
        assertThat(recovered.cardDesignId()).isEqualTo(saved.getMetadata().getName());
        assertThat(recovered.totalQuantity()).isEqualTo(20);
        assertThat(recovered.auditPending()).isFalse();
        assertThat(events.get(pending.id())).isEqualTo(pending);
        assertThat(designs).hasSize(1);
    }

    @Test
    void designAuditFailureKeepsSavedTotalAndBlocksNewCardsUntilOriginalEventIsCompleted() {
        when(audit.append(any())).thenReturn(Mono.error(new IllegalStateException("audit unavailable")));
        var command = command(20L);
        assertThatThrownBy(() -> service.createDesign(alice, "instance-a", command).block()).hasMessageContaining("503");
        var saved = designs.values().iterator().next();
        String id = saved.getMetadata().getName();
        var pending = saved.getPendingAudit();
        String revision = saved.getBusinessRevision();
        assertThat(inventory(id).available()).isEqualTo(20);
        assertThat(inventory(id).creatable()).isZero();
        assertThatThrownBy(() -> operations.run(() -> service.forNewCard("instance-a", id, null, Card.Type.QSL)).block())
            .hasMessageContaining("409");
        successfulAudit();
        var recovered = service.retryDesignAudit(alice, "instance-a", id).block();
        assertThat(recovered.auditPending()).isFalse();
        assertThat(service.createDesign(alice, "instance-a", command).block()).isEqualTo(recovered);
        assertThat(events.values()).containsExactly(pending);
        assertThat(designs.get(id).getBusinessRevision()).isEqualTo(revision);
    }

    @Test
    void hiddenDesignCannotLeakThroughOriginalCreateAuditRecoveryOrStockRead() {
        var command = command(20L);
        var design = service.createDesign(alice, "instance-a", command).block();
        service.softDeleteDesign(alice, "instance-a", design.cardDesignId(), new StockModels.ChangeStock(design.version())).block();
        doReturn(Mono.error(new ResponseStatusException(HttpStatus.FORBIDDEN)))
            .when(callsigns).requireManagement(alice, "instance-a", PermissionNode.P03);
        assertThatThrownBy(() -> service.createDesign(alice, "instance-a", command).block()).hasMessageContaining("403");
        assertThatThrownBy(() -> service.retryDesignAudit(alice, "instance-a", design.cardDesignId()).block()).hasMessageContaining("403");
        assertThatThrownBy(() -> service.getDesign(alice, "instance-a", design.cardDesignId()).block()).hasMessageContaining("403");
        assertThatThrownBy(() -> service.forCardBuild(alice, "instance-a", design.cardDesignId()).block()).hasMessageContaining("403");
        assertThatThrownBy(() -> inventory(design.cardDesignId())).hasMessageContaining("403");
    }

    @Test
    void blockedSuperuserCanReadAndRecoverHiddenDesignWithoutBusinessManagement() {
        var design = createDesign(20);
        String id = design.cardDesignId();
        service.softDeleteDesign(alice, "instance-a", id, new StockModels.ChangeStock(design.version())).block();
        designs.get(id).setPendingAudit(event(id));
        var admin = new Actor("admin", true, true, true);
        var blocked = new CallsignInstance();
        blocked.setMetadata(RequestIdentity.metadata("instance-a"));
        blocked.setSpec(new CallsignInstance.Spec("BI1KBU", "alice", "default-instance-a", true, true,
            "alice", Instant.now(), "alice", Instant.now(), null, 0));
        when(callsigns.requireAccessible(admin, "instance-a")).thenReturn(Mono.just(blocked));
        doReturn(Mono.error(new ResponseStatusException(HttpStatus.FORBIDDEN)))
            .when(callsigns).requireManagement(admin, "instance-a", PermissionNode.P03);
        assertThat(service.getDesign(admin, "instance-a", id).block().deleted()).isTrue();
        assertThat(service.forCardBuild(admin, "instance-a", id).block().inventory().available()).isEqualTo(20);
        assertThat(service.listDesigns(admin, "instance-a", 1, 20, true, false).block().total()).isPositive();
        assertThat(service.retryDesignAudit(admin, "instance-a", id).block().deleted()).isTrue();
        verify(callsigns, never()).requireManagement(admin, "instance-a", PermissionNode.P03);
    }

    @ParameterizedTest
    @MethodSource("invalidPages")
    void rejectsInvalidPagination(int page, int size) {
        assertThatThrownBy(() -> service.listDesigns(alice, "instance-a", page, size)).hasMessageContaining("400");
        assertThatThrownBy(() -> service.pendingDesigns(alice, "instance-a", page, size)).hasMessageContaining("400");
    }

    @ParameterizedTest
    @MethodSource("cardPurposes")
    void everyCreationUsageStillRequiresTheDesignPurpose(CardDesign.Usages purpose, Card.Type usage, boolean allowed) {
        var original = createDesign(20);
        var design = service.updateDesign(alice, "instance-a", original.cardDesignId(), new StockModels.UpdateDesign(
            original.version(), original.name(), purpose, null, true, null, 1L, 20L)).block();
        if (allowed) {
            assertThat(newCard(design, usage).design().getMetadata().getName()).isEqualTo(design.cardDesignId());
        } else {
            assertThatThrownBy(() -> newCard(design, usage)).isInstanceOfSatisfying(CardCreationConflict.class,
                error -> assertThat(error.reasonCode()).isEqualTo(CardCreationConflict.Reason.STOCK_UNAVAILABLE));
        }
    }

    @Test
    void businessRevisionSurvivesReplayNoOpAndHaloVersionResetButChangesForTotalEdits() {
        var command = command(20L);
        var design = service.createDesign(alice, "instance-a", command).block();
        String id = design.cardDesignId();
        var original = service.forCardBuild(alice, "instance-a", id).block();
        assertThat(UUID.fromString(original.designBusinessRevision())).isNotNull();
        service.createDesign(alice, "instance-a", command).block();
        service.updateDesign(alice, "instance-a", id, edit(design, 20L)).block();
        assertThat(service.forCardBuild(alice, "instance-a", id).block()).isEqualTo(original);
        designs.get(id).getMetadata().setVersion(0L);
        assertThat(operations.run(() -> service.forNewCardRevisions("instance-a", id,
            original.designBusinessRevision(), Card.Type.QSL)).block().design().getBusinessRevision())
            .isEqualTo(original.designBusinessRevision());
        var restored = service.getDesign(alice, "instance-a", id).block();
        service.updateDesign(alice, "instance-a", id, edit(restored, 21L)).block();
        designs.get(id).getMetadata().setVersion(original.design().version());
        assertThatThrownBy(() -> operations.run(() -> service.forNewCardRevisions("instance-a", id,
            original.designBusinessRevision(), Card.Type.QSL)).block()).isInstanceOfSatisfying(CardCreationConflict.class,
                error -> assertThat(error.reasonCode()).isEqualTo(CardCreationConflict.Reason.STOCK_CHANGED));
        assertThat(events).hasSize(2);
    }

    @Test
    void firstSoftDeletionPreservesCapacityAndTotalAndChangesTheBusinessRevisionOnlyOnce() {
        var command = new StockModels.CreateDesign(UUID.randomUUID().toString(), "多通联卡款", null,
            new CardDesign.Usages(true, false, false), null, true, 3L, 20L);
        var design = service.createDesign(alice, "instance-a", command).block();
        String id = design.cardDesignId();
        String original = designs.get(id).getBusinessRevision();
        var deleted = service.softDeleteDesign(alice, "instance-a", id, new StockModels.ChangeStock(design.version())).block();
        String revision = designs.get(id).getBusinessRevision();
        assertThat(revision).isNotEqualTo(original);
        assertThat(deleted.qsoCapacity()).isEqualTo(3);
        assertThat(deleted.totalQuantity()).isEqualTo(20);
        service.softDeleteDesign(alice, "instance-a", id, new StockModels.ChangeStock(deleted.version())).block();
        assertThat(designs.get(id).getBusinessRevision()).isEqualTo(revision);
        assertThatThrownBy(() -> service.updateDesign(alice, "instance-a", id, edit(deleted, 30L)).block())
            .hasMessageContaining("409");
        assertThat(events).hasSize(2);
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {" "})
    void plannedStockCannotGuessMissingBusinessRevision(String missing) {
        String id = createDesign();
        assertThatThrownBy(() -> operations.run(() -> service.forNewCardRevisions("instance-a", id, missing, Card.Type.QSL)).block())
            .isInstanceOfSatisfying(CardCreationConflict.class, error ->
                assertThat(error.reasonCode()).isEqualTo(CardCreationConflict.Reason.STOCK_CHANGED));
    }

    @Test
    void stockEditsAfterStorageVersionReuseRetainDistinctAuditEvents() {
        var design = createDesign(20);
        for (long quantity : List.of(21L, 22L)) {
            designs.get(design.cardDesignId()).getMetadata().setVersion(design.version());
            service.updateDesign(alice, "instance-a", design.cardDesignId(), edit(design, quantity)).block();
        }
        assertThat(events).hasSize(3);
        assertThat(designs.get(design.cardDesignId()).getSpec().totalQuantity()).isEqualTo(22);
        assertThat(designs.get(design.cardDesignId()).getPendingAudit()).isNull();
    }

    @Test
    void newCardStockKeepsVersionAndForeignDesignConflictReasons() {
        var design = createDesign(20);
        assertThatThrownBy(() -> operations.run(() -> service.forNewCard("instance-a", design.cardDesignId(),
            design.version() + 1, Card.Type.QSL)).block()).isInstanceOfSatisfying(CardCreationConflict.class,
                error -> assertThat(error.reasonCode()).isEqualTo(CardCreationConflict.Reason.STOCK_CHANGED));
        assertThatThrownBy(() -> operations.run(() -> service.forNewCard("instance-b", design.cardDesignId(),
            null, Card.Type.QSL)).block()).isInstanceOfSatisfying(CardCreationConflict.class, error -> {
                assertThat(error.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
                assertThat(error.reasonCode()).isEqualTo(CardCreationConflict.Reason.STOCK_UNAVAILABLE);
            });
    }

    @Test
    void reservationCapacityChecksEveryDesignAndDoesNotPersistAPartialReservation() {
        String first = createDesign(3).cardDesignId();
        String second = createDesign(2).cardDesignId();
        when(reservations.remaining("instance-a", first)).thenReturn(Mono.just(2L));
        var amounts = new LinkedHashMap<String, Long>();
        amounts.put(first, 1L);
        amounts.put(second, 3L);
        assertThatThrownBy(() -> operations.run(() -> service.requireReservationCapacityWithinOperation("instance-a", amounts)).block())
            .hasMessageContaining("409");
        amounts.put(second, 2L);
        operations.run(() -> service.requireReservationCapacityWithinOperation("instance-a", amounts)).block();
        assertThat(designs).hasSize(2);
        assertThat(events).hasSize(2);
        assertThat(inventory(first).reserved()).isEqualTo(2);
        assertThatThrownBy(() -> operations.run(() -> service.requireReservationCapacityWithinOperation("instance-b", amounts)).block())
            .hasMessageContaining("404");
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(longs = {0, -1})
    void reservationCapacityRequiresPositiveQuantities(Long quantity) {
        String id = createDesign();
        var amounts = new HashMap<String, Long>();
        amounts.put(id, quantity);
        assertThatThrownBy(() -> operations.run(() -> service.requireReservationCapacityWithinOperation("instance-a", amounts)).block())
            .hasMessageContaining("400");
        verify(client, never()).countBy(eq(Card.class), any(ListOptions.class));
    }

    @ParameterizedTest
    @EnumSource(value = CardApplication.State.class, names = {"PENDING", "WAITING_CORRECTION", "APPROVED", "REJECTED"})
    void unconvertedReservationsPreventDisablingAndDeletionUntilTerminalAuditClears(CardApplication.State state) {
        var design = createDesign(20);
        String id = design.cardDesignId();
        var application = reservedApplication(id, CardApplication.Kind.QSL, 1);
        application.setState(state);
        if (state == CardApplication.State.REJECTED) { application.setPendingAudit(event("rejection")); }
        var stock = stockWithApplications(id, List.of(application), List.of());
        String before = JsonUtils.objectToJson(designs.get(id));
        var originalEvents = Map.copyOf(events);

        assertThatThrownBy(() -> stock.updateDesign(alice, "instance-a", id,
            change(design, new CardDesign.Usages(true, false, false), false, 1)).block()).hasMessageContaining("不能停用");
        assertThatThrownBy(() -> stock.softDeleteDesign(alice, "instance-a", id,
            new StockModels.ChangeStock(design.version())).block()).hasMessageContaining("不能删除");
        assertThat(JsonUtils.objectToJson(designs.get(id))).isEqualTo(before);
        assertThat(events).isEqualTo(originalEvents);

        if (state == CardApplication.State.REJECTED) {
            application.setPendingAudit(null);
            assertThat(stock.softDeleteDesign(alice, "instance-a", id,
                new StockModels.ChangeStock(design.version())).block().deleted()).isTrue();
        }
    }

    @ParameterizedTest
    @MethodSource("reservedUsages")
    void purposeChangesOnlyNeedToCoverUnconvertedApplicationTypes(CardApplication.Kind kind,
                                                                 CardDesign.Usages purpose, boolean allowed) {
        var design = service.createDesign(alice, "instance-a", new StockModels.CreateDesign(UUID.randomUUID().toString(),
            "两用卡款", null, new CardDesign.Usages(true, true, true), null, true, 4L, 20L)).block();
        String id = design.cardDesignId();
        var stock = stockWithApplications(id, List.of(reservedApplication(id, kind,
            kind == CardApplication.Kind.QSL ? 1 : 0)), List.of());
        var command = change(design, purpose, true, 1);
        if (allowed) {
            var result = stock.updateDesign(alice, "instance-a", id, command).block();
            assertThat(result.usages()).isEqualTo(purpose);
            assertThat(result.qsoCapacity()).isEqualTo(1);
        } else {
            String before = JsonUtils.objectToJson(designs.get(id));
            assertThatThrownBy(() -> stock.updateDesign(alice, "instance-a", id, command).block())
                .hasMessageContaining("用途须保留");
            assertThat(JsonUtils.objectToJson(designs.get(id))).isEqualTo(before);
            assertThat(events).hasSize(1);
        }
    }

    @Test
    void mixedUnconvertedKindsRequireBothPurposes() {
        var design = service.createDesign(alice, "instance-a", new StockModels.CreateDesign(UUID.randomUUID().toString(),
            "混合申请卡款", null, new CardDesign.Usages(true, true, true), null, true, 1L, 20L)).block();
        String id = design.cardDesignId();
        var stock = stockWithApplications(id, List.of(reservedApplication(id, CardApplication.Kind.QSL, 1),
            reservedApplication(id, CardApplication.Kind.EYEBALL, 0)), List.of());
        for (var purpose : List.of(new CardDesign.Usages(true, false, false), new CardDesign.Usages(false, true, true))) {
            assertThatThrownBy(() -> stock.updateDesign(alice, "instance-a", id,
                change(design, purpose, true, 1)).block()).hasMessageContaining("用途须保留");
        }
        assertThat(stock.getDesign(alice, "instance-a", id).block()).isEqualTo(design);
        assertThat(events).hasSize(1);
    }

    @ParameterizedTest
    @ValueSource(longs = {1, 2, 3, 5})
    void capacityUsesEachSavedUnconvertedGroupRatherThanAllQsoCount(long capacity) {
        var design = service.createDesign(alice, "instance-a", new StockModels.CreateDesign(UUID.randomUUID().toString(),
            "分组卡款", null, new CardDesign.Usages(true, false, false), null, true, 4L, 20L)).block();
        String id = design.cardDesignId();
        var stock = stockWithApplications(id, List.of(reservedApplication(id, CardApplication.Kind.QSL, 3, 2)), List.of());
        var command = change(design, new CardDesign.Usages(true, false, false), true, capacity);
        if (capacity < 3) {
            assertThatThrownBy(() -> stock.updateDesign(alice, "instance-a", id, command).block())
                .hasMessageContaining("原定合卡分组");
            assertThat(stock.getDesign(alice, "instance-a", id).block()).isEqualTo(design);
            assertThat(events).hasSize(1);
        } else {
            assertThat(stock.updateDesign(alice, "instance-a", id, command).block().qsoCapacity()).isEqualTo(capacity);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"active", "released", "soft-deleted", "voided"})
    void convertedCardsOfEveryHistoryStopConstrainingPurposeCapacityAndDeletion(String history) {
        var design = service.createDesign(alice, "instance-a", new StockModels.CreateDesign(UUID.randomUUID().toString(),
            "已转换卡款", null, new CardDesign.Usages(true, true, true), null, true, 4L, 20L)).block();
        String id = design.cardDesignId();
        var qsl = reservedApplication(id, CardApplication.Kind.QSL, 4, 2);
        var eyeball = reservedApplication(id, CardApplication.Kind.EYEBALL, 0);
        var converted = new ArrayList<Card>(List.of(sourceCard(qsl, 0, history), sourceCard(eyeball, 0, history)));
        long held = history.equals("released") ? 0 : 2;
        counts(id, held, history.equals("released") ? 0 : 1, 0);
        var stock = stockWithApplications(id, List.of(qsl, eyeball), converted);

        var reduced = stock.updateDesign(alice, "instance-a", id, change(design, new CardDesign.Usages(true, false, false), true, 2)).block();
        assertThat(reduced.usages()).isEqualTo(new CardDesign.Usages(true, false, false));
        assertThat(reduced.qsoCapacity()).isEqualTo(2);
        assertThat(stock.summaries(alice, "instance-a", List.of(id)).block().items().getFirst().reserved()).isEqualTo(1);
        assertThatThrownBy(() -> stock.softDeleteDesign(alice, "instance-a", id,
            new StockModels.ChangeStock(reduced.version())).block()).hasMessageContaining("不能删除");

        converted.add(sourceCard(qsl, 1, history));
        counts(id, history.equals("released") ? 0 : 3, history.equals("released") ? 0 : 1, 0);
        var disabled = stock.updateDesign(alice, "instance-a", id,
            change(reduced, new CardDesign.Usages(false, true, true), false, 1)).block();
        assertThat(disabled.enabled()).isFalse();
        assertThat(stock.softDeleteDesign(alice, "instance-a", id,
            new StockModels.ChangeStock(disabled.version())).block().deleted()).isTrue();
        assertThat(qsl.getAllocations()).hasSize(2);
    }

    @Test
    void reservationsDoNotFreezeNameImageOrSufficientTotalEdits() {
        var design = createDesign(20);
        String id = design.cardDesignId();
        var stock = stockWithApplications(id, List.of(reservedApplication(id, CardApplication.Kind.QSL, 1)), List.of());
        var image = new CardImage("new-image", "/new-image.png");
        when(images.select(alice, "new-image")).thenReturn(Mono.just(image));
        when(images.view(image)).thenReturn(Mono.empty());

        var changed = stock.updateDesign(alice, "instance-a", id,
            new StockModels.UpdateDesign(design.version(), "新名字", new CardDesign.Usages(true, false, false), "v2", true,
                "new-image", 1L, 1L)).block();

        assertThat(changed.name()).isEqualTo("新名字");
        assertThat(changed.totalQuantity()).isEqualTo(1);
        assertThat(designs.get(id).getImage()).isEqualTo(image);
        assertThat(stock.summaries(alice, "instance-a", List.of(id)).block().items().getFirst().available()).isZero();
    }

    @ParameterizedTest
    @ValueSource(strings = {"application", "card"})
    void failedUnconvertedQueriesCannotPermitDesignMutationOrDeletion(String failingQuery) {
        var design = createDesign(20);
        String id = design.cardDesignId();
        var stock = stockWithApplications(id, List.of(reservedApplication(id, CardApplication.Kind.QSL, 1)), List.of());
        var error = new IllegalStateException("reservation query failed");
        if (failingQuery.equals("application")) {
            doReturn(Flux.error(error)).when(client).listAll(eq(CardApplication.class), any(ListOptions.class), any(Sort.class));
        } else {
            doReturn(Flux.error(error)).when(client).listAll(eq(Card.class), any(ListOptions.class), any(Sort.class));
        }
        String before = JsonUtils.objectToJson(designs.get(id));
        assertThatThrownBy(() -> stock.updateDesign(alice, "instance-a", id,
            change(design, new CardDesign.Usages(true, false, false), false, 1)).block()).hasMessageContaining("503");
        assertThatThrownBy(() -> stock.softDeleteDesign(alice, "instance-a", id,
            new StockModels.ChangeStock(design.version())).block()).isSameAs(error);
        assertThat(JsonUtils.objectToJson(designs.get(id))).isEqualTo(before);
        assertThat(events).hasSize(1);
    }

    @ParameterizedTest
    @EnumSource(value = Card.Type.class, names = {"QSL", "EYEBALL_ONLINE"})
    void applicationStockMayConvertItsReservationWhenOrdinaryAvailableIsZero(Card.Type type) {
        var design = service.createDesign(alice, "instance-a", new StockModels.CreateDesign(UUID.randomUUID().toString(),
            "预占卡款", null, new CardDesign.Usages(true, true, true), null, true, 1L, 2L)).block();
        String id = design.cardDesignId();
        String revision = designs.get(id).getBusinessRevision();
        counts(id, 1, 0, 0);
        when(reservations.remaining("instance-a", id)).thenReturn(Mono.just(1L));

        assertThatThrownBy(() -> newCard(design, type)).hasMessageContaining("预占不可用于普通建卡");
        var result = operations.run(() -> service.forReservedCard("instance-a", id, revision, type)).block();

        assertThat(result.design().getMetadata().getName()).isEqualTo(id);
        assertThat(inventory(id).available()).isZero();
        assertThat(events).hasSize(1);
    }

    @ParameterizedTest
    @CsvSource({"0,0", "1,2", "2,1"})
    void applicationStockRequiresAReservationAndRejectsExhaustedOrAnomalousStock(long reserved, long occupied) {
        var design = createDesign(2);
        String id = design.cardDesignId();
        counts(id, occupied, 0, 0);
        when(reservations.remaining("instance-a", id)).thenReturn(Mono.just(reserved));
        String revision = designs.get(id).getBusinessRevision();

        assertThatThrownBy(() -> operations.run(() -> service.forReservedCard("instance-a", id,
            revision, Card.Type.QSL)).block()).isInstanceOfSatisfying(CardCreationConflict.class,
                error -> assertThat(error.reasonCode()).isEqualTo(CardCreationConflict.Reason.STOCK_UNAVAILABLE));
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {" ", "stale-revision"})
    void applicationStockCannotUseAnAbsentOrOldDesignRevision(String revision) {
        var design = createDesign(2);
        when(reservations.remaining("instance-a", design.cardDesignId())).thenReturn(Mono.just(1L));

        assertThatThrownBy(() -> operations.run(() -> service.forReservedCard("instance-a", design.cardDesignId(),
            revision, Card.Type.QSL)).block()).isInstanceOfSatisfying(CardCreationConflict.class,
                error -> assertThat(error.reasonCode()).isEqualTo(CardCreationConflict.Reason.STOCK_CHANGED));
    }

    @ParameterizedTest
    @ValueSource(strings = {"disabled", "deleted", "pending", "wrong-purpose", "foreign"})
    void applicationStockRetainsDesignAvailabilityPurposeAndScopeChecks(String unavailable) {
        var design = createDesign(2);
        String id = design.cardDesignId();
        var stored = designs.get(id);
        var previous = stored.getSpec();
        stored.setSpec(new CardDesign.Spec(unavailable.equals("foreign") ? "instance-b" : previous.callsignId(),
            previous.name(), unavailable.equals("wrong-purpose") ? new CardDesign.Usages(false, true, true) : previous.usages(),
            previous.designVersion(), !unavailable.equals("disabled"), unavailable.equals("deleted"),
            previous.qsoCapacity(), previous.totalQuantity(), previous.createdBy(), previous.createdAt(),
            previous.updatedBy(), previous.updatedAt()));
        if (unavailable.equals("pending")) { stored.setPendingAudit(event(id)); }
        when(reservations.remaining("instance-a", id)).thenReturn(Mono.just(1L));

        assertThatThrownBy(() -> operations.run(() -> service.forReservedCard("instance-a", id,
            stored.getBusinessRevision(), Card.Type.QSL)).block()).isInstanceOfSatisfying(CardCreationConflict.class,
                error -> assertThat(error.reasonCode()).isEqualTo(CardCreationConflict.Reason.STOCK_UNAVAILABLE));
        verify(client, never()).countBy(eq(Card.class), any(ListOptions.class));
    }

    @Test
    void applicationStockCannotTreatFailedInventoryAsAPermittedConversion() {
        var design = createDesign(2);
        String id = design.cardDesignId();
        when(reservations.remaining("instance-a", id)).thenReturn(Mono.error(new IllegalStateException("index failed")));

        assertThatThrownBy(() -> operations.run(() -> service.forReservedCard("instance-a", id,
            designs.get(id).getBusinessRevision(), Card.Type.QSL)).block()).hasMessageContaining("503");
        assertThat(events).hasSize(1);
    }

    private static Stream<Arguments> exactOccupancyCounts() {
        return Stream.of(Arguments.of(0L, 0L, 0L), Arguments.of(3L, 1L, 2L),
            Arguments.of(Long.MAX_VALUE, Long.MAX_VALUE - 1, 1L));
    }

    private static Stream<Arguments> invalidOccupancyCounts() {
        return Stream.of(Arguments.of(3L, 4L, 0L), Arguments.of(-1L, 0L, 0L),
            Arguments.of(3L, -1L, 0L), Arguments.of(3L, 0L, -1L), Arguments.of(3L, 2L, 2L),
            Arguments.of(Long.MAX_VALUE, Long.MAX_VALUE, 1L));
    }

    private static Stream<Arguments> invalidPages() {
        return Stream.of(Arguments.of(0, 20), Arguments.of(1, 0), Arguments.of(1, 101));
    }

    @Test
    void offlineSelectionCannotReadStockWithoutInstancePermission() {
        when(callsigns.requireAccessible(alice, "instance-a"))
            .thenReturn(Mono.error(new ResponseStatusException(HttpStatus.FORBIDDEN, "无权访问")));
        assertThatThrownBy(() -> service.listDesigns(alice, "instance-a", 1, 20, false, true,
            Card.Type.EYEBALL_OFFLINE).block()).hasMessageContaining("403");
        verify(client, never()).fetch(eq(CardDesign.class), anyString());
        verify(client, never()).countBy(eq(Card.class), any(ListOptions.class));
    }

    @Test
    void allUsagesCanBeClosedWithoutDisablingOrChangingStock() {
        var original = createDesign(20);
        var updated = service.updateDesign(alice, "instance-a", original.cardDesignId(),
            change(original, new CardDesign.Usages(false, false, false), true, 1)).block();
        assertThat(updated.enabled()).isTrue();
        assertThat(updated.usages()).isEqualTo(new CardDesign.Usages(false, false, false));
        var stock = inventory(original.cardDesignId());
        assertThat(stock.totalQuantity()).isEqualTo(20);
        assertThat(stock.available()).isEqualTo(20);
        assertThat(stock.creatable()).isZero();
        var changes = events.values().stream().filter(event -> event.action().equals("UPDATE"))
            .flatMap(event -> event.changes().stream()).toList();
        assertThat(changes).contains(new AuditEvent.Change("usages.qsl", "true", "false"));
        assertThat(changes).noneMatch(change -> change.field().equals("enabled"));
    }

    @Test
    void missingUsageDeclarationDoesNotSilentlyChooseOrReenableAType() {
        var original = createDesign(20);
        assertThatThrownBy(() -> service.updateDesign(alice, "instance-a", original.cardDesignId(),
            change(original, null, true, 1)).block()).hasMessageContaining("三个可用标记");
        assertThatThrownBy(() -> service.createDesign(alice, "instance-a", new StockModels.CreateDesign(
            UUID.randomUUID().toString(), "缺标记", null, null, null, true, 1L, 20L)).block())
            .hasMessageContaining("三个可用标记");
        assertThat(designs).hasSize(1);
    }

    private static Stream<Arguments> cardPurposes() {
        return java.util.stream.IntStream.range(0, 8).boxed().flatMap(mask ->
            Stream.of(Card.Type.values()).map(type -> Arguments.of(usages(mask), type, switch (type) {
                case QSL -> (mask & 1) != 0;
                case EYEBALL_ONLINE -> (mask & 2) != 0;
                case EYEBALL_OFFLINE -> (mask & 4) != 0;
            })));
    }

    private static Stream<Arguments> reservedUsages() {
        return java.util.stream.IntStream.range(0, 8).boxed().flatMap(mask ->
            Stream.of(CardApplication.Kind.values()).map(kind -> Arguments.of(kind, usages(mask),
                (mask & (kind == CardApplication.Kind.QSL ? 1 : 2)) != 0)));
    }

    private static CardDesign.Usages usages(int mask) {
        return new CardDesign.Usages((mask & 1) != 0, (mask & 2) != 0, (mask & 4) != 0);
    }


    private StockService stockWithApplications(String designId, List<CardApplication> applications, List<Card> cards) {
        when(client.listAll(eq(CardApplication.class), any(ListOptions.class), any(Sort.class))).thenAnswer(call -> {
            ListOptions options = call.getArgument(1);
            assertThat(options.getFieldSelector().query()).isEqualTo(ListOptions.builder()
                .andQuery(equal("spec.callsignId", "instance-a"))
                .andQuery(equal("reservedDesignIds", designId)).build().getFieldSelector().query());
            assertThat((Sort) call.getArgument(2)).isEqualTo(Sort.unsorted());
            return Flux.defer(() -> Flux.fromStream(applications.stream()
                .filter(application -> application.reservedDesignIds().contains(designId))));
        });
        when(client.listAll(eq(Card.class), any(ListOptions.class), any(Sort.class))).thenAnswer(call -> {
            ListOptions options = call.getArgument(1);
            var application = applications.stream().filter(value -> ListOptions.builder()
                .andQuery(equal("spec.callsignId", "instance-a"))
                .andQuery(equal("applicationId", value.getMetadata().getName()))
                .andQuery(equal("spec.cardDesignId", designId)).build().getFieldSelector().query()
                .equals(options.getFieldSelector().query())).findFirst().orElseThrow();
            assertThat((Sort) call.getArgument(2)).isEqualTo(Sort.unsorted());
            return Flux.defer(() -> Flux.fromStream(cards.stream().filter(card -> card.getApplicationSource()
                .applicationId().equals(application.getMetadata().getName()))));
        });
        return new StockService(client, callsigns, operations, audit, images, new ApplicationReservations(client));
    }

    private static CardApplication reservedApplication(String designId, CardApplication.Kind kind, int... sizes) {
        String id = "application-" + UUID.randomUUID();
        var choices = new ArrayList<CardApplication.Selection>();
        var allocations = new ArrayList<ApplicationAllocation>();
        for (int item = 0; item < sizes.length; item++) {
            var qsos = new ArrayList<CardBuildTask.QsoHint>();
            for (int number = 0; number < sizes[item]; number++) {
                String qsoId = id + "-" + item + "-" + number;
                var fields = new PublicQsoFields("BI1KBU", "BG1TEST/P", "2026-11-11", "12:00:00", "CW", "20m", "14.050", null);
                choices.add(new CardApplication.Selection(qsoId, "revision", fields, designId, "卡款", null));
                qsos.add(new CardBuildTask.QsoHint(qsoId, "revision", fields.stationCallsign(), fields.call(),
                    fields.qsoDate(), fields.timeOn(), fields.mode(), fields.band(), fields.freq()));
            }
            if (kind == CardApplication.Kind.EYEBALL) {
                choices.add(new CardApplication.Selection(null, null, null, designId, "卡款", null));
            }
            allocations.add(new ApplicationAllocation(item + 1, designId, qsos));
        }
        var value = new CardApplication();
        value.setMetadata(RequestIdentity.metadata(id));
        value.setSpec(new CardApplication.Spec("instance-a", kind, "BI1KBU", "BG1TEST/P", Instant.now(), choices,
            new CardApplication.Delivery(CardApplication.Route.DIRECT,
                new CardApplication.Contact("收件人", null, "完整地址", null, null, null), null, null), null, null, "digest"));
        value.setAllocations(allocations);
        return value;
    }

    private static Card sourceCard(CardApplication application, int itemIndex, String history) {
        var allocation = application.getAllocations().get(itemIndex);
        String id = application.getMetadata().getName();
        Instant at = Instant.now();
        var card = new Card();
        card.setMetadata(RequestIdentity.metadata("card-" + UUID.randomUUID()));
        card.getMetadata().setVersion(1L);
        card.setSpec(new Card.Spec("instance-a", allocation.cardDesignId(), "卡款", List.of(), Card.Stage.CREATION,
            false, false, null, null, "alice", at, "alice", at));
        if (application.getSpec().kind() == CardApplication.Kind.EYEBALL) {
            card.setEyeball(new Card.EyeballSnapshot("exchange-" + id,
                new com.bi1kbu.qsl.eyeball.EyeballFields("BI1KBU", "BG1TEST/P", "2026-11-11", "12:00:00", null, null)));
        }
        card.setApplicationSource(new Card.ApplicationSource(id, allocation.commandId(id), allocation.number()));
        if (history.equals("released")) { card.setSpec(card.getSpec().releasedBy("alice", at)); }
        if (history.equals("soft-deleted")) { card.setSpec(card.getSpec().deletedBy("alice", at)); }
        if (history.equals("voided")) {
            card.setSpec(card.getSpec().completedBy("alice", at));
            card.setProduction(new Card.Production(Card.ProductionMethod.HANDWRITTEN, "alice", at));
            card.setVoiding(new Card.Voiding(1L, "作废", "alice", at));
        }
        return card;
    }

    private static StockModels.UpdateDesign change(StockModels.DesignView design, CardDesign.Usages purpose,
                                                   boolean enabled, long capacity) {
        return new StockModels.UpdateDesign(design.version(), design.name(), purpose, design.designVersion(), enabled,
            null, capacity, design.totalQuantity());
    }

    private static ListOptions occupancyOptions(String designId, Card.Type usage) {
        var options = ListOptions.builder().andQuery(equal("spec.callsignId", "instance-a"))
            .andQuery(equal("spec.cardDesignId", designId)).andQuery(equal("spec.released", "false"));
        if (usage != null) { options.andQuery(equal("type", usage.name())); }
        return options.build();
    }

    private void counts(String id, long occupied, long online, long offline) {
        when(client.countBy(Card.class, occupancyOptions(id, null))).thenReturn(Mono.just(occupied));
        when(client.countBy(Card.class, occupancyOptions(id, Card.Type.EYEBALL_ONLINE))).thenReturn(Mono.just(online));
        when(client.countBy(Card.class, occupancyOptions(id, Card.Type.EYEBALL_OFFLINE))).thenReturn(Mono.just(offline));
    }

    private StockModels.DesignInventory inventory(String id) {
        return service.summaries(alice, "instance-a", List.of(id)).block().items().getFirst();
    }

    private StockService.CardStock newCard(StockModels.DesignView design, Card.Type usage) {
        return operations.run(() -> service.forNewCard("instance-a", design.cardDesignId(), design.version(), usage)).block();
    }

    private static StockModels.CreateDesign command(Long total) {
        return new StockModels.CreateDesign(UUID.randomUUID().toString(), "测试卡款", null, new CardDesign.Usages(true, false, false), null, null, null, total);
    }

    private static StockModels.UpdateDesign edit(StockModels.DesignView design, Long total) {
        return new StockModels.UpdateDesign(design.version(), design.name(), design.usages(), design.designVersion(),
            design.enabled(), null, design.qsoCapacity(), total);
    }

    private String createDesign() { return createDesign(20).cardDesignId(); }

    private StockModels.DesignView createDesign(long total) {
        return service.createDesign(alice, "instance-a", command(total)).block();
    }

    private static AuditEvent event(String id) {
        return new AuditEvent(id + ":pending", Instant.now(), "alice", "instance-a", "CardDesign", id,
            "UPDATE", List.of());
    }

    private void successfulAudit() {
        when(audit.append(any())).thenAnswer(call -> Mono.fromRunnable(() -> {
            AuditEvent event = call.getArgument(0);
            var existing = events.putIfAbsent(event.id(), event);
            assertThat(existing == null || existing.equals(event)).isTrue();
        }));
    }

    private void successfulUpdates() {
        when(client.update(any(CardDesign.class))).thenAnswer(call -> Mono.fromSupplier(() -> {
            CardDesign design = call.getArgument(0);
            design.getMetadata().setVersion(design.getMetadata().getVersion() + 1);
            designs.put(design.getMetadata().getName(), copy(design));
            return design;
        }));
    }

    private static CardDesign copy(CardDesign value) {
        return value == null ? null : JsonUtils.jsonToObject(JsonUtils.objectToJson(value), CardDesign.class);
    }
}
