package com.bi1kbu.qsl.printing;

import com.bi1kbu.qsl.api.ApiModels;
import com.bi1kbu.qsl.api.InputText;
import com.bi1kbu.qsl.security.AccessControl;
import java.util.LinkedHashSet;
import java.util.List;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.reactive.function.server.ServerRequest;
import org.springframework.web.reactive.function.server.ServerResponse;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Mono;

@Component
public class PrintAccess {
    private final AccessControl access;

    public PrintAccess(AccessControl access) {
        this.access = access;
    }

    // Halo checks the request's token scope. Recheck the account's current roles after revocation.
    public Mono<AccessControl.Actor> currentActor() {
        return access.currentActor().filter(AccessControl.Actor::printRead)
            .switchIfEmpty(Mono.error(new ResponseStatusException(HttpStatus.FORBIDDEN,
                "需要打印工具（只读）权限")));
    }

    public static int page(ServerRequest request) {
        return number(request, "page", 1, Integer.MAX_VALUE);
    }

    public static int size(ServerRequest request) {
        return number(request, "size", 20, 100);
    }

    private static int number(ServerRequest request, String key, int fallback, int max) {
        var values = request.queryParams().get(key);
        if (values == null) { return fallback; }
        try {
            if (values.size() == 1) {
                int value = Integer.parseInt(values.getFirst());
                if (value > 0 && value <= max) { return value; }
            }
        } catch (NumberFormatException invalid) {
            throw InputText.invalid(key + " 须为整数");
        }
        throw InputText.invalid(key + " 须为单一的 1–" + max + " 整数");
    }

    public static List<String> ids(ServerRequest request) {
        var params = request.queryParams().get("ids");
        if (params == null || params.size() != 1) {
            throw InputText.invalid("须提供一个 ids 参数，多个编号用逗号分隔");
        }
        var values = InputText.required(params.getFirst(), "ids", 30 * 254).split(",", -1);
        if (values.length > 30) { throw InputText.invalid("每次最多读取 30 个编号"); }
        var selected = new LinkedHashSet<String>();
        for (var value : values) {
            if (!selected.add(id(value))) { throw InputText.invalid("同一请求中的编号不能重复"); }
        }
        return List.copyOf(selected);
    }

    public static String id(String value) {
        if (!value.matches("[a-zA-Z0-9][a-zA-Z0-9.-]{0,252}")) {
            throw InputText.invalid("编号格式不正确");
        }
        return value;
    }

    public static Mono<ServerResponse> respond(Mono<?> result) {
        return result.flatMap(body -> ServerResponse.ok().contentType(MediaType.APPLICATION_JSON)
                .header("Cache-Control", "no-store").bodyValue(body))
            .switchIfEmpty(Mono.error(new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,
                "打印查询未返回结果")))
            .onErrorResume(ResponseStatusException.class, error ->
                ServerResponse.status(error.getStatusCode()).contentType(MediaType.APPLICATION_JSON)
                    .header("Cache-Control", "no-store")
                    .bodyValue(new ApiModels.Error(error.getStatusCode().value(), error.getReason())));
    }
}
