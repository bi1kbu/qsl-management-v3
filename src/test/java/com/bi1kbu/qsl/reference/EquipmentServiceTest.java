package com.bi1kbu.qsl.reference;

import static com.bi1kbu.qsl.reference.EquipmentModel.Category.ANTENNA;
import static com.bi1kbu.qsl.reference.EquipmentModel.Category.FEEDLINE;
import static com.bi1kbu.qsl.reference.EquipmentModel.Category.RIG;
import static com.bi1kbu.qsl.reference.EquipmentModel.Review.APPROVED;
import static com.bi1kbu.qsl.reference.EquipmentModel.Review.IGNORED;
import static com.bi1kbu.qsl.reference.EquipmentModel.Review.LINKED;
import static com.bi1kbu.qsl.reference.EquipmentModel.Review.PENDING;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static run.halo.app.extension.index.query.Queries.equal;

import com.bi1kbu.qsl.audit.AuditEvent;
import com.bi1kbu.qsl.audit.AuditWriter;
import com.bi1kbu.qsl.qso.Qso;
import com.bi1kbu.qsl.reference.EquipmentModel.Category;
import com.bi1kbu.qsl.reference.ReferenceModels.ModelInput;
import com.bi1kbu.qsl.security.AccessControl;
import com.bi1kbu.qsl.security.AccessControl.Actor;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.dao.OptimisticLockingFailureException;
import org.springframework.data.domain.Sort;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import run.halo.app.extension.ListOptions;
import run.halo.app.extension.ReactiveExtensionClient;
import run.halo.app.infra.utils.JsonUtils;

class EquipmentServiceTest {
    private static final Instant AT = Instant.parse("2026-10-20T12:34:56Z");
    private final ReactiveExtensionClient client = mock(ReactiveExtensionClient.class);
    private final AccessControl access = mock(AccessControl.class);
    private final AuditWriter writer = mock(AuditWriter.class);
    private final ReferenceOperations operations = new ReferenceOperations(new com.bi1kbu.qsl.backup.QslMaintenance());
    private final ReferenceAudit audit = new ReferenceAudit(client, operations, writer);
    private final EquipmentService service = new EquipmentService(client, operations, audit, access);
    private final Actor alice = new Actor("alice", false, false, true);
    private final Actor bob = new Actor("bob", false, false, true);
    private final Actor admin = new Actor("admin", true, true, true);
    private final Map<String, EquipmentModel> records = new LinkedHashMap<>();
    private final Map<String, AuditEvent> events = new LinkedHashMap<>();

    @BeforeEach
    void storage() {
        operations.indexesReady();
        when(access.actorFor("alice")).thenReturn(Mono.just(alice));
        when(access.actorFor("bob")).thenReturn(Mono.just(bob));
        when(access.requireSuperuser(admin)).thenReturn(Mono.just(admin));
        var icom = new EquipmentBrand();
        icom.setMetadata(com.bi1kbu.qsl.api.RequestIdentity.metadata(EquipmentBrand.id("Icom")));
        icom.setSpec(new EquipmentBrand.Spec("Icom", "艾可慕"));
        when(client.fetch(eq(EquipmentBrand.class), eq(icom.getMetadata().getName()))).thenReturn(Mono.just(icom));
        when(client.fetch(eq(EquipmentModel.class), anyString())).thenAnswer(call ->
            Mono.fromSupplier(() -> copy(records.get(call.getArgument(1)))));
        when(client.create(any(EquipmentModel.class))).thenAnswer(call ->
            Mono.fromSupplier(() -> persist(call.getArgument(0), true)));
        successfulUpdates();
        when(client.listAll(eq(EquipmentModel.class), any(ListOptions.class), any(Sort.class)))
            .thenAnswer(call -> Flux.defer(() -> {
                var query = ((ListOptions) call.getArgument(1)).getFieldSelector().query();
                return Flux.fromStream(records.values().stream().filter(value -> {
                    var s = value.getSpec();
                    var keys = EquipmentService.matchKeys(value).stream();
                    return keys.anyMatch(key -> query.equals(equal("matchKeys", key)))
                        || s.originalName() != null && query.equals(equal("proposalKey",
                            s.category() + ":" + ReferenceText.key(s.originalName())));
                }).map(EquipmentServiceTest::copy));
            }));
        successfulAudit();
    }

