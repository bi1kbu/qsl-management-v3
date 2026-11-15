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

/** Static shells; capability credentials are read by the browser from its fragment only. */
@Component
public class ApplicationPublicPageEndpoint implements CustomEndpoint {
    private final String progress;
    private final String correction;

    public ApplicationPublicPageEndpoint() throws IOException {
        progress = page("application-progress.html");
        correction = page("application-correction.html");
    }

    @Override
    public GroupVersion groupVersion() { return new GroupVersion("api.qsl.halo.run", "v1alpha1"); }

    @Override
    public RouterFunction<ServerResponse> endpoint() {
        return RouterFunctions.route()
            .GET("/application-progress", request -> response().bodyValue(progress))
            .GET("/application-correction", request -> response().bodyValue(correction))
            .build();
    }

    private static String page(String name) throws IOException {
        return new ClassPathResource(name, ApplicationPublicPageEndpoint.class.getClassLoader())
            .getContentAsString(StandardCharsets.UTF_8);
    }

    private static ServerResponse.BodyBuilder response() {
        return ServerResponse.ok().contentType(MediaType.TEXT_HTML).header("Cache-Control", "no-store")
            .header("Referrer-Policy", "no-referrer").header("X-Content-Type-Options", "nosniff")
            .header("Content-Security-Policy", "default-src 'none'; script-src 'self'; "
                + "style-src 'self'; connect-src 'self'; frame-ancestors 'none'; base-uri 'none'; form-action 'none'");
    }
}
