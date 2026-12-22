package com.bi1kbu.qsl.application;

import com.bi1kbu.qsl.reference.PublicBureauDirectory;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static run.halo.app.extension.index.query.Queries.contains;
import static run.halo.app.extension.index.query.Queries.equal;

import com.bi1kbu.qsl.api.RequestIdentity;
import com.bi1kbu.qsl.audit.AuditEvent;
import com.bi1kbu.qsl.backup.QslMaintenance;
import com.bi1kbu.qsl.reference.Bureau;
import com.bi1kbu.qsl.reference.ReferenceOperations;
import com.bi1kbu.qsl.reference.ReferenceText;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.data.domain.Sort;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import run.halo.app.extension.ListOptions;
import run.halo.app.extension.ListResult;
import run.halo.app.extension.PageRequest;
import run.halo.app.extension.ReactiveExtensionClient;
import tools.jackson.databind.json.JsonMapper;

class PublicBureauDirectoryTest {
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final Sort SORT = Sort.by(Sort.Order.desc("metadata.creationTimestamp"), Sort.Order.asc("metadata.name"));
    private final ReactiveExtensionClient client = mock(ReactiveExtensionClient.class);
    private final QslMaintenance maintenance = new QslMaintenance();
    private final ReferenceOperations operations = new ReferenceOperations(maintenance);
    private final PublicBureauDirectory service = new PublicBureauDirectory(client, operations);
    private final List<Bureau> values = new ArrayList<>();
    private long total = 19;
    private String expectedSearch;

    @BeforeEach
    void setup() {
        operations.indexesReady();
        values.add(bureau("bureau-a", "中国卡片局", "中国", "PRIVATE_SERVICE_AREA"));
        when(client.listBy(eq(Bureau.class), any(ListOptions.class), any(PageRequest.class))).thenAnswer(call -> {
            assertQuery(call.getArgument(1), options().build());
            PageRequest page = call.getArgument(2);
            assertThat(page.getSort()).isEqualTo(SORT);
            return Mono.just(new ListResult<>(page.getPageNumber(), page.getPageSize(), total, List.copyOf(values)));
        });
        when(client.listAll(eq(Bureau.class), any(ListOptions.class), any(Sort.class))).thenAnswer(call -> {
            assertQuery(call.getArgument(1), options().andQuery(contains("search", ReferenceText.key(expectedSearch))).build());
            assertThat((Sort) call.getArgument(2)).isEqualTo(SORT);
            return Flux.fromIterable(values);
        });
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {" ", "\t"})
    void blankSearchUsesNativePaginationAndTheExplicitPublicProjection(String query) {
        var result = service.query(2, 10, query).block();

        assertThat(result.page()).isEqualTo(2);
        assertThat(result.size()).isEqualTo(10);
        assertThat(result.total()).isEqualTo(19);
        assertThat(result.items()).containsExactly(new PublicBureauDirectory.Item("bureau-a", "中国卡片局", "中国",
            "公开收件人", "北京市西城区", "公开中转地址", "100000"));
        String json = JSON.writeValueAsString(result);
        assertThat(JSON.readTree(json).propertyNames()).containsExactlyInAnyOrder("items", "page", "size", "total");
        assertThat(JSON.readTree(json).get("items").get(0).propertyNames())
            .containsExactlyInAnyOrder("id", "name", "country", "recipient", "addressLine1", "addressLine2", "postalCode");
        assertThat(json).doesNotContain("PRIVATE_", "phone", "email", "serviceArea", "instructions", "verifiedAt",
            "createdBy", "metadata", "creationDigest", "pendingAudit");
        verify(client, never()).listAll(eq(Bureau.class), any(ListOptions.class), any(Sort.class));
    }

    @Test
    void searchingOnlyNamesAndCountriesFiltersBeforePaginationAndCountsTheExactMatchingRows() {
        expectedSearch = " China ";
        values.clear();
        values.add(bureau("name-match", "China Bureau", "Other", "PRIVATE_AREA"));
        values.add(bureau("country-match", "National Bureau", "China", "PRIVATE_AREA"));
        values.add(bureau("area-only", "Elsewhere Bureau", "Other", "China"));

        var result = service.query(2, 1, expectedSearch).block();

        assertThat(result.total()).isEqualTo(2);
        assertThat(result.items()).singleElement().extracting(PublicBureauDirectory.Item::id).isEqualTo("country-match");
        var beyondEnd = service.query(3, 1, expectedSearch).block();
        assertThat(beyondEnd.total()).isEqualTo(2);
        assertThat(beyondEnd.items()).isEmpty();
        verify(client, never()).listBy(eq(Bureau.class), any(ListOptions.class), any(PageRequest.class));
    }