    @Test
    void aRegisteredBrandIsSharedAndChineseDisplayDoesNotChangeTheEnglishValue() {
        var unknownBrand = input(RIG, "Yaesu", "FT-991A", List.of());
        when(client.fetch(eq(EquipmentBrand.class), eq(EquipmentBrand.id("Yaesu")))).thenReturn(Mono.empty());
        assertStatus(400, () -> service.create(alice, unknownBrand).block());
        assertStatus(400, () -> service.create(alice, input(RIG, null, "便携机", List.of())).block());

        var first = service.create(alice, new ModelInput(UUID.randomUUID().toString(), null, RIG, "Icom", "IC-705",
            List.of("705"), null, null, "便携型")).block();
        var second = service.create(alice, new ModelInput(UUID.randomUUID().toString(), null, RIG, "Icom", "IC-7300",
            List.of(), null, null)).block();
        assertThat(first.displayName()).isEqualTo("Icom IC-705（艾可慕 便携型）");
        assertThat(first.chineseBrand()).isEqualTo("艾可慕");
        assertThat(second.displayName()).isEqualTo("Icom IC-7300（艾可慕 IC-7300）");
        assertThat(service.find(RIG, "705").block().getSpec().name()).isEqualTo("Icom IC-705");

        var retired = service.state(alice, first.id(), new ReferenceModels.State(first.version(), true)).block();
        assertThat(retired.chineseName()).isEqualTo("便携型");
    }

    @Test
    void catalogExportAndEntryOptionsKeepTheSameIndexedModelsAndBrands() {
        var antenna = service.create(alice, input(ANTENNA, null, "Yagi", List.of("Beam"))).block();
        var radio = service.create(alice, new ModelInput(UUID.randomUUID().toString(), null, RIG, "Icom",
            "IC-705", List.of("Icom 705"), "10", "验证来源", "便携型")).block();
        var legacy = records.get(radio.id());
        var spec = legacy.getSpec();
        assertThat(spec.ratedPower()).isNull();
        assertThat(JsonUtils.objectToJson(spec)).doesNotContain("\"ratedPower\"");
        legacy.setSpec(new EquipmentModel.Spec(spec.category(), spec.brand(), spec.model(), spec.aliases(),
            "10", spec.source(), spec.deleted(), spec.review(), spec.originalName(), spec.linkedModelId(),
            spec.createdBy(), spec.createdAt(), spec.updatedBy(), spec.updatedAt(), spec.chineseName()));
        int limit = EquipmentCatalogFile.MAX_ENTRIES + 1;
        Sort order = Sort.by("metadata.name");
        when(client.listTopNames(eq(EquipmentBrand.class), any(ListOptions.class), eq(order), eq(limit)))
            .thenReturn(Flux.just(EquipmentBrand.id("Icom")));
        when(client.listTopNames(eq(EquipmentModel.class), any(ListOptions.class), eq(order), eq(limit)))
            .thenReturn(Flux.just(radio.id(), antenna.id()));

        byte[] bytes = service.exportCatalog(admin).block();
        assertThat(new String(bytes, StandardCharsets.UTF_8)).doesNotContain("\"ratedPower\"");
        assertThat(JsonUtils.objectToJson(service.get(alice, radio.id()).block())).doesNotContain("\"ratedPower\"");
        var exported = EquipmentCatalogFile.read(bytes);
        assertThat(exported.brands()).containsExactly(new EquipmentCatalogFile.Brand("Icom", "艾可慕"));
        assertThat(exported.models()).containsExactly(
            new EquipmentCatalogFile.Model(RIG, "Icom", "IC-705", "便携型", List.of("Icom 705"), "验证来源"),
            new EquipmentCatalogFile.Model(ANTENNA, null, "Yagi", null, List.of("Beam"), null));
        var options = service.entryOptions(alice).block();
        assertThat(options.brands()).isEqualTo(exported.brands());
        assertThat(options.models()).containsExactly(
            new EquipmentService.EntryModel(RIG, "Icom", "IC-705", "便携型", List.of("Icom 705")),
            new EquipmentService.EntryModel(ANTENNA, null, "Yagi", null, List.of("Beam")));
    }

