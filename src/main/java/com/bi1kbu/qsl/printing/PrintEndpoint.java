package com.bi1kbu.qsl.printing;

import com.bi1kbu.qsl.api.ApiModels;
import com.bi1kbu.qsl.audit.AuditEvent;
import com.bi1kbu.qsl.audit.AuditWriter;
import com.bi1kbu.qsl.callsign.CallsignService;
import com.bi1kbu.qsl.security.AccessControl.Actor;
import com.fasterxml.jackson.annotation.JsonInclude;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.reactive.function.server.RouterFunction;
import org.springframework.web.reactive.function.server.RouterFunctions;
import org.springframework.web.reactive.function.server.ServerResponse;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Mono;
import run.halo.app.core.extension.endpoint.CustomEndpoint;
import run.halo.app.extension.GroupVersion;
import run.halo.app.plugin.PluginContext;

@Component
public class PrintEndpoint implements CustomEndpoint {
    private static final PrintConfigCapabilities CAPABILITIES = new PrintConfigCapabilities(
        true, PrintTemplateParser.MAX_PIXELS, PrintCalibrationParser.MAX_VERIFICATION_SHEETS, true, true);

    private final PrintAccess access;
    private final CallsignService callsigns;
    private final AuditWriter audit;
    private final String version;

    public PrintEndpoint(PrintAccess access, CallsignService callsigns, AuditWriter audit,
                         PluginContext plugin) {
        this.access = access;
        this.callsigns = callsigns;
        this.audit = audit;
        this.version = plugin.getVersion();
    }

    @Override
    public GroupVersion groupVersion() {
        return new GroupVersion("console.api.qsl.halo.run", "v1alpha1");
    }

    @Override
    public RouterFunction<ServerResponse> endpoint() {
        return RouterFunctions.route()
            .GET("/print-info", request -> PrintAccess.respond(access.currentActor()
                .map(actor -> new Info(actor.username(), version, 1, CAPABILITIES))))
            .GET("/print-instances", request -> PrintAccess.respond(access.currentActor()
                .flatMap(callsigns::listCardInstances)
                .map(result -> new Instances(result.items().stream().map(instance ->
                    new Instance(instance.callsignId(), instance.callsign(), instance.blocked())).toList()))))
            .GET("/print-instances/{callsignId}/sender", request -> PrintAccess.respond(access.currentActor()
                .flatMap(actor -> sender(actor, request.pathVariable("callsignId")))))
            .build();
    }

    private Mono<Sender> sender(Actor actor, String id) {
        // Sender data comes from the current instance profile, not from a saved parcel.
        return callsigns.get(actor, id).flatMap(instance -> audit.append(new AuditEvent(
                id + ":read:" + UUID.randomUUID(), Instant.now(), actor.username(), id,
                "CallsignInstance", id, "READ_CONTACT", List.of()))
            .onErrorMap(error -> new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,
                "寄件资料读取未能记入操作记录，请稍后重试", error))
            .thenReturn(Sender.from(instance)));
    }

    record PrintConfigCapabilities(boolean systemFields, int maxImagePixels,
                                   int maxVerificationSheets, boolean numericPaperSource,
                                   boolean cardTemplateBindings) { }
    record Info(String username, String pluginVersion, int apiVersion,
                PrintConfigCapabilities printConfigCapabilities) { }
    record Instances(List<Instance> items) { }
    record Instance(String callsignId, String callsign, boolean blocked) { }

    @JsonInclude(JsonInclude.Include.ALWAYS)
    record Sender(String callsignId, String callsign, long version, String recipient,
                  String addressLine1, String addressLine2,
                  String postalCode, String country, String phone,
                  String recipientEn, String addressLine1En, String addressLine2En,
                  String postalCodeEn, String countryEn, String phoneEn) {
        static Sender from(ApiModels.Instance instance) {
            var profile = instance.profile();
            return new Sender(instance.callsignId(), instance.callsign(), instance.version(),
                profile.recipient(), profile.addressLine1(), profile.addressLine2(),
                profile.postalCode(), profile.country(), profile.phone(),
                profile.recipientEn(), profile.addressLine1En(), profile.addressLine2En(),
                profile.postalCodeEn(), profile.countryEn(), profile.phoneEn());
        }
    }
}
