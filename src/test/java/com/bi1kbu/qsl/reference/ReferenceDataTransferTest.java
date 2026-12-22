package com.bi1kbu.qsl.reference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static run.halo.app.extension.index.query.Queries.contains;
import static run.halo.app.extension.index.query.Queries.equal;

import com.bi1kbu.qsl.api.RequestIdentity;
import com.bi1kbu.qsl.audit.AuditEvent;
import com.bi1kbu.qsl.audit.AuditWriter;
import com.bi1kbu.qsl.backup.QslMaintenance;
import com.bi1kbu.qsl.security.AccessControl;
import com.bi1kbu.qsl.security.AccessControl.Actor;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.domain.Sort;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import run.halo.app.extension.ListOptions;
import run.halo.app.extension.ReactiveExtensionClient;

class ReferenceDataTransferTest {
    private static final String BUREAU_NAME = "测试卡片局";
    private static final String AREA = "北京市西城区";
    private static final String FIRST_ADDRESS = "测试路一号二层";
    private static final String SECOND_ADDRESS = "测试路二号";
    private static final String SUBJECT = "BA1ABC";
    private static final Instant VERIFIED = Instant.parse("2026-10-20T12:30:00Z");
    private static final String SOURCE_ACCOUNT = "original-operator";
    private final Actor admin = new Actor("admin", true, true, true);
    private final ReactiveExtensionClient client = mock(ReactiveExtensionClient.class);
    private final AccessControl access = mock(AccessControl.class);
    private final AuditWriter writer = mock(AuditWriter.class);
    private final EquipmentService equipment = mock(EquipmentService.class);
    private final ProfileClaimLifecycle claims = mock(ProfileClaimLifecycle.class);
    private final ReferenceOperations operations = new ReferenceOperations(new QslMaintenance());
    private final ReferenceAudit audit = new ReferenceAudit(client, operations, writer);
    private final BureauService bureaus = new BureauService(client, operations, audit, access);
    private final SharedProfileService profiles = new SharedProfileService(client, operations, audit, access, equipment, claims);
    private final ReferenceDataTransfer service = new ReferenceDataTransfer(client, operations, access, audit, bureaus, profiles, equipment);
    private final Map<String, Bureau> bureauRecords = new LinkedHashMap<>();
    private final Map<String, SharedProfile> profileRecords = new LinkedHashMap<>();
    private final List<AuditEvent> events = new ArrayList<>();

    @BeforeEach
    void storage() {
        operations.indexesReady();
        when(access.requireSuperuser(admin)).thenReturn(Mono.just(admin));
        when(client.fetch(eq(Bureau.class), anyString())).thenAnswer(call ->
            Mono.fromSupplier(() -> bureauRecords.get(call.getArgument(1))));
        when(client.listAll(eq(Bureau.class), any(ListOptions.class), any(Sort.class))).thenAnswer(call -> {
            var selector = ((ListOptions) call.getArgument(1)).getFieldSelector().query();
            return Flux.defer(() -> Flux.fromIterable(bureauRecords.values()).filter(value ->
                selector.equals(equal("deleted", "false")) && !value.getSpec().deleted()
                    || selector.equals(contains("search", ReferenceText.key(BUREAU_NAME)))
                        && value.getSpec().name().equals(BUREAU_NAME)));
        });
        when(client.listAll(eq(SharedProfile.class), any(ListOptions.class), any(Sort.class))).thenAnswer(call -> {
            var selector = ((ListOptions) call.getArgument(1)).getFieldSelector().query();
            return Flux.defer(() -> Flux.fromIterable(profileRecords.values()).filter(value ->
                selector.equals(equal("deleted", "false")) && !value.getSpec().deleted()
                    || selector.equals(equal("subject", value.getSpec().subject()))));
        });
        when(client.create(any(Bureau.class))).thenAnswer(call ->
            Mono.fromSupplier(() -> save(call.<Bureau>getArgument(0))));
        when(client.update(any(Bureau.class))).thenAnswer(call ->
            Mono.fromSupplier(() -> save(call.<Bureau>getArgument(0))));
        when(client.create(any(SharedProfile.class))).thenAnswer(call ->
            Mono.fromSupplier(() -> save(call.<SharedProfile>getArgument(0))));
        when(client.update(any(SharedProfile.class))).thenAnswer(call ->
            Mono.fromSupplier(() -> save(call.<SharedProfile>getArgument(0))));
        when(writer.append(any(AuditEvent.class))).thenAnswer(call -> Mono.fromRunnable(() -> events.add(call.getArgument(0))));
    }

