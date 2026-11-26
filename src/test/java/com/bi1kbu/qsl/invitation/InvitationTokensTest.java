package com.bi1kbu.qsl.invitation;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.Base64;
import org.junit.jupiter.api.Test;
import org.springframework.web.server.ResponseStatusException;

class InvitationTokensTest {
    @Test
    void acceptsExactlyCanonicalThirtyTwoByteTokensAndRejectsAliases() {
        String token = Base64.getUrlEncoder().withoutPadding().encodeToString(new byte[32]);
        assertThat(InvitationTokens.digest(token)).hasSize(64).doesNotContain(token);
        for (String invalid : new String[] { token + "=", " " + token, token.substring(1), token.substring(0, 42) + "B", "x".repeat(43) }) {
            assertThatThrownBy(() -> InvitationTokens.digest(invalid)).isInstanceOf(ResponseStatusException.class);
        }
    }
}
