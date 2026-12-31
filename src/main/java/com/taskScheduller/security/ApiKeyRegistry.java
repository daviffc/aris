package com.taskScheduller.security;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * The API keys the service accepts, read from {@code ARIS_API_KEYS}.
 *
 * <p>Format: comma-separated entries {@code name:ROLE:sha256-hex}, for example
 * {@code ci-bot:OPERATOR:9f86d0...}. Only the SHA-256 of each key is configured, so the
 * environment and the logs never hold a usable key. Keys are expected to be long random strings
 * (for example {@code openssl rand -hex 32}); with that much entropy a plain SHA-256 is enough and
 * keeps every request cheap, unlike password hashes such as bcrypt.
 */
public final class ApiKeyRegistry {

    /** Longer headers are rejected before hashing; real keys are far shorter. */
    static final int MAX_KEY_LENGTH = 256;

    private static final Pattern NAME = Pattern.compile("[A-Za-z0-9_-]{1,64}");
    private static final Pattern SHA256_HEX = Pattern.compile("[0-9a-fA-F]{64}");

    private final List<Entry> entries;

    private ApiKeyRegistry(List<Entry> entries) {
        this.entries = List.copyOf(entries);
    }

    /**
     * Parses the configuration. A malformed entry stops the application at startup instead of
     * silently locking out a client. Error messages name the entry by position and never echo
     * the hash.
     */
    public static ApiKeyRegistry parse(String config) {
        if (config == null || config.isBlank()) {
            return new ApiKeyRegistry(List.of());
        }

        List<Entry> entries = new ArrayList<>();
        Set<String> names = new HashSet<>();
        Set<String> hashes = new HashSet<>();
        String[] parts = config.split(",");

        for (int i = 0; i < parts.length; i++) {
            String where = "ARIS_API_KEYS entry " + (i + 1) + ": ";
            String[] fields = parts[i].trim().split(":", -1);
            if (fields.length != 3) {
                throw new IllegalArgumentException(where + "expected name:ROLE:sha256-hex");
            }

            String name = fields[0].trim();
            String role = fields[1].trim();
            String hash = fields[2].trim().toLowerCase();

            if (!NAME.matcher(name).matches()) {
                throw new IllegalArgumentException(where + "name must be 1-64 letters, digits, '-' or '_'");
            }
            ApiRole apiRole;
            try {
                apiRole = ApiRole.valueOf(role);
            } catch (IllegalArgumentException e) {
                throw new IllegalArgumentException(where + "role must be READER, OPERATOR or ADMIN");
            }
            if (!SHA256_HEX.matcher(hash).matches()) {
                throw new IllegalArgumentException(where + "hash must be 64 hexadecimal characters (SHA-256)");
            }
            if (!names.add(name)) {
                throw new IllegalArgumentException(where + "duplicate name '" + name + "'");
            }
            if (!hashes.add(hash)) {
                throw new IllegalArgumentException(where + "the same key is configured twice");
            }

            entries.add(new Entry(new ApiPrincipal(name, apiRole), HexFormat.of().parseHex(hash)));
        }
        return new ApiKeyRegistry(entries);
    }

    /**
     * Returns the owner of the key, or empty when the key is missing, too long or unknown.
     * Every configured hash is compared, in constant time, whatever the result, so the response
     * time does not reveal which entry matched or how many bytes of a hash were right.
     */
    public Optional<ApiPrincipal> authenticate(String rawKey) {
        if (rawKey == null || rawKey.isEmpty() || rawKey.length() > MAX_KEY_LENGTH) {
            return Optional.empty();
        }

        byte[] presented = sha256(rawKey);
        ApiPrincipal match = null;
        for (Entry entry : entries) {
            if (MessageDigest.isEqual(presented, entry.hash()) && match == null) {
                match = entry.principal();
            }
        }
        return Optional.ofNullable(match);
    }

    public boolean isEmpty() {
        return entries.isEmpty();
    }

    public int size() {
        return entries.size();
    }

    static byte[] sha256(String value) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is required by every Java runtime", e);
        }
    }

    private record Entry(ApiPrincipal principal, byte[] hash) {
    }
}
