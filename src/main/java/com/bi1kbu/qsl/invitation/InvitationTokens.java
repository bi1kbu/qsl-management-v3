package com.bi1kbu.qsl.invitation;

import com.bi1kbu.qsl.api.InputText;
import com.bi1kbu.qsl.api.RequestIdentity;
import java.util.Base64;

final class InvitationTokens {
    private InvitationTokens() { }
    static String digest(String token) {
        if (token == null || !token.matches("[A-Za-z0-9_-]{43}")) {
            throw InputText.invalid("邀请链接格式无效");
        }
        byte[] bytes;
        try { bytes = Base64.getUrlDecoder().decode(token); }
        catch (IllegalArgumentException exception) { throw InputText.invalid("邀请链接格式无效"); }
        if (bytes.length != 32 || !Base64.getUrlEncoder().withoutPadding().encodeToString(bytes).equals(token)) {
            throw InputText.invalid("邀请链接格式无效");
        }
        return RequestIdentity.digest("registration-invitation", token);
    }
}
