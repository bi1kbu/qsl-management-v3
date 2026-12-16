package com.bi1kbu.qsl.reference;

import com.bi1kbu.qsl.api.InputText;
import com.bi1kbu.qsl.eqsl.qrz.QrzSettingsModels;
import com.bi1kbu.qsl.eqsl.qrz.QrzSettingsService;
import com.bi1kbu.qsl.qso.CallsignSubject;
import com.bi1kbu.qsl.security.AccessControl;
import com.bi1kbu.qsl.spi.ProfileAddressService;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import org.springframework.data.domain.Sort;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

/** Keeps plugin callers on the same authenticated shared-profile business boundary as the console. */
@Component
public class ProfileAddressServiceProvider implements ProfileAddressService {
    private final AccessControl access;
    private final SharedProfileService profiles;
    private final ProfileContactFollowUps followUps;
    private final QrzSettingsService qrz;

    public ProfileAddressServiceProvider(AccessControl access, SharedProfileService profiles,
                                         ProfileContactFollowUps followUps, QrzSettingsService qrz) {
        this.access = access;
        this.profiles = profiles;
        this.followUps = followUps;
        this.qrz = qrz;
    }

    @Override
    public Mono<Void> requireOperator() {
        return access.currentActor().then();
    }

    @Override
    public Mono<ProfilePage> listProfiles(String query, int page, int size) {
        return access.currentActor().flatMap(actor -> profiles.list(actor, query, false, page, size, Sort.Direction.ASC))
            .map(result -> new ProfilePage(result.items().stream().map(SharedProfileService::addressProfile).toList(),
                result.page(), result.size(), result.total()));
    }

    @Override
    public Mono<List<SourceAddress>> readSources(List<AddressRef> sources) {
        return access.currentActor().flatMap(actor -> {
            if (sources == null || sources.isEmpty() || sources.size() > 100) {
                throw InputText.invalid("请选择 1–100 组来源地址");
            }
            var grouped = new LinkedHashMap<String, List<String>>();
            var selected = new HashSet<AddressRef>();
            for (var source : sources) {
                if (source == null) { throw InputText.invalid("来源地址不能为空"); }
                String profileId = InputText.required(source.profileId(), "档案编号", 128);
                String addressId = InputText.required(source.addressId(), "地址编号", 128);
                if (!selected.add(new AddressRef(profileId, addressId))) {
                    throw InputText.invalid("不能重复选择同一组来源地址");
                }
                grouped.computeIfAbsent(profileId, ignored -> new ArrayList<>()).add(addressId);
            }
            return Flux.fromIterable(grouped.entrySet()).concatMap(group -> profiles.get(actor, group.getKey())
                .flatMapMany(profile -> {
                    if (profile.deleted() || profile.auditPending()) {
                        return Flux.<SourceAddress>error(ReferenceAudit.conflict("来源档案已删除或有审计待补记，请重新读取"));
                    }
                    return Flux.fromIterable(group.getValue()).map(addressId -> {
                        var address = profile.addresses().stream()
                            .filter(item -> item.id().equals(addressId) && !item.deleted()).findFirst()
                            .orElseThrow(() -> ReferenceAudit.conflict("来源地址已删除或不存在，请重新读取"));
                        return new SourceAddress(profile.id(), profile.version(), profile.subject(),
                            SharedProfileService.addressView(address));
                    });
                })).collectList();
        });
    }

    @Override
    public Mono<WebAvailability> webAvailability() {
        return access.currentActor().flatMap(qrz::webSession).map(ProfileAddressServiceProvider::availability);
    }

    private static WebAvailability availability(QrzSettingsModels.WebView settings) {
        if (settings.method() != QrzSettingsModels.Method.WEB) {
            return new WebAvailability(false, "请先将 QRZ 读取方式设为网页内容");
        }
        if (settings.auditPending()) { return new WebAvailability(false, "QRZ 网页会话有审计待补记"); }
        if (!settings.webConfigured()) { return new WebAvailability(false, "请先配置本人的 QRZ 网页会话"); }
        return new WebAvailability(true, null);
    }

    @Override
    public Mono<WebLookup> lookupWeb(String requestedSubject) {
        return access.currentActor().flatMap(actor -> {
            String subject = CallsignSubject.resolve(CallsignSubject.query(requestedSubject), null);
            return qrz.webSession(actor).flatMap(settings -> {
                var available = availability(settings);
                if (!available.ready()) {
                    return Mono.error(new ResponseStatusException(HttpStatus.UNPROCESSABLE_ENTITY, available.reason()));
                }
                return followUps.basicContact(actor, subject).flatMap(result -> {
                    var details = result.profile();
                    var web = details == null ? null : new WebDetails(details.recipient(), details.country(),
                        details.address(), details.postalCode(), details.phone(), details.instructions(), details.source(),
                        details.rawText(), details.notices());
                    var status = LookupStatus.valueOf(result.status().name());
                    if (result.profileId() == null) {
                        return Mono.just(new WebLookup(status, null, null, subject, result.email(), web));
                    }
                    return profiles.get(actor, result.profileId()).map(profile -> new WebLookup(status,
                        profile.id(), profile.version(), subject, result.email(), web));
                });
            });
        });
    }

    @Override
    public Mono<ApplyResult> addConfirmedCopies(CopyInput input) {
        return access.currentActor().flatMap(actor -> profiles.addConfirmedCopies(actor, input));
    }

    @Override
    public Mono<WebApplyResult> addConfirmedWebAddress(WebAddressInput input) {
        return access.currentActor().flatMap(actor -> {
            if (input == null || input.fields() == null) { throw InputText.invalid("须提供已核对的完整地址"); }
            return followUps.completeAiContact(actor, input);
        });
    }
}
