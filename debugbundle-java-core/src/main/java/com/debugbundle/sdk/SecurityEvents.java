package com.debugbundle.sdk;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Pattern;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/** Single-event request bodies for a trusted application queue. */
public final class SecurityEvents {
    private static final Pattern ID = Pattern.compile("[a-zA-Z0-9_.:-]{1,128}");
    private final byte[] key;
    private final int version;
    private final String tenant;
    private final boolean ready;

    SecurityEvents() {
        this.key = null;
        this.version = 0;
        this.tenant = null;
        this.ready = true;
    }

    SecurityEvents(String key, int version, String tenant) {
        if (key == null && version == 0 && tenant == null) {
            this.key = null;
            this.version = 0;
            this.tenant = null;
            this.ready = true;
            return;
        }
        byte[] parsedKey = key != null && key.matches("[0-9a-f]{64}") ? HexFormat.of().parseHex(key) : null;
        String parsedTenant = valid(tenant) ? tenant : null;
        if (parsedKey != null && version >= 1 && version <= 65535 && parsedTenant != null) {
            this.key = parsedKey;
            this.version = version;
            this.tenant = parsedTenant;
            this.ready = true;
        } else {
            this.key = null;
            this.version = 0;
            this.tenant = null;
            this.ready = false;
        }
    }

    private static boolean valid(String value) {
        return value != null && ID.matcher(value).matches();
    }

    public String signInFailed() {
        return body("auth.sign_in_failed", "account", null, null);
    }

    public String signInFailed(String accountRef) {
        return body("auth.sign_in_failed", "account", accountRef, null);
    }

    public String accessDenied(String actorRef, String action) {
        if (action == null || !List.of("data_export", "role_change", "api_key_create").contains(action)) return null;
        return body("admin.action_denied", "actor", actorRef, action);
    }

    public String frameworkDecision(String action) {
        if (action == null || !List.of("sign_in_failed", "access_denied", "account_locked", "csrf_rejected").contains(action)) return null;
        return body("framework.decision", "framework", null, action);
    }

    public String credentialRevokedUse(String credentialRef) {
        return body("auth.revoked_credential_presented", "credential", credentialRef, null);
    }

    private String body(String name, String purpose, String id, String action) {
        if (!ready) return null;
        if (!valid(id) && !((purpose.equals("account") || purpose.equals("framework")) && id == null)) return null;
        if (id != null && key == null) return null;
        try {
            Map<String, Object> e = new LinkedHashMap<>();
            e.put("schema_version", 1);
            e.put("name", name);
            e.put("event_id", UUID.randomUUID().toString());
            e.put("occurred_at", Instant.now().toString());
            if (action != null) e.put("action", action);
            if (id != null) {
                Mac mac = Mac.getInstance("HmacSHA256");
                mac.init(new SecretKeySpec(key, "HmacSHA256"));
                String value = String.join("\0", "debugbundle.security.v1", Integer.toString(version), purpose, tenant, id);
                String digest = HexFormat.of().formatHex(mac.doFinal(value.getBytes(StandardCharsets.UTF_8)));
                e.put(purpose + "_ref", Map.of("key_version", version, "digest", digest));
            }
            return JsonWriter.write(Map.of("events", List.of(e)));
        } catch (Exception ignored) {
            return null;
        }
    }
}
