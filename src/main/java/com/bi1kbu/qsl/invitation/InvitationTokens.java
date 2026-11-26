package com.bi1kbu.qsl.invitation;

import com.bi1kbu.qsl.api.InputText;
import com.bi1kbu.qsl.api.RequestIdentity;
import java.util.Base64;
import java.util.Locale;
import java.util.regex.Pattern;
import org.springframework.web.server.ResponseStatusException;

final class InvitationTokens {
    private static final Pattern SHORT = Pattern.compile("(?=.*[A-HJ-NP-Z])(?=.*[0-9])[A-HJ-NP-Z0-9]{8}");
    private static final Pattern SHORT_INPUT = Pattern.compile("[A-Za-z0-9]{8}");
    private static final Pattern LEGACY = Pattern.compile("[A-Za-z0-9_-]{43}");

    private InvitationTokens() { }

    static boolean isShortCode(String token) { return token != null && SHORT.matcher(token).matches(); }

    static boolean isShortAttempt(String token) { return token != null && token.strip().length() == 8; }

    static String digest(String token) {
        String entered = token == null ? "" : token.strip();
        if (SHORT_INPUT.matcher(entered).matches()) {
            String code = entered.toUpperCase(Locale.ROOT);
            if (isShortCode(code)) { return RequestIdentity.digest("registration-invitation", code); }
        }
        if (token == null || !LEGACY.matcher(token).matches()) { throw invalid(); }
        byte[] bytes;
        try { bytes = Base64.getUrlDecoder().decode(token); }
        catch (IllegalArgumentException exception) { throw invalid(); }
        if (bytes.length != 32 || !Base64.getUrlEncoder().withoutPadding().encodeToString(bytes).equals(token)) {
            throw invalid();
        }
        return RequestIdentity.digest("registration-invitation", token);
    }

    static ResponseStatusException invalid() {
        return InputText.invalid("请核对邀请码，新邀请码为 8 位，由大写字母和数字组成，不含 O 和 I");
    }
}