    @Test
    void aMissingIndexedModelDoesNotReturnAPartialCatalog() {
        when(client.listTopNames(eq(EquipmentBrand.class), any(ListOptions.class), any(Sort.class),
            eq(EquipmentCatalogFile.MAX_ENTRIES + 1))).thenReturn(Flux.empty());
        when(client.listTopNames(eq(EquipmentModel.class), any(ListOptions.class), any(Sort.class),
            eq(EquipmentCatalogFile.MAX_ENTRIES + 1))).thenReturn(Flux.just("unavailable-model"));

        assertStatus(503, () -> service.exportCatalog(admin).block());
        assertStatus(503, () -> service.entryOptions(alice).block());
    }

    @Test
    void catalogImportKeepsExistingModelsAndDoesNotReviveDeletedModelsOnReplay() {
        var yaesu = new EquipmentBrand();
        yaesu.setMetadata(com.bi1kbu.qsl.api.RequestIdentity.metadata(EquipmentBrand.id("YAESU")));
        yaesu.setSpec(new EquipmentBrand.Spec("YAESU", "自定义品牌显示"));
        when(client.fetch(eq(EquipmentBrand.class), eq(yaesu.getMetadata().getName()))).thenReturn(Mono.just(yaesu));
        var custom = service.create(alice, input(RIG, "YAESU", "FT-410", List.of("My FT-410"))).block();

        byte[] file = EquipmentCatalogFile.write(List.of(new EquipmentCatalogFile.Brand("Yaesu", "八重洲")), List.of(
            new EquipmentCatalogFile.Model(RIG, "Yaesu", "FT-410", null, List.of(), null),
            new EquipmentCatalogFile.Model(RIG, "Yaesu", "FT-450D", "短波机", List.of("450D"), "参考目录")));
        var first = service.importCatalog(admin, file).block();

        assertThat(first).isEqualTo(new EquipmentCatalogFile.ImportResult(0, 1, 1, 1));
        assertThat(service.find(RIG, "Yaesu FT-410").block().getMetadata().getName()).isEqualTo(custom.id());
        var model = service.find(RIG, "YAESU FT-450D").block();
        assertThat(model.getSpec().brand()).isEqualTo("YAESU");
        assertThat(model.getSpec().source()).isEqualTo("参考目录");
        assertThat(model.getSpec().chineseName()).isEqualTo("短波机");
        service.state(alice, model.getMetadata().getName(),
            new ReferenceModels.State(model.getMetadata().getVersion(), true)).block();

        var replay = service.importCatalog(admin, file).block();
        assertThat(replay).isEqualTo(new EquipmentCatalogFile.ImportResult(0, 1, 0, 2));
        assertThat(service.find(RIG, "YAESU FT-450D").block().getSpec().deleted()).isTrue();
    }

    @Test
    void catalogImportsUnbrandedAntennasAndSkipsLegacyFeedlineRows() {
        byte[] file = """
            {"version":1,"brands":[],"models":[
              {"category":"FEEDLINE","model":"RG-58"},
              {"category":"ANTENNA","model":"Inverted V Dipole","chineseName":"倒 V 偶极天线",
               "aliases":["倒 V"],"ratedPower":"历史文本"}
            ]}
            """.getBytes(StandardCharsets.UTF_8);

        var result = service.importCatalog(admin, file).block();

        assertThat(result).isEqualTo(new EquipmentCatalogFile.ImportResult(0, 0, 1, 1));
        var antenna = service.find(ANTENNA, "倒 V").block().getSpec();
        assertThat(antenna.brand()).isNull();
        assertThat(antenna.name()).isEqualTo("Inverted V Dipole");
        assertThat(antenna.ratedPower()).isNull();
        assertStatus(400, () -> service.create(alice, input(FEEDLINE, null, "RG-213", List.of())).block());
        assertThat(records).hasSize(1);
    }

