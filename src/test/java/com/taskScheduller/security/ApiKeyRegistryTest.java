package com.taskScheduller.security;

import org.junit.jupiter.api.Test;
import org.springframework.security.core.GrantedAuthority;

import java.util.HexFormat;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ApiKeyRegistryTest {

    private static final String READER_KEY = "reader-key-for-unit-tests";
    private static final String ADMIN_KEY = "admin-key-for-unit-tests";

    static String sha256Hex(String key) {
        return HexFormat.of().formatHex(ApiKeyRegistry.sha256(key));
    }

    private static ApiKeyRegistry registry() {
        return ApiKeyRegistry.parse(
                "dashboard:READER:" + sha256Hex(READER_KEY) + ",ops-admin:ADMIN:" + sha256Hex(ADMIN_KEY));
    }

    @Test
    void knownKeyReturnsItsNameAndRole() {
        assertThat(registry().authenticate(READER_KEY))
                .contains(new ApiPrincipal("dashboard", ApiRole.READER));
        assertThat(registry().authenticate(ADMIN_KEY))
                .contains(new ApiPrincipal("ops-admin", ApiRole.ADMIN));
    }

    @Test
    void unknownMissingEmptyOrOversizedKeyIsRejected() {
        ApiKeyRegistry registry = registry();

        assertThat(registry.authenticate("not-a-configured-key")).isEmpty();
        assertThat(registry.authenticate(null)).isEmpty();
        assertThat(registry.authenticate("")).isEmpty();
        assertThat(registry.authenticate("x".repeat(ApiKeyRegistry.MAX_KEY_LENGTH + 1))).isEmpty();
    }

    @Test
    void theHashItselfIsNotAValidKey() {
        assertThat(registry().authenticate(sha256Hex(READER_KEY))).isEmpty();
    }

    @Test
    void blankConfigurationAcceptsNoKey() {
        ApiKeyRegistry registry = ApiKeyRegistry.parse("  ");

        assertThat(registry.isEmpty()).isTrue();
        assertThat(registry.authenticate(READER_KEY)).isEmpty();
    }

    @Test
    void toleratesSpacesAndUppercaseHashes() {
        ApiKeyRegistry registry = ApiKeyRegistry.parse(
                " dashboard : READER : " + sha256Hex(READER_KEY).toUpperCase() + " ");

        assertThat(registry.authenticate(READER_KEY))
                .contains(new ApiPrincipal("dashboard", ApiRole.READER));
    }

    @Test
    void malformedEntriesStopStartupWithoutEchoingTheHash() {
        String hash = sha256Hex(READER_KEY);

        assertThatThrownBy(() -> ApiKeyRegistry.parse("dashboard:" + hash))
                .hasMessageContaining("entry 1")
                .hasMessageContaining("name:ROLE:sha256-hex")
                .hasMessageNotContaining(hash);
        assertThatThrownBy(() -> ApiKeyRegistry.parse("dashboard:ROOT:" + hash))
                .hasMessageContaining("READER, OPERATOR or ADMIN")
                .hasMessageNotContaining(hash);
        assertThatThrownBy(() -> ApiKeyRegistry.parse("dashboard:READER:" + hash.substring(1)))
                .hasMessageContaining("64 hexadecimal");
        assertThatThrownBy(() -> ApiKeyRegistry.parse("dash board:READER:" + hash))
                .hasMessageContaining("name must be");
        assertThatThrownBy(() -> ApiKeyRegistry.parse("a:READER:" + hash + ",,b:ADMIN:" + sha256Hex(ADMIN_KEY)))
                .hasMessageContaining("entry 2");
    }

    @Test
    void duplicateNamesAndDuplicateKeysAreRejected() {
        String hash = sha256Hex(READER_KEY);

        assertThatThrownBy(() -> ApiKeyRegistry.parse(
                "dashboard:READER:" + hash + ",dashboard:ADMIN:" + sha256Hex(ADMIN_KEY)))
                .hasMessageContaining("entry 2")
                .hasMessageContaining("duplicate name");
        // One key with two roles would make the role depend on the order of the entries.
        assertThatThrownBy(() -> ApiKeyRegistry.parse("dashboard:READER:" + hash + ",other:ADMIN:" + hash))
                .hasMessageContaining("configured twice")
                .hasMessageNotContaining(hash);
    }

    @Test
    void eachRoleIncludesTheRolesBelowIt() {
        assertThat(ApiRole.READER.authorities()).extracting(GrantedAuthority::getAuthority)
                .containsExactlyInAnyOrder("ROLE_READER");
        assertThat(ApiRole.OPERATOR.authorities()).extracting(GrantedAuthority::getAuthority)
                .containsExactlyInAnyOrder("ROLE_OPERATOR", "ROLE_READER");
        assertThat(ApiRole.ADMIN.authorities()).extracting(GrantedAuthority::getAuthority)
                .containsExactlyInAnyOrder("ROLE_ADMIN", "ROLE_OPERATOR", "ROLE_READER");
    }
}
