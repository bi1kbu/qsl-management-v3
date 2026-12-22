package com.bi1kbu.qsl.reference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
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
import com.bi1kbu.qsl.printing.PrintAccess;
import com.bi1kbu.qsl.security.AccessControl;
import com.bi1kbu.qsl.security.AccessControl.Actor;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.data.domain.Sort;
import org.springframework.test.web.reactive.server.WebTestClient;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import run.halo.app.extension.ListOptions;
import run.halo.app.extension.ListResult;
import run.halo.app.extension.PageRequest;
import run.halo.app.extension.ReactiveExtensionClient;

class PrintDirectoryEndpointTest {
    private final Actor actor = new Actor("operator", false, false, true, true);
    private final AccessControl roles = mock(AccessControl.class);
    private final ReactiveExtensionClient client = mock(ReactiveExtensionClient.class);
    private final AuditWriter audit = mock(AuditWriter.class);
    private final List<AuditEvent> reads = new ArrayList<>();
    private WebTestClient http;

    @BeforeEach
    void setup() {
        var access = new PrintAccess(roles);
        when(roles.currentActor()).thenReturn(Mono.just(actor));
        when(roles.actorFor(actor.username())).thenReturn(Mono.just(actor));
        when(audit.append(any())).thenAnswer(call -> Mono.fromRunnable(() -> reads.add(call.getArgument(0))));
        var operations = new ReferenceOperations(new QslMaintenance());
        operations.indexesReady();
        var bureaus = new BureauService(client, operations, new ReferenceAudit(client, operations, audit), roles);
        var service = new PrintDirectoryService(client, operations, roles, bureaus, audit);
        http = WebTestClient.bindToRouterFunction(new PrintDirectoryEndpoint(access, service).endpoint()).build();
    }

    @Test
    void pagesPostalGroupsAcrossProfilesWithoutSearchingPrivateProfileNotesOrEmail() {
        var options = ListOptions.builder().andQuery(equal("deleted", "false"))
            .andQuery(contains("subject", "BI1ABC")).build();
        when(client.listAll(eq(SharedProfile.class), eq(options), any(Sort.class)))
            .thenReturn(Flux.just(profile("first", "BI1ABC", false), profile("second", "BI1ABCD", false)));

        http.get().uri("/print-addresses?keyword=bi1abc/MM&page=2&size=1").exchange().expectStatus().isOk()
            .expectHeader().valueEquals("Cache-Control", "no-store").expectBody()
            .jsonPath("total").isEqualTo(4).jsonPath("items.length()").isEqualTo(1)
            .jsonPath("items[0].addressId").isEqualTo("home").jsonPath("items[0].defaultAddress").isEqualTo(true)
            .jsonPath("items[0].addressLine1").doesNotHaveJsonPath()
            .jsonPath("items[0].addressLine2").doesNotHaveJsonPath()
            .jsonPath("items[0].address").doesNotHaveJsonPath().jsonPath("items[0].phone").doesNotExist()
            .jsonPath("items[0].email").doesNotExist();
        http.get().uri("/print-addresses?keyword=BI1ABC&page=3&size=1").exchange().expectStatus().isOk()
            .expectBody().jsonPath("items[0].profileId").isEqualTo("second");
        assertThat(reads).isEmpty();
    }