    @Test
    void searchNeverUsesAddressOrRecipientAsAnUndeclaredSearchField() {
        expectedSearch = "公开";

        var result = service.query(1, 20, expectedSearch).block();

        assertThat(result.items()).isEmpty();
        assertThat(result.total()).isZero();
    }

    @ParameterizedTest
    @ValueSource(strings = {"disabled", "deleted", "audit"})
    void anInconsistentIndexCannotExposeAnUnavailableFormalBureau(String state) {
        var value = values.getFirst();
        var spec = value.getSpec();
        value.setSpec(new Bureau.Spec(spec.name(), spec.country(), spec.recipient(), spec.addressLine1(), spec.addressLine2(), spec.postalCode(),
            spec.serviceArea(), spec.phone(), spec.email(), spec.instructions(), spec.verifiedAt(),
            !state.equals("disabled"), state.equals("deleted"), spec.createdBy(), spec.createdAt(), spec.updatedBy(), spec.updatedAt()));
        if (state.equals("audit")) {
            value.setPendingAudit(new AuditEvent("PRIVATE_AUDIT", Instant.EPOCH, "PRIVATE_ACTOR", null,
                "Bureau", value.getMetadata().getName(), "UPDATE", List.of()));
        }

        status(503, () -> service.query(1, 20, null).block());
        expectedSearch = "中国";
        status(503, () -> service.query(1, 20, expectedSearch).block());
    }

    @ParameterizedTest
    @CsvSource({"0,20", "1,0", "1,101", "-1,20"})
    void invalidPaginationIsRejectedBeforeQuerying(int page, int size) {
        status(400, () -> service.query(page, size, null).block());
        verifyNoInteractions(client);
    }

    @Test
    void searchLengthIsBoundedAtFiveHundredCharacters() {
        status(400, () -> service.query(1, 20, "a".repeat(501)).block());
        verifyNoInteractions(client);
        expectedSearch = "a".repeat(500);
        assertThat(service.query(1, 100, expectedSearch).block().items()).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void queryErrorsAreNotConvertedToAnEmptyDirectory(boolean search) {
        var failure = new IllegalStateException("PRIVATE_FAILURE");
        if (search) {
            expectedSearch = "中国";
            when(client.listAll(eq(Bureau.class), any(ListOptions.class), any(Sort.class))).thenReturn(Flux.error(failure));
        } else {
            when(client.listBy(eq(Bureau.class), any(ListOptions.class), any(PageRequest.class))).thenReturn(Mono.error(failure));
        }
        assertThatThrownBy(() -> service.query(1, 20, expectedSearch).block()).isSameAs(failure);
    }

    @Test
    void absentPageResultIsAnErrorRatherThanACompletedEmptyResponse() {
        when(client.listBy(eq(Bureau.class), any(ListOptions.class), any(PageRequest.class))).thenReturn(Mono.empty());
        status(503, () -> service.query(1, 20, null).block());
    }

    @Test
    void maintenanceAndUnreadyReferenceIndexesBlockDirectoryReads() {
        operations.indexesStopped();
        status(503, () -> service.query(1, 20, null).block());
        operations.indexesReady();
        maintenance.begin("backup").block();
        try { status(503, () -> service.query(1, 20, null).block()); }
        finally { maintenance.finish("backup"); }
        verifyNoInteractions(client);
    }

    private static Bureau bureau(String id, String name, String country, String area) {
        var value = new Bureau();
        value.setMetadata(RequestIdentity.metadata(id));
        value.setSpec(new Bureau.Spec(name, country, "公开收件人", "北京市西城区", "公开中转地址", "100000", area,
            "PRIVATE_PHONE", "PRIVATE_EMAIL", "PRIVATE_INSTRUCTIONS", Instant.EPOCH, true, false,
            "PRIVATE_CREATOR", Instant.EPOCH, "PRIVATE_UPDATER", Instant.EPOCH));
        value.setCreationDigest("PRIVATE_DIGEST");
        return value;
    }

    private static ListOptions.ListOptionsBuilder options() {
        return ListOptions.builder().andQuery(equal("enabled", "true")).andQuery(equal("deleted", "false"))
            .andQuery(equal("auditPending", "false"));
    }

    private static void assertQuery(ListOptions actual, ListOptions expected) {
        assertThat(actual.getFieldSelector().query()).isEqualTo(expected.getFieldSelector().query());
    }

    private static void status(int code, Runnable action) {
        assertThatThrownBy(action::run).isInstanceOfSatisfying(ResponseStatusException.class,
            error -> assertThat(error.getStatusCode().value()).isEqualTo(code));
    }
}