    @Test
    void catalogValidatesLaterRowsBeforeSavingEarlierOnes() {
        byte[] file = EquipmentCatalogFile.write(List.of(), List.of(
            new EquipmentCatalogFile.Model(ANTENNA, null, "Wire", null, List.of(), null),
            new EquipmentCatalogFile.Model(RIG, "undeclared", "Test", null, List.of(), null)));
        assertStatus(400, () -> service.importCatalog(admin, file).block());
        assertThat(records).isEmpty();
    }

    @Test
    void formalNamesAndAliasesReserveOneNormalizedIdentityWithinEachCategory() {
        var created = service.create(alice, input(RIG, "Icom", "IC-705",
            List.of("705", " ic-705 ", "IC-705", " I C - 7 0 5 "))).block();
        assertThat(created.aliases()).containsExactly("705", "ic-705");
        assertStatus(409, () -> service.create(bob, input(RIG, null, " iCOM  ic-705 ", List.of())).block());
        assertStatus(409, () -> service.create(bob, input(RIG, null, "other", List.of(" 7 0 5 "))).block());
        var antenna = service.create(bob, input(ANTENNA, null, "705", List.of())).block();
        assertThat(antenna.category()).isEqualTo(ANTENNA);
        assertThat(service.find(RIG, "7 0 5").block().getMetadata().getName()).isEqualTo(created.id());
        assertThat(records).hasSize(2);
    }

    @Test
    void softDeletionKeepsIdentityReservedAndOnlyExplicitRestoreRevivesTheModel() {
        var created = service.create(alice, input(RIG, null, "IC-705", List.of("705"))).block();
        var deleted = service.state(bob, created.id(), new ReferenceModels.State(created.version(), true)).block();
        assertThat(deleted.deleted()).isTrue();
        assertThat(service.find(RIG, "705").block().getSpec().deleted()).isTrue();
        assertStatus(409, () -> service.create(alice, input(RIG, null, "705", List.of())).block());
        var restored = service.state(alice, created.id(), new ReferenceModels.State(deleted.version(), false)).block();
        assertThat(restored.id()).isEqualTo(created.id());
        assertThat(restored.deleted()).isFalse();
        assertThat(records).hasSize(1);
        assertThat(events.values()).extracting(AuditEvent::action).containsExactly("CREATE", "SOFT_DELETE", "RESTORE");
    }

    @Test
    void unknownNamesCreateOnlyOnePendingProposalWithoutInventingBrandOrUsage() {
        var contribution = unknown("自制设备 甲");
        var first = service.propose(contribution, contribution.equipment().getFirst()).block();
        var duplicate = unknown(" 自制设备甲 ");
        var second = service.propose(duplicate, duplicate.equipment().getFirst()).block();
        assertThat(second.getMetadata().getName()).isEqualTo(first.getMetadata().getName());
        assertThat(second.getSpec().review()).isEqualTo(PENDING);
        assertThat(second.getSpec().model()).isEqualTo("自制设备 甲");
        assertThat(second.getSpec().brand()).isNull();
        assertThat(second.getSpec().createdBy()).isEqualTo("alice");
        assertThat(second.getSpec().createdAt()).isEqualTo(AT);
        assertThat(second.getSpec().source()).isEqualTo("日志录入");
        assertThat(service.find(RIG, "自制设备甲").block()).isNull();
        assertThat(records).hasSize(1);
        assertThat(events.values()).singleElement().satisfies(event -> {
            assertThat(event.actor()).isEqualTo("alice");
            assertThat(event.occurredAt()).isEqualTo(AT);
            assertThat(event.action()).isEqualTo("PROPOSE_FROM_QSO");
            assertThat(event.callsignId()).isNull();
        });
        noHistoricalUsageWrites();
    }

