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

@Component
public class PublicCardPageEndpoint implements CustomEndpoint {
    private final String query;
    private final String upgradeNotice;
    private final String offlineNotice;

    public PublicCardPageEndpoint() throws IOException {
        query = page("application-card-query.html");
        String notice = page("application-legacy-page.html");
        upgradeNotice = notice
            .replace("{{heading}}", "此旧版卡片链接已停用")
            .replace("{{message}}", "卡片系统已升级至 3.0。请联系发卡方获取新版专属链接。");
        offlineNotice = notice
            .replace("{{heading}}", "线下眼球换卡暂未开放")
            .replace("{{message}}", "如需办理或核对线下换卡，请联系发卡方。");
    }

    @Override
    public GroupVersion groupVersion() { return new GroupVersion("api.qsl.halo.run", "v1alpha1"); }

    @Override
    public RouterFunction<ServerResponse> endpoint() {
        return RouterFunctions.route()
            .GET("/cards/page", request -> response().bodyValue(query))
            .GET("/legacy-page", request -> response().bodyValue(upgradeNotice))
            .GET("/legacy-page/offline", request -> response().bodyValue(offlineNotice))
            .build();
    }

    private static String page(String name) throws IOException {
        return new ClassPathResource(name, PublicCardPageEndpoint.class.getClassLoader())
            .getContentAsString(StandardCharsets.UTF_8);
    }

    private static ServerResponse.BodyBuilder response() {
        return ServerResponse.ok().contentType(MediaType.TEXT_HTML).header("Cache-Control", "no-store")
            .header("Referrer-Policy", "no-referrer").header("X-Content-Type-Options", "nosniff")
            .header("Content-Security-Policy", "default-src 'none'; script-src 'self'; style-src 'self'; "
                + "img-src 'self'; connect-src 'self'; base-uri 'none'; form-action 'none'");
    }
}
