package com.debugbundle.sdk;
import static org.assertj.core.api.Assertions.assertThat;
import org.junit.jupiter.api.Test;

class SecurityTest {
    @Test
    void privateDecisions() {
        var client = DebugBundle.security("2".repeat(64), 1, "acme");
        assertThat(client.signInFailed("opaque-7")).contains("384daec88bf9ab16f35e05ca7b50954529d67e194db4d0cf6458c12c045a0da5").doesNotContain("opaque-7");
        assertThat(client.frameworkDecision("csrf_rejected")).contains("framework.decision").doesNotContain("_ref");
        assertThat(client.frameworkDecision("other")).isNull();
        assertThat(client.signInFailed()).doesNotContain("account_ref");
        assertThat(client.accessDenied("actor", "other")).isNull();
        assertThat(client.accessDenied("actor", "data_export")).isNotNull();
        assertThat(client.credentialRevokedUse("id")).isNotNull();
        assertThat(client.signInFailed("person@example.org")).isNull();

        var frameworkOnly = DebugBundle.security();
        assertThat(frameworkOnly.frameworkDecision("account_locked")).contains("framework.decision");
        assertThat(frameworkOnly.signInFailed()).doesNotContain("account_ref");
        assertThat(frameworkOnly.signInFailed("opaque-7")).isNull();
        assertThat(frameworkOnly.accessDenied("actor", "data_export")).isNull();
        assertThat(DebugBundle.security("2".repeat(64), 65536, "acme").frameworkDecision("account_locked")).isNull();
    }
}