    @Test
    void bureauImportDistinguishesAddressesAndReportsExistingOrDeletedRecordsOnReplay() {
        var deleted = bureau("deleted-bureau", SECOND_ADDRESS, true);
        save(deleted);
        byte[] file = ReferenceTransferFile.write("qsl-bureaus", List.of(
            ReferenceTransferFile.BureauEntry.from(bureau(null, FIRST_ADDRESS, false).getSpec()),
            ReferenceTransferFile.BureauEntry.from(deleted.getSpec())));

        var imported = service.importBureaus(admin, file).block();
        assertThat(imported.added()).isEqualTo(1);
        assertThat(imported.skipped()).containsExactly(new ReferenceDataTransfer.Skipped(2, BUREAU_NAME,
            "相同卡片局已删除，请人工恢复"));
        assertThat(bureauRecords).hasSize(2).containsEntry("deleted-bureau", deleted);
        assertThat(deleted.getSpec().deleted()).isTrue();

        var replay = service.importBureaus(admin, file).block();
        assertThat(replay.added()).isZero();
        assertThat(replay.skipped()).extracting(ReferenceDataTransfer.Skipped::row).containsExactly(1, 2);
        assertThat(events).hasSize(1);
        var exported = ReferenceTransferFile.read(service.exportBureaus(admin).block(), "qsl-bureaus", ReferenceTransferFile.BureauEntry.class);
        assertThat(exported).singleElement().satisfies(entry -> {
            assertThat(entry.addressLine1()).isEqualTo(AREA);
            assertThat(entry.addressLine2()).isEqualTo(FIRST_ADDRESS);
            assertThat(entry.verifiedAt()).isEqualTo(VERIFIED.toString());
        });
    }

    @Test
    void profileExchangeKeepsContactFactsAndResolvesLinksOnDestinationWithoutPassingAccountIdentity() {
        var sourceBureau = save(bureau("old-bureau-id", FIRST_ADDRESS, false));
        var sourceModel = model("old-model-id");
        when(equipment.approved("old-model-id")).thenReturn(Mono.just(sourceModel));
        var source = new SharedProfile();
        source.setMetadata(RequestIdentity.metadata("original-profile"));
        var address = new SharedProfile.Address("old-address-id", "收件人", "中国", AREA, FIRST_ADDRESS,
            "100000", "123456", "parcel@example.test", "投递备注", "档案核实", VERIFIED, false,
            SOURCE_ACCOUNT, VERIFIED, SOURCE_ACCOUNT, VERIFIED);
        var candidate = new SharedProfile.Candidate("old-candidate-id", SharedProfile.Field.RIG, "IC-705",
            sourceModel.getMetadata().getName(), "本人提供", false, SOURCE_ACCOUNT, VERIFIED, SOURCE_ACCOUNT, VERIFIED);
        source.setSpec(new SharedProfile.Spec(SUBJECT, "测试档案", "contact@example.test", false, List.of(candidate),
            List.of(address), address.id(), SOURCE_ACCOUNT, VERIFIED, SOURCE_ACCOUNT, VERIFIED,
            "1234", SharedProfile.ReceivingMethod.BURO, sourceBureau.getMetadata().getName()));
        save(source);

        byte[] file = service.exportProfiles(admin).block();
        assertThat(new String(file, StandardCharsets.UTF_8))
            .doesNotContain("original-profile", "old-bureau-id", "old-model-id", "old-address-id", "old-candidate-id", SOURCE_ACCOUNT);
        bureauRecords.clear();
        profileRecords.clear();
        assertThat(service.importProfiles(admin, file).block().skipped()).singleElement()
            .satisfies(skip -> assertThat(skip.reason()).contains("先导入或核对卡片局名录"));
        assertThat(profileRecords).isEmpty();

        save(bureau("current-bureau-id", FIRST_ADDRESS, false));
        when(equipment.find(EquipmentModel.Category.RIG, "Icom IC-705")).thenReturn(Mono.empty());
        assertThat(service.importProfiles(admin, file).block().skipped()).singleElement()
            .satisfies(skip -> assertThat(skip.reason()).contains("先导入或维护正式型号"));
        assertThat(profileRecords).isEmpty();

        when(equipment.find(EquipmentModel.Category.RIG, "Icom IC-705")).thenReturn(Mono.just(model("current-model-id")));
        assertThat(service.importProfiles(admin, file).block().added()).isEqualTo(1);
        var imported = profileRecords.values().iterator().next().getSpec();
        assertThat(imported.subject()).isEqualTo(SUBJECT);
        assertThat(imported.note()).isEqualTo("测试档案");
        assertThat(imported.phone()).isEqualTo("1234");
        assertThat(imported.email()).isEqualTo("contact@example.test");
        assertThat(imported.receivingMethod()).isEqualTo(SharedProfile.ReceivingMethod.BURO);
        assertThat(imported.receivingBureauId()).isEqualTo("current-bureau-id");
        assertThat(imported.addresses()).singleElement().satisfies(group -> {
            assertThat(group.id()).isEqualTo(imported.defaultAddressId()).isNotEqualTo(address.id());
            assertThat(group.addressLine1()).isEqualTo(AREA);
            assertThat(group.addressLine2()).isEqualTo(FIRST_ADDRESS);
            assertThat(group.verifiedAt()).isEqualTo(VERIFIED);
        });
        assertThat(imported.candidates()).singleElement().satisfies(item -> {
            assertThat(item.modelId()).isEqualTo("current-model-id");
            assertThat(item.value()).isEqualTo("IC-705");
        });
        assertThat(imported.createdBy()).isEqualTo(admin.username());
        assertThat(service.importProfiles(admin, file).block().skipped()).containsExactly(
            new ReferenceDataTransfer.Skipped(1, SUBJECT, "同主体档案已存在"));
        assertThat(events).hasSize(1);
        verifyNoInteractions(claims);
    }