    @Test
    void adoptingKeepsProposalIdAndOriginalAliasWithoutRetrofittingFrozenUnknownUsage() {
        var frozen = unknown("小型 自制电台");
        var pending = service.propose(frozen, frozen.equipment().getFirst()).block();
        var adopted = service.adopt(bob, pending.getMetadata().getName(),
            new ModelInput(null, pending.getMetadata().getVersion(), RIG, null, "Portable rig",
                List.of(), "5.000", "人工查验")).block();
        assertThat(adopted.id()).isEqualTo(pending.getMetadata().getName());
        assertThat(adopted.aliases()).containsExactly("小型 自制电台");
        assertThat(adopted.createdBy()).isEqualTo("alice");
        assertThat(adopted.updatedBy()).isEqualTo("bob");
        assertThat(records.get(adopted.id()).getSpec().ratedPower()).isNull();
        assertThat(service.find(RIG, "小型自制电台").block().getMetadata().getName()).isEqualTo(adopted.id());
        assertThat(frozen.equipment().getFirst().modelId()).isNull();
        assertThat(records).hasSize(1);
        noHistoricalUsageWrites();
    }

    @Test
    void adoptionCannotSilentlyChangeTheProposalCategory() {
        var contribution = unknown("未知设备");
        var pending = service.propose(contribution, contribution.equipment().getFirst()).block();
        assertStatus(400, () -> service.adopt(alice, pending.getMetadata().getName(),
            new ModelInput(null, pending.getMetadata().getVersion(), ANTENNA, null,
                "设备甲", List.of(), null, null)).block());
        assertThat(records.get(pending.getMetadata().getName()).getSpec().review()).isEqualTo(PENDING);
    }

    @Test
    void adoptionCountsThePreservedOriginalNameInTheAliasLimit() {
        var contribution = unknown("未知设备");
        var pending = service.propose(contribution, contribution.equipment().getFirst()).block();
        var aliases = java.util.stream.IntStream.range(0, 50).mapToObj(i -> "alias" + i).toList();
        assertStatus(400, () -> service.adopt(alice, pending.getMetadata().getName(),
            new ModelInput(null, pending.getMetadata().getVersion(), RIG, null,
                "Formal model", aliases, null, null)).block());
        assertThat(records.get(pending.getMetadata().getName()).getSpec().review()).isEqualTo(PENDING);
    }

    @Test
    void linkingKeepsProposalAndMakesFutureExactMatchesResolveToTheFormalModel() {
        var formal = service.create(bob, input(RIG, "Icom", "IC-705", List.of())).block();
        var frozen = unknown("我的705");
        var pending = service.propose(frozen, frozen.equipment().getFirst()).block();
        var linked = service.link(bob, pending.getMetadata().getName(),
            new ReferenceModels.Link(pending.getMetadata().getVersion(), formal.id())).block();
        assertThat(linked.status()).isEqualTo(LINKED);
        assertThat(linked.linkedModelId()).isEqualTo(formal.id());
        assertThat(linked.id()).isEqualTo(pending.getMetadata().getName());
        assertThat(service.find(RIG, "我的 705").block().getMetadata().getName()).isEqualTo(formal.id());
        assertThat(frozen.equipment().getFirst().modelId()).isNull();
        assertStatus(409, () -> service.proposalState(alice, linked.id(),
            new ReferenceModels.ProposalState(linked.version(), true)).block());
        noHistoricalUsageWrites();
    }

