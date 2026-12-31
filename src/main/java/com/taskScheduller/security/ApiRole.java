package com.taskScheduller.security;

import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.authority.SimpleGrantedAuthority;

import java.util.List;

/**
 * Roles an API key can hold. Each role includes the ones below it, so the URL rules in
 * {@link SecurityConfig} only name the lowest role an operation needs.
 */
public enum ApiRole {

    /** Read workflows and executions. */
    READER,

    /** Everything a reader can do, plus triggering executions. */
    OPERATOR,

    /** Everything an operator can do, plus creating workflows (which may call external hosts). */
    ADMIN;

    public List<GrantedAuthority> authorities() {
        return switch (this) {
            case READER -> List.of(authority(READER));
            case OPERATOR -> List.of(authority(OPERATOR), authority(READER));
            case ADMIN -> List.of(authority(ADMIN), authority(OPERATOR), authority(READER));
        };
    }

    private static GrantedAuthority authority(ApiRole role) {
        return new SimpleGrantedAuthority("ROLE_" + role.name());
    }
}
