package com.bi1kbu.qsl.invitation;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.Base64;
import org.junit.jupiter.api.Test;
import org.springframework.web.server.ResponseStatusException;

class InvitationTokensTest {
    @Test
    void shortCodesAreMixedAndCanonicalizeOnlyAsciiInput() {
        assertThat(InvitationTokens.isShortCode("ABH12N90")).isTrue();
        assertThat(InvitationTokens.isShortCode("abh12n90")).isFalse();
        String digest = InvitationTokens.digest("ABH12N90");
        assertThat(digest).hasSize(64).doesNotContain("ABH12N90");
        assertThat(InvitationTokens.digest("  abh12n90  ")).isEqualTo(digest);
        for (String value : new String[] { "ABOI1223", "ABOI1234", "12345678", "ABCDPQRS", "AB12C_D3", "AB12C-23", "AB12CDEF0", "AB12345", "AB12ſCDE" }) {
            assertThat(InvitationTokens.isShortCode(value)).isFalse();
            assertThatThrownBy(() -> InvitationTokens.digest(value)).isInstanceOf(ResponseStatusException.class);
        }
    }

    @Test
    void acceptsExactlyCanonicalThirtyTwoByteTokensAndRejectsAliases() {
        String token = Base64.getUrlEncoder().withoutPadding().encodeToString(new byte[32]);
        assertThat(InvitationTokens.digest(token)).hasSize(64).doesNotContain(token);
        for (String invalid : new String[] { token + "=", " " + token, token.substring(1), token.substring(0, 42) + "B", "x".repeat(43) }) {
            assertThatThrownBy(() -> InvitationTokens.digest(invalid)).isInstanceOf(ResponseStatusException.class);
        }
    }
}