    @Test
    void selectedAddressKeepsItsOwnPhonePostalCodeAndUnknownsAndAuditsOnlyIdentifiers() {
        when(client.fetch(SharedProfile.class, "p")).thenReturn(Mono.just(profile("p", false)));
        http.get().uri("/print-addresses/home?profileId=p").exchange().expectStatus().isOk()
            .expectHeader().valueEquals("Cache-Control", "no-store")
            .expectBody().jsonPath("version").isEqualTo(3).jsonPath("recipient").isEqualTo("收件人")
            .jsonPath("country").isEqualTo("中国").jsonPath("addressLine1").isEqualTo("北京市海淀区")
            .jsonPath("addressLine2").isEqualTo("测试街道  二层").jsonPath("phone").isEqualTo("01234")
            .jsonPath("address").doesNotHaveJsonPath()
            .jsonPath("postalCode").isEqualTo("010000").jsonPath("email").doesNotExist()
            .jsonPath("instructions").doesNotExist().jsonPath("note").doesNotExist()
            .jsonPath("addresses").doesNotExist().jsonPath("createdBy").doesNotExist();
        http.get().uri("/print-addresses/old?profileId=p").exchange().expectStatus().isOk()
            .expectBody().jsonPath("recipient").isEmpty().jsonPath("phone").isEmpty()
            .jsonPath("addressLine1").hasJsonPath().jsonPath("addressLine1").isEmpty()
            .jsonPath("addressLine2").isEqualTo("旧址");
        assertThat(reads).hasSize(2).allSatisfy(event -> {
            assertThat(event.actor()).isEqualTo("operator");
            assertThat(event.callsignId()).isNull();
            assertThat(event.resource()).isEqualTo("SharedProfile");
            assertThat(event.objectId()).isEqualTo("p");
            assertThat(event.action()).isEqualTo("READ_CONTACT");
        });
        assertThat(reads.getFirst().changes()).containsExactly(new AuditEvent.Change("addressId", null, "home"));
    }

    @Test
    void rejectsUnavailableProfileOrAddressEvenWithKnownIdentifiers() {
        when(client.fetch(SharedProfile.class, "p")).thenReturn(Mono.just(profile("p", false)));
        when(client.fetch(SharedProfile.class, "deleted")).thenReturn(Mono.just(profile("deleted", true)));
        var pending = profile("pending", false);
        pending.setPendingAudit(pendingEvent());
        when(client.fetch(SharedProfile.class, "pending")).thenReturn(Mono.just(pending));
        for (String target : List.of("missing?profileId=p", "removed?profileId=p", "emailOnly?profileId=p",
            "home?profileId=deleted", "home?profileId=pending")) {
            http.get().uri("/print-addresses/" + target).exchange().expectStatus().isNotFound();
        }
        assertThat(reads).isEmpty();
    }

    @Test
    void limitsBureauListAndDetailToThePrintingFields() {
        var value = bureau(true, false);
        when(client.listBy(eq(Bureau.class), any(ListOptions.class), any(PageRequest.class)))
            .thenReturn(Mono.just(new ListResult<>(1, 20, 1, List.of(value))));
        when(client.fetch(Bureau.class, "b")).thenReturn(Mono.just(value));
        http.get().uri("/print-bureaus").exchange().expectStatus().isOk().expectBody()
            .jsonPath("items[0].bureauId").isEqualTo("b").jsonPath("items[0].name").isEqualTo("卡片局")
            .jsonPath("items[0].addressLine1").doesNotHaveJsonPath()
            .jsonPath("items[0].addressLine2").doesNotHaveJsonPath()
            .jsonPath("items[0].phone").doesNotExist().jsonPath("items[0].address").doesNotHaveJsonPath();
        http.get().uri("/print-bureaus/b").exchange().expectStatus().isOk()
            .expectHeader().valueEquals("Cache-Control", "no-store").expectBody()
            .jsonPath("country").isEmpty().jsonPath("phone").isEqualTo("05678")
            .jsonPath("addressLine1").isEqualTo("北京市朝阳区").jsonPath("addressLine2").isEqualTo("转寄地址")
            .jsonPath("address").doesNotHaveJsonPath().jsonPath("email").doesNotExist()
            .jsonPath("instructions").doesNotExist().jsonPath("canManage").doesNotExist();
        assertThat(reads).singleElement().satisfies(event -> {
            assertThat(event.resource()).isEqualTo("Bureau");
            assertThat(event.action()).isEqualTo("READ_CONTACT");
            assertThat(event.objectId()).isEqualTo("b");
            assertThat(event.changes()).isEmpty();
        });
    }

    @Test
    void missingBureauQueryResultIsNotReportedAsAnEmptyDirectory() {
        when(client.listBy(eq(Bureau.class), any(ListOptions.class), any(PageRequest.class)))
            .thenReturn(Mono.empty());
        http.get().uri("/print-bureaus").exchange().expectStatus().isEqualTo(503);
    }

    @Test
    void disabledDeletedAndPendingBureausAreNotAvailableById() {
        var pending = bureau(true, false);
        pending.setPendingAudit(pendingEvent());
        for (var value : List.of(bureau(false, false), bureau(true, true), pending)) {
            when(client.fetch(Bureau.class, "b")).thenReturn(Mono.just(value));
            http.get().uri("/print-bureaus/b").exchange().expectStatus().isNotFound();
        }
        assertThat(reads).isEmpty();
    }