    @Test
    void linkedOriginalNamesStayReservedIncludingDeletedTargetsAndAllowTheSameTargetAlias() {
        var formal = service.create(alice, input(RIG, "Icom", "IC-705", List.of())).block();
        var contribution = unknown("我的705");
        var pending = service.propose(contribution, contribution.equipment().getFirst()).block();
        service.link(bob, pending.getMetadata().getName(),
            new ReferenceModels.Link(pending.getMetadata().getVersion(), formal.id())).block();
        assertStatus(409, () -> service.create(bob, input(RIG, null, "Third model", List.of("我的 705"))).block());
        assertStatus(409, () -> service.create(bob, input(RIG, null, "Another model", List.of("我的705"))).block());
        var other = service.create(bob, input(RIG, null, "Other formal model", List.of())).block();
        assertStatus(409, () -> service.edit(bob, other.id(), new ModelInput(null, other.version(), RIG,
            null, other.model(), List.of("我的705"), null, null)).block());
        var withAlias = service.edit(alice, formal.id(), new ModelInput(null, formal.version(), RIG,
            formal.brand(), formal.model(), List.of("我的705"), null, null)).block();
        assertThat(withAlias.aliases()).containsExactly("我的705");
        var deleted = service.state(alice, formal.id(), new ReferenceModels.State(withAlias.version(), true)).block();
        assertThat(service.find(RIG, "我的705").block().getSpec().deleted()).isTrue();
        assertStatus(409, () -> service.create(bob, input(RIG, null, "Third model", List.of("我的705"))).block());
        assertThat(service.get(alice, formal.id()).block()).isEqualTo(deleted);
    }

    @Test
    void linkingCannotOverrideAFormalNameEstablishedAfterTheProposalWasCreated() {
        var contribution = unknown("705");
        var pending = service.propose(contribution, contribution.equipment().getFirst()).block();
        var current = service.create(alice, input(RIG, null, "705", List.of())).block();
        var other = service.create(alice, input(RIG, null, "Other model", List.of())).block();
        assertStatus(409, () -> service.link(bob, pending.getMetadata().getName(),
            new ReferenceModels.Link(pending.getMetadata().getVersion(), other.id())).block());
        assertThat(records.get(pending.getMetadata().getName()).getSpec().review()).isEqualTo(PENDING);
        var linked = service.link(bob, pending.getMetadata().getName(),
            new ReferenceModels.Link(pending.getMetadata().getVersion(), current.id())).block();
        assertThat(linked.linkedModelId()).isEqualTo(current.id());
        assertThat(service.find(RIG, "705").block().getMetadata().getName()).isEqualTo(current.id());
    }

    @Test
    void linkingRejectsWrongCategoryAndDeletedTargets() {
        var antenna = service.create(alice, input(ANTENNA, null, "Antenna A", List.of())).block();
        var rig = service.create(alice, input(RIG, null, "Radio A", List.of())).block();
        var deleted = service.state(alice, rig.id(), new ReferenceModels.State(rig.version(), true)).block();
        var frozen = unknown("未知电台");
        var pending = service.propose(frozen, frozen.equipment().getFirst()).block();
        for (String target : List.of(antenna.id(), deleted.id())) {
            assertStatus(400, () -> service.link(alice, pending.getMetadata().getName(),
                new ReferenceModels.Link(pending.getMetadata().getVersion(), target)).block());
        }
        assertThat(records.get(pending.getMetadata().getName()).getSpec().review()).isEqualTo(PENDING);
    }

    @Test
    void repeatingAnIgnoredUnknownDoesNotAutomaticallyRestoreIt() {
        var frozen = unknown("未知型号");
        var pending = service.propose(frozen, frozen.equipment().getFirst()).block();
        var ignored = service.proposalState(alice, pending.getMetadata().getName(),
            new ReferenceModels.ProposalState(pending.getMetadata().getVersion(), true)).block();
        var again = service.propose(frozen, frozen.equipment().getFirst()).block();
        assertThat(again.getSpec().review()).isEqualTo(IGNORED);
        assertThat(again.getMetadata().getVersion()).isEqualTo(ignored.version());
        assertStatus(409, () -> service.adopt(alice, ignored.id(),
            new ModelInput(null, ignored.version(), RIG, null, "Model A", List.of(), null, null)).block());
        var restored = service.proposalState(bob, ignored.id(),
            new ReferenceModels.ProposalState(ignored.version(), false)).block();
        assertThat(restored.status()).isEqualTo(PENDING);
        assertThat(service.proposalState(bob, restored.id(),
            new ReferenceModels.ProposalState(restored.version(), false)).block()).isEqualTo(restored);
        assertThat(records).hasSize(1);
    }

