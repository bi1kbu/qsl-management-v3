package com.bi1kbu.qsl.reference;

import com.bi1kbu.qsl.api.InputText;
import com.bi1kbu.qsl.api.RequestIdentity;
import com.bi1kbu.qsl.audit.AuditEvent;
import com.bi1kbu.qsl.audit.AuditWriter;
import com.bi1kbu.qsl.security.AccessControl;
import com.bi1kbu.qsl.security.SelfProfileAccounts;
import com.bi1kbu.qsl.security.SelfProfileAccounts.Account;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Mono;
import run.halo.app.extension.ReactiveExtensionClient;

@Component
public class SelfProfileSettingsService {
    private final ReactiveExtensionClient client;
    private final ReferenceOperations operations;
    private final SelfProfileAccounts accounts;
    private final AccessControl access;
    private final AuditWriter audit;
    public SelfProfileSettingsService(ReactiveExtensionClient client, ReferenceOperations operations,
                                      SelfProfileAccounts accounts, AccessControl access, AuditWriter audit) {
        this.client = client; this.operations = operations; this.accounts = accounts; this.access = access; this.audit = audit;
    }
    public Mono<SelfProfileModels.PublicSettings> publicSettings(Account account) {
        return operations.run(() -> accounts.require(account).then(publicWithinGate()));
    }
    Mono<SelfProfileModels.PublicSettings> publicWithinGate() {
        return client.fetch(SelfProfileSettings.class, SelfProfileSettings.NAME)
            .map(value -> new SelfProfileModels.PublicSettings(value.getSpec().reviewEmail(), value.getSpec().reviewEmail() != null))
            .defaultIfEmpty(new SelfProfileModels.PublicSettings(null, false));
    }
    Mono<String> requireReviewEmailWithinGate() {
        return publicWithinGate().flatMap(value -> value.configured() ? Mono.just(value.reviewEmail())
            : Mono.error(new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "站点尚未设置认领审核邮箱，请联系管理员")));
    }
    public Mono<SelfProfileModels.Settings> get(Account account) {
        return operations.run(() -> superuser(account).then(client.fetch(SelfProfileSettings.class, SelfProfileSettings.NAME))
            .map(SelfProfileSettingsService::view).defaultIfEmpty(new SelfProfileModels.Settings(0L, null, false)));
    }
    public Mono<SelfProfileModels.Settings> update(Account account, SelfProfileModels.SettingsInput input) {
        return operations.run(() -> superuser(account).then(Mono.defer(() -> {
            if (input == null || input.version() == null || input.version() < 0) { throw InputText.invalid("须提供当前设置版本"); }
            String email = ReferenceText.email(InputText.required(input.reviewEmail(), "审核邮箱", 320));
            return client.fetch(SelfProfileSettings.class, SelfProfileSettings.NAME).flatMap(value -> {
                ReferenceAudit.editable(input.version(), value.getMetadata().getVersion(), value.getPendingAudit());
                if (Objects.equals(email, value.getSpec().reviewEmail())) { return Mono.just(value); }
                String before = value.getSpec().reviewEmail(); value.setSpec(new SelfProfileSettings.Spec(email, account.username(), Instant.now()));
                value.setPendingAudit(event(account, before, email)); return operations.write(client.update(value)).flatMap(this::finish);
            }).switchIfEmpty(Mono.defer(() -> {
                if (input.version() != 0L) { throw ReferenceAudit.conflict("设置已改变，请重新读取"); }
                var value = new SelfProfileSettings(); value.setMetadata(RequestIdentity.metadata(SelfProfileSettings.NAME));
                value.setSpec(new SelfProfileSettings.Spec(email, account.username(), Instant.now())); value.setPendingAudit(event(account, null, email));
                return operations.write(client.create(value)).flatMap(this::finish);
            }));
        })).map(SelfProfileSettingsService::view));
    }
    public Mono<SelfProfileModels.Settings> retryAudit(Account account) {
        return operations.run(() -> superuser(account).then(client.fetch(SelfProfileSettings.class, SelfProfileSettings.NAME))
            .switchIfEmpty(Mono.error(new ResponseStatusException(HttpStatus.NOT_FOUND, "尚无认领设置"))).flatMap(this::finish).map(SelfProfileSettingsService::view));
    }
    private Mono<Void> superuser(Account account) {
        return accounts.require(account).then(access.actorFor(account.username())).flatMap(actor -> actor.superuser() ? Mono.empty()
            : Mono.error(new ResponseStatusException(HttpStatus.FORBIDDEN, "只有超级管理员可以维护审核邮箱")));
    }
    private Mono<SelfProfileSettings> finish(SelfProfileSettings value) {
        if (value.getPendingAudit() == null) { return Mono.just(value); }
        return audit.append(value.getPendingAudit()).then(Mono.defer(() -> {
            value.setPendingAudit(null); return operations.write(client.update(value));
        })).onErrorMap(error -> new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "认领设置已保存，审计待补，请补记原设置", error));
    }
    private static AuditEvent event(Account account, String before, String after) {
        return new AuditEvent(SelfProfileSettings.NAME + ":" + UUID.randomUUID(), Instant.now(), account.username(), null,
            "SelfProfileSettings", SelfProfileSettings.NAME, "UPDATE", List.of(new AuditEvent.Change("reviewEmail", before, after)));
    }
    private static SelfProfileModels.Settings view(SelfProfileSettings value) {
        return new SelfProfileModels.Settings(value.getMetadata().getVersion(), value.getSpec().reviewEmail(), value.getPendingAudit() != null);
    }
}