    @Test
    void failedAuditDoesNotReturnContacts() {
        when(client.fetch(SharedProfile.class, "p")).thenReturn(Mono.just(profile("p", false)));
        when(client.fetch(Bureau.class, "b")).thenReturn(Mono.just(bureau(true, false)));
        when(audit.append(any())).thenReturn(Mono.error(new IllegalStateException("offline")));
        for (String path : List.of("/print-addresses/home?profileId=p", "/print-bureaus/b")) {
            http.get().uri(path).exchange().expectStatus().isEqualTo(503)
                .expectBody().jsonPath("addressLine1").doesNotHaveJsonPath()
                .jsonPath("addressLine2").doesNotHaveJsonPath().jsonPath("phone").doesNotExist();
        }
    }

    @Test
    void operatorWithoutPrintingPermissionCannotReadAddresses() {
        when(roles.currentActor()).thenReturn(Mono.just(new Actor("operator", false, false, true, false)));
        for (String path : List.of("/print-addresses/home?profileId=p", "/print-bureaus/b")) {
            http.get().uri(path).exchange().expectStatus().isForbidden()
                .expectBody().jsonPath("addressLine1").doesNotHaveJsonPath()
                .jsonPath("addressLine2").doesNotHaveJsonPath();
        }
        verifyNoInteractions(client, audit);
    }

    @Test
    void anOldActorCannotReadAfterOperatorRevocation() {
        when(roles.actorFor(actor.username())).thenReturn(Mono.just(new Actor("operator", false, false, false)));
        for (String path : List.of("/print-addresses", "/print-addresses/home?profileId=p", "/print-bureaus",
            "/print-bureaus/b")) {
            http.get().uri(path).exchange().expectStatus().isForbidden();
        }
        verifyNoInteractions(client);
    }

    @ParameterizedTest
    @ValueSource(strings = {"/print-addresses/home", "/print-addresses/home?profileId=a&profileId=b",
        "/print-addresses?keyword=EA8/BI1ABC/P",
        "/print-addresses?size=101", "/print-bureaus?page=0"})
    void rejectsInvalidDirectoryRequestsBeforeStorage(String path) {
        http.get().uri(path).exchange().expectStatus().isBadRequest();
        verifyNoInteractions(client);
    }

    private static SharedProfile profile(String id, boolean deleted) {
        return profile(id, "BI1ABC", deleted);
    }

    private static SharedProfile profile(String id, String subject, boolean deleted) {
        var value = new SharedProfile();
        value.setMetadata(RequestIdentity.metadata(id));
        value.getMetadata().setVersion(3L);
        var addresses = List.of(address("removed", "已删除", null, "已删除", null, true),
            address("old", null, null, "旧址", null, false),
            address("emailOnly", "无地址", null, null, null, false),
            address("home", "收件人", "北京市海淀区", "测试街道  二层", "01234", false));
        value.setSpec(new SharedProfile.Spec(subject, "内部备注", "hidden@example.test", deleted, List.of(),
            addresses, "home", "creator", null, null, null, "其他号码", null, null));
        return value;
    }

    private static SharedProfile.Address address(String id, String recipient, String line1, String line2,
                                                 String phone, boolean deleted) {
        return new SharedProfile.Address(id, recipient, "中国", line1, line2, "010000", phone, "private@example.test",
            "寄送说明", "资料来源", null, deleted, "creator", null, null, null);
    }

    private static Bureau bureau(boolean enabled, boolean deleted) {
        var value = new Bureau();
        value.setMetadata(RequestIdentity.metadata("b"));
        value.getMetadata().setVersion(4L);
        value.setSpec(new Bureau.Spec("卡片局", null, "局收件人", "北京市朝阳区", "转寄地址", "000012", "内部服务范围",
            "05678", "private@example.test", "内部说明", null, enabled, deleted, "creator", null, null, null));
        return value;
    }

    private static AuditEvent pendingEvent() {
        return new AuditEvent("id", Instant.EPOCH, "creator", null, "pending", "id", "CREATE", List.of());
    }
}