    @Test
    void anyCurrentOperatorCanEditButAStaleActorCannotBypassRoleRevocation() {
        var created = service.create(alice, input(RIG, null, "Model A", List.of())).block();
        var edited = service.edit(bob, created.id(),
            new ModelInput(null, created.version(), RIG, null, "Model B", List.of(), null, null)).block();
        assertThat(edited.createdBy()).isEqualTo("alice");
        assertThat(edited.updatedBy()).isEqualTo("bob");
        when(access.actorFor("alice")).thenReturn(Mono.just(new Actor("alice", false, false, false)));
        assertStatus(403, () -> service.get(alice, created.id()).block());
        assertStatus(403, () -> service.list(alice, null, null, false, 1, 20, null).block());
        assertStatus(403, () -> service.create(alice, input(RIG, null, "其他", List.of())).block());
        assertStatus(403, () -> service.state(alice, created.id(), new ReferenceModels.State(edited.version(), true)).block());
    }

    @ParameterizedTest
    @ValueSource(longs = {-1L, 0L, 99L})
    void staleOrInvalidVersionsCannotChangeSharedData(long supplied) {
        var created = service.create(alice, input(RIG, null, "Model A", List.of())).block();
        assertStatus(supplied < 0 ? 400 : 409, () -> service.state(alice, created.id(),
            new ReferenceModels.State(supplied, true)).block());
        assertThat(records.get(created.id()).getSpec().deleted()).isFalse();
    }

    @Test
    void nullVersionAndCategoryChangesAreRejected() {
        var created = service.create(alice, input(RIG, null, "Model A", List.of())).block();
        assertStatus(400, () -> service.state(alice, created.id(), new ReferenceModels.State(null, true)).block());
        assertStatus(400, () -> service.edit(alice, created.id(),
            new ModelInput(null, created.version(), ANTENNA, null, "Model A", List.of(), null, null)).block());
    }

    @Test
    void createReplayReturnsCurrentEditedValueAndRejectsDifferentOriginalContents() {
        var request = input(RIG, null, "Model A", List.of());
        var original = service.create(alice, request).block();
        var changed = service.edit(bob, original.id(), new ModelInput(null, original.version(), RIG,
            null, "Model B", List.of(), null, null)).block();
        assertThat(service.create(alice, request).block()).isEqualTo(changed);
        assertStatus(409, () -> service.create(alice, new ModelInput(request.requestId(), null, RIG,
            null, "Model B", List.of(), null, null)).block());
        assertThat(events).hasSize(2);
    }

    @Test
    void failedAuditLeavesDurablePendingStateBlocksEditingAndCanBeExplicitlyRecovered() {
        when(writer.append(any(AuditEvent.class))).thenReturn(Mono.error(new IllegalStateException("audit unavailable")));
        var request = input(RIG, null, "Model A", List.of());
        assertStatus(503, () -> service.create(alice, request).block());
        var saved = records.values().iterator().next();
        assertThat(saved.getPendingAudit()).isNotNull();
        var id = saved.getMetadata().getName();
        var view = service.get(bob, id).block();
        assertThat(view.auditPending()).isTrue();
        assertStatus(409, () -> service.state(bob, id, new ReferenceModels.State(view.version(), true)).block());
        successfulAudit();
        var recovered = service.retryAudit(bob, id).block();
        assertThat(recovered.auditPending()).isFalse();
        assertThat(service.create(alice, request).block()).isEqualTo(recovered);
        assertThat(events.values()).singleElement().satisfies(event -> assertThat(event.actor()).isEqualTo("alice"));
    }

    @Test
    void failedAuditAcknowledgementKeepsPendingEventUntilIndexRecoveryAndRetry() {
        when(client.update(any(EquipmentModel.class))).thenReturn(Mono.error(new IllegalStateException("write unavailable")));
        assertStatus(503, () -> service.create(alice, input(RIG, null, "Model A", List.of())).block());
        var saved = records.values().iterator().next();
        assertThat(saved.getPendingAudit()).isNotNull();
        assertThat(events).hasSize(1);
        successfulUpdates();
        operations.indexesReady();
        var recovered = service.retryAudit(bob, saved.getMetadata().getName()).block();
        assertThat(recovered.auditPending()).isFalse();
        assertThat(events).hasSize(1);
    }

