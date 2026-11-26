package com.bi1kbu.qsl.application;

import com.bi1kbu.qsl.api.InputText;
import com.bi1kbu.qsl.api.RequestIdentity;
import io.github.resilience4j.ratelimiter.RateLimiterConfig;
import io.github.resilience4j.ratelimiter.RateLimiterRegistry;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;

/** The HTTP boundary supplies Halo's resolved source address; this component does not parse forwarding headers. */
@Component
public class ApplicationPublicRateLimits {
    private static final String PREFIX = "qsl-application-";
    private static final Duration WINDOW = Duration.ofSeconds(60);
    private final RateLimiterRegistry registry;
    private final Clock clock;
    private final int capacity;
    private final Map<String, Instant> touched = new HashMap<>();
    private final Map<String, Instant> sent = new HashMap<>();
    private Instant nextCleanup = Instant.MIN;

    @Autowired
    public ApplicationPublicRateLimits(RateLimiterRegistry registry) {
        this(registry, Clock.systemUTC(), 10_000);
    }

    ApplicationPublicRateLimits(RateLimiterRegistry registry, Clock clock, int capacity) {
        this.registry = registry;
        this.clock = clock;
        this.capacity = capacity;
    }

    public synchronized void requireQuery(String sourceIp) { admit(key("query", sourceIp), 30); }

    public synchronized void requireInvitationCode(String sourceIp) { admit(key("invitation-code", sourceIp), 20); }

    /** New applications and corrections intentionally share the same source-IP budget. */
    public synchronized void requireWrite(String sourceIp) { admit(key("write", sourceIp), 5); }

    synchronized void requireCodeSend(String sourceIp, String email) {
        Instant now = clock.instant();
        cleanup(now);
        String ipKey = key("code-ip", sourceIp);
        String emailKey = key("code-email", email.toLowerCase(Locale.ROOT));
        for (String key : new String[] {ipKey, emailKey}) {
            Instant previous = sent.get(key);
            if (previous != null && now.isBefore(previous.plus(WINDOW))) { throw limited(); }
        }
        int required = (touched.containsKey(ipKey) ? 0 : 1) + (touched.containsKey(emailKey) ? 0 : 1);
        ensureCapacity(required);
        admit(ipKey, 1);
        admit(emailKey, 1);
        // Fixed-period rate limiting alone does not guarantee sixty seconds between two sends.
        sent.put(ipKey, now);
        sent.put(emailKey, now);
    }

    public synchronized void close() {
        touched.keySet().forEach(registry::remove);
        touched.clear();
        sent.clear();
    }

    private void admit(String key, int permits) {
        Instant now = clock.instant();
        cleanup(now);
        if (!touched.containsKey(key)) { ensureCapacity(1); }
        var config = RateLimiterConfig.custom().limitForPeriod(permits).limitRefreshPeriod(WINDOW)
            .timeoutDuration(Duration.ZERO).build();
        touched.put(key, now);
        if (!registry.rateLimiter(key, config).acquirePermission()) { throw limited(); }
    }

    private void cleanup(Instant now) {
        if (now.isBefore(nextCleanup) && touched.size() < capacity) { return; }
        var iterator = touched.entrySet().iterator();
        while (iterator.hasNext()) {
            var entry = iterator.next();
            if (!now.isBefore(entry.getValue().plus(WINDOW))) {
                registry.remove(entry.getKey());
                sent.remove(entry.getKey());
                iterator.remove();
            }
        }
        nextCleanup = now.plus(WINDOW);
    }

    private void ensureCapacity(int required) {
        if (touched.size() + required > capacity) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "公开申请访问繁忙，请稍后再试");
        }
    }

    private static String key(String type, String value) {
        return PREFIX + type + "-" + RequestIdentity.digest(InputText.required(value, "请求来源", 320));
    }

    private static ResponseStatusException limited() {
        return new ResponseStatusException(HttpStatus.TOO_MANY_REQUESTS, "请求过于频繁，请稍后再试");
    }
}
