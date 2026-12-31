package com.taskScheduller.security;

/**
 * Who is calling: the configured name of the API key and its role. The key itself is never kept.
 */
public record ApiPrincipal(String name, ApiRole role) {
}