    @Test
    void pendingProposalAuditBlocksReviewUntilTheOriginalActorEventIsRecovered() {
        when(writer.append(any(AuditEvent.class))).thenReturn(Mono.error(new IllegalStateException("audit unavailable")));
        var contribution = unknown("未知设备");
        assertStatus(503, () -> service.propose(contribution, contribution.equipment().getFirst()).block());
        var pending = records.values().iterator().next();
        assertStatus(409, () -> service.proposalState(bob, pending.getMetadata().getName(),
            new ReferenceModels.ProposalState(pending.getMetadata().getVersion(), true)).block());
        successfulAudit();
        var recovered = service.retryProposalAudit(bob, pending.getMetadata().getName()).block();
        assertThat(recovered.auditPending()).isFalse();
        assertThat(recovered.status()).isEqualTo(PENDING);
        assertThat(events.values()).singleElement().satisfies(event -> {
            assertThat(event.actor()).isEqualTo("alice");
            assertThat(event.occurredAt()).isEqualTo(AT);
        });
    }

    @Test
    void queryFailuresRemainVisibleInsteadOfCreatingDuplicateModels() {
        when(client.listAll(eq(EquipmentModel.class), any(ListOptions.class), any(Sort.class)))
            .thenReturn(Flux.error(new IllegalStateException("query unavailable")));
        assertThatThrownBy(() -> service.create(alice, input(RIG, null, "Model A", List.of())).block())
            .isInstanceOf(IllegalStateException.class).hasMessageContaining("query unavailable");
        assertThat(records).isEmpty();
    }

    private void noHistoricalUsageWrites() {
        verify(client, never()).create(any(SharedProfile.class));
        verify(client, never()).update(any(SharedProfile.class));
        verify(client, never()).update(any(Qso.class));
    }

    private void successfulUpdates() {
        when(client.update(any(EquipmentModel.class))).thenAnswer(call ->
            Mono.fromSupplier(() -> persist(call.getArgument(0), false)));
    }

    private void successfulAudit() {
        when(writer.append(any(AuditEvent.class))).thenAnswer(call -> Mono.fromRunnable(() -> {
            var event = (AuditEvent) call.getArgument(0);
            events.putIfAbsent(event.id(), event);
        }));
    }

    private EquipmentModel persist(EquipmentModel source, boolean create) {
        var value = copy(source);
        var previous = records.get(value.getMetadata().getName());
        if (create) {
            if (previous != null) { throw new AssertionError("unexpected duplicate create"); }
            value.getMetadata().setVersion(1L);
        } else {
            if (previous == null || !previous.getMetadata().getVersion().equals(value.getMetadata().getVersion())) {
                throw new OptimisticLockingFailureException("stale storage version");
            }
            value.getMetadata().setVersion(previous.getMetadata().getVersion() + 1);
        }
        records.put(value.getMetadata().getName(), copy(value));
        return copy(value);
    }

    private static EquipmentModel copy(EquipmentModel value) {
        return value == null ? null : JsonUtils.jsonToObject(JsonUtils.objectToJson(value), EquipmentModel.class);
    }

    private static ModelInput input(Category category, String brand, String model, List<String> aliases) {
        return new ModelInput(UUID.randomUUID().toString(), null, category, brand, model, aliases, null, null);
    }

    private static ReferenceContribution unknown(String value) {
        return new ReferenceContribution(UUID.randomUUID().toString(), "BG4ABC", "alice", AT,
            List.of(new ReferenceContribution.Equipment(RIG, value, null, true, false)), Map.of());
    }

    private static void assertStatus(int status, Runnable action) {
        assertThatThrownBy(action::run).isInstanceOfSatisfying(ResponseStatusException.class,
            error -> assertThat(error.getStatusCode().value()).isEqualTo(status));
    }
}
