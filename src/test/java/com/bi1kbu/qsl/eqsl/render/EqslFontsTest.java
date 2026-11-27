package com.bi1kbu.qsl.eqsl.render;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.bi1kbu.qsl.audit.AuditEvent;
import com.bi1kbu.qsl.audit.AuditWriter;
import com.bi1kbu.qsl.backup.QslMaintenance;
import com.bi1kbu.qsl.eqsl.EqslOperations;
import com.bi1kbu.qsl.security.AccessControl;
import com.bi1kbu.qsl.security.AccessControl.Actor;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import run.halo.app.extension.ReactiveExtensionClient;

class EqslFontsTest {
    @TempDir Path directory;
    private final Map<String, EqslFont> stored = new LinkedHashMap<>();
    private final Actor admin = new Actor("admin", true, true, true);
    private final Actor operator = new Actor("operator", false, false, true);
    private EqslFonts fonts;

    @BeforeEach
    void setup() {
        var client = mock(ReactiveExtensionClient.class);
        var access = mock(AccessControl.class);
        var audit = mock(AuditWriter.class);
        var operations = new EqslOperations(new QslMaintenance());
        operations.indexesReady();
        var files = new EqslFontFiles(new MockEnvironment().withProperty("halo.work-dir", directory.toString()));
        fonts = new EqslFonts(client, files, access, operations, audit);
        when(access.actorFor(admin.username())).thenReturn(Mono.just(admin));
        when(access.actorFor(operator.username())).thenReturn(Mono.just(operator));
        when(client.listAll(eq(EqslFont.class), any(), any())).thenAnswer(call -> Flux.fromIterable(stored.values()));
        when(client.fetch(eq(EqslFont.class), any())).thenAnswer(call -> Mono.justOrEmpty(stored.get(call.getArgument(1))));
        when(client.create(any(EqslFont.class))).thenAnswer(call -> {
            EqslFont font = call.getArgument(0);
            stored.put(font.getMetadata().getName(), font);
            return Mono.just(font);
        });
        when(client.update(any(EqslFont.class))).thenAnswer(call -> Mono.just(call.getArgument(0)));
        when(audit.append(any(AuditEvent.class))).thenReturn(Mono.empty());
    }

    @Test
    void uploadedFontsFollowTheDefaultAndDisablePreservesRendering() throws Exception {
        assertThat(fonts.list(admin).block()).extracting(EqslFonts.View::id).containsExactly(EqslFonts.DEFAULT_ID);
        var uploaded = fonts.upload(admin, Mono.just(EqslTestFonts.BYTES)).block();
        assertThat(uploaded.id()).isEqualTo(EqslTestFonts.ID);
        assertThat(uploaded.auditPending()).isFalse();
        assertThat(fonts.options().block()).extracting(EqslFonts.Option::id)
            .containsExactly(EqslFonts.DEFAULT_ID, uploaded.id());
        assertThat(fonts.upload(admin, Mono.just(EqslTestFonts.BYTES)).block()).isEqualTo(uploaded);
        fonts.requireSelectable(Set.of(uploaded.id())).block();
        var disabled = fonts.disable(admin, uploaded.id()).block();
        assertThat(disabled.enabled()).isFalse();
        assertThat(fonts.upload(admin, Mono.just(EqslTestFonts.BYTES)).block()).isEqualTo(disabled);
        assertThat(fonts.options().block()).extracting(EqslFonts.Option::id).containsExactly(EqslFonts.DEFAULT_ID);
        status(409, () -> fonts.requireSelectable(Set.of(uploaded.id())).block());
        assertThat(fonts.load(Set.of(uploaded.id())).block().get(uploaded.id()).canDisplay('联')).isTrue();

        Path saved = directory.resolve("qsl/eqsl-fonts").resolve(uploaded.id());
        assertThat(Files.readAllBytes(saved)).isEqualTo(EqslTestFonts.BYTES);
        byte[] changed = EqslTestFonts.BYTES.clone();
        changed[changed.length - 1] ^= 1;
        Files.write(saved, changed);
        status(409, () -> fonts.load(Set.of(uploaded.id())).block());
    }

    @Test
    void defaultFontNeedsNoUploadAndIdenticalUploadsReuseIt() throws Exception {
        var defaultView = fonts.list(admin).block().getFirst();
        assertThat(defaultView.builtIn()).isTrue();
        fonts.requireSelectable(Set.of(EqslFonts.DEFAULT_ID)).block();
        var physical = fonts.load(Set.of(EqslFonts.DEFAULT_ID)).block().get(EqslFonts.DEFAULT_ID);
        assertThat(physical.canDisplayUpTo("通联 QSL 73")).isEqualTo(-1);
        try (var original = EqslFonts.class.getResourceAsStream("/eqsl/fonts/NotoSansMonoCJKsc-Regular.otf")) {
            byte[] bytes = original.readAllBytes();
            assertThat(defaultView.size()).isEqualTo(bytes.length);
            assertThat(fonts.upload(admin, Mono.just(bytes)).block()).isEqualTo(defaultView);
        }
        assertThat(stored).isEmpty();
        status(409, () -> fonts.disable(admin, EqslFonts.DEFAULT_ID).block());
    }

    @Test
    void rejectsNonAdminBeforeReadingUploadAndRejectsMalformedFont() {
        status(403, () -> fonts.list(operator).block());
        status(403, () -> fonts.upload(operator, Mono.fromCallable(() -> {
            throw new AssertionError("body was read before authorization");
        })).block());
        status(403, () -> fonts.disable(operator, EqslTestFonts.ID).block());
        status(400, () -> fonts.upload(admin, Mono.just(new byte[30])).block());
        assertThat(stored).isEmpty();
    }

    private static void status(int expected, org.assertj.core.api.ThrowableAssert.ThrowingCallable action) {
        assertThatThrownBy(action).isInstanceOfSatisfying(ResponseStatusException.class,
            error -> assertThat(error.getStatusCode().value()).isEqualTo(expected));
    }
}
