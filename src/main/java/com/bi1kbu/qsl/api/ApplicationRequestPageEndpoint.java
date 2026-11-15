package com.bi1kbu.qsl.api;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import org.springframework.core.io.ClassPathResource;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.reactive.function.server.RouterFunction;
import org.springframework.web.reactive.function.server.RouterFunctions;
import org.springframework.web.reactive.function.server.ServerResponse;
import run.halo.app.core.extension.endpoint.CustomEndpoint;
import run.halo.app.extension.GroupVersion;

/** Anonymous request forms keep their established appearance and contain no server-injected inputs. */
@Component
public class ApplicationRequestPageEndpoint implements CustomEndpoint {
    private final String online;
    private final String qsl;

    public ApplicationRequestPageEndpoint() throws IOException {
        online = page("application-online.html");
        qsl = page("application-qsl.html");
    }

    @Override
    public GroupVersion groupVersion() { return new GroupVersion("api.qsl.halo.run", "v1alpha1"); }

    @Override
    public RouterFunction<ServerResponse> endpoint() {
        return RouterFunctions.route()
            .GET("/public-applications/online", request -> response().bodyValue(online))
            .GET("/public-applications/qsl", request -> response().bodyValue(qsl))
            .build();
    }

    private static String page(String name) throws IOException {
        return new ClassPathResource(name, ApplicationRequestPageEndpoint.class.getClassLoader())
            .getContentAsString(StandardCharsets.UTF_8);
    }

    private static ServerResponse.BodyBuilder response() {
        // These public forms support existing iframe embeds; private progress/correction pages do not.
        return ServerResponse.ok().contentType(MediaType.TEXT_HTML).header("Cache-Control", "no-store")
            .header("Referrer-Policy", "no-referrer").header("X-Content-Type-Options", "nosniff")
            .header("Content-Security-Policy", "default-src 'none'; script-src 'self'; style-src 'self'; "
                + "img-src 'self' https: http:; connect-src 'self'; base-uri 'none'; form-action 'none'");
    }
}