    @Test
    void rejectsUnknownSingleAddressFieldInsteadOfDroppingItOnImport() {
        var file = """
            {"version":1,"kind":"qsl-bureaus","entries":[{"name":"示例卡片局","country":"中国",
              "recipient":"局收件人","address":"旧字段","addressLine2":"新详细地址","enabled":true}]}
            """.getBytes(StandardCharsets.UTF_8);
        assertThatThrownBy(() -> service.importBureaus(admin, file).block())
            .isInstanceOfSatisfying(ResponseStatusException.class, failure ->
                assertThat(failure.getStatusCode().value()).isEqualTo(400));
        assertThat(bureauRecords).isEmpty();
    }

    @Test
    void wrongCatalogTypeAndInvalidUtf8DoNotWriteReferenceData() {
        var bureau = ReferenceTransferFile.BureauEntry.from(bureau(null, FIRST_ADDRESS, false).getSpec());
        byte[] wrongType = ReferenceTransferFile.write("qsl-bureaus", List.of(bureau));
        assertThatThrownBy(() -> service.importProfiles(admin, wrongType).block())
            .isInstanceOfSatisfying(ResponseStatusException.class, failure -> {
                assertThat(failure.getStatusCode().value()).isEqualTo(400);
                assertThat(failure.getReason()).contains("文件类型或版本不匹配");
            });
        assertThatThrownBy(() -> service.importProfiles(admin, new byte[] {(byte) 0xC3, (byte) 0x28}).block())
            .isInstanceOfSatisfying(ResponseStatusException.class, failure -> {
                assertThat(failure.getStatusCode().value()).isEqualTo(400);
                assertThat(failure.getReason()).contains("有效的 UTF-8 JSON");
            });
        assertThat(profileRecords).isEmpty();
        assertThat(events).isEmpty();
    }

    private static Bureau bureau(String id, String address, boolean deleted) {
        var bureau = new Bureau();
        if (id != null) { bureau.setMetadata(RequestIdentity.metadata(id)); }
        bureau.setSpec(new Bureau.Spec(BUREAU_NAME, "中国", "收件人", AREA, address, null, null, null, null,
            null, VERIFIED, true, deleted, SOURCE_ACCOUNT, VERIFIED, SOURCE_ACCOUNT, VERIFIED));
        return bureau;
    }

    private static EquipmentModel model(String id) {
        var model = new EquipmentModel();
        model.setMetadata(RequestIdentity.metadata(id));
        model.setSpec(new EquipmentModel.Spec(EquipmentModel.Category.RIG, "Icom", "IC-705", List.of(), null, null,
            false, EquipmentModel.Review.APPROVED, null, null, SOURCE_ACCOUNT, VERIFIED, SOURCE_ACCOUNT, VERIFIED));
        return model;
    }

    private Bureau save(Bureau value) {
        bureauRecords.put(value.getMetadata().getName(), value);
        return value;
    }

    private SharedProfile save(SharedProfile value) {
        profileRecords.put(value.getMetadata().getName(), value);
        return value;
    }
}
