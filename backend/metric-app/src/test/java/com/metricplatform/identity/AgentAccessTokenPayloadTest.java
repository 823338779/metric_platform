package com.metricplatform.identity;

import static org.assertj.core.api.Assertions.assertThat;

import com.metricplatform.identity.PlatformIdentityRepository.AgentCredential;
import java.time.Instant;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class AgentAccessTokenPayloadTest {
    @Test
    void diagnosticFormattingOmitsIssuedCredential() {
        String fixture = "test-only-credential";
        UUID id = UUID.randomUUID();
        AgentCredential metadata =
                new AgentCredential(id, UUID.randomUUID(), "fixture", Instant.EPOCH, null, null);
        assertThat(new AgentAccessTokenService.Issued(metadata, fixture).toString())
                .contains(id.toString())
                .doesNotContain(fixture);
    }
}
