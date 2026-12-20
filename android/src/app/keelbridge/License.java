package app.keelbridge;

import android.content.Context;
import android.content.SharedPreferences;

import org.json.JSONObject;

import java.nio.charset.StandardCharsets;
import java.security.KeyFactory;
import java.security.PublicKey;
import java.security.Signature;
import java.security.spec.X509EncodedKeySpec;
import java.util.Base64;
import java.util.HashMap;
import java.util.Map;

/**
 * Offline Pro license verification.
 *
 * Key format: KB1.<base64url(payload)>.<base64url(signature)>
 * Payload is canonical semicolon-separated fields:
 * v=1;plan=pro;kind=perpetual|subscription;exp=<epoch-seconds|0>;
 * iat=<epoch-seconds>;id=<opaque-id>
 * Signature is ECDSA P-256 with SHA-256 over the UTF-8 payload bytes.
 * The private signing key is never shipped. A perpetual key has exp=0;
 * a future subscription key carries an expiry. Expired subscription keys
 * lock Pro only and never affect Free features. No network check is made.
 */
public final class License {
    private License() {}

    // SubjectPublicKeyInfo DER, base64. Public verification key only.
    static final String PUBLIC_KEY_B64 =
            "MFkwEwYHKoZIzj0CAQYIKoZIzj0DAQcDQgAEQ1lvTdkcgEREYreUghxU7XHk0LnOVv/jKLOsljq9hgs8P016nzJ18DmaoptkE2hH9gpV6AKbzephQUEIcwyrUw==";

    private static SharedPreferences prefs(Context ctx) {
        return ctx.getSharedPreferences("keelbridge", Context.MODE_PRIVATE);
    }

    public static final class Result {
        public final boolean valid;
        public final boolean pro;
        public final String kind;
        public final long expiresAtSeconds;
        public final String id;
        public final String error;

        Result(boolean valid, boolean pro, String kind, long exp, String id, String error) {
            this.valid = valid;
            this.pro = pro;
            this.kind = kind;
            this.expiresAtSeconds = exp;
            this.id = id;
            this.error = error;
        }
    }

    private static Result fail(String error) {
        return new Result(false, false, "free", 0, "", error);
    }

    public static Result verify(String key) {
        return verify(key, System.currentTimeMillis() / 1000L, PUBLIC_KEY_B64);
    }

    static Result verify(String key, long nowSeconds, String publicKeyB64) {
        if (key == null) return fail("missing license key");
        String trimmed = key.trim();
        String[] parts = trimmed.split("\\.", -1);
        if (parts.length != 3 || !"KB1".equals(parts[0])) {
            return fail("unrecognized license key format");
        }
        try {
            byte[] payloadBytes = Base64.getUrlDecoder().decode(parts[1]);
            byte[] signatureBytes = Base64.getUrlDecoder().decode(parts[2]);
            String payload = new String(payloadBytes, StandardCharsets.UTF_8);
            Map<String, String> fields = parsePayload(payload);
            if (fields == null) return fail("malformed license payload");
            if (!"1".equals(fields.get("v"))) return fail("unsupported license version");
            if (!"pro".equals(fields.get("plan"))) return fail("license is not for Pro");
            String kind = fields.get("kind");
            if (!"perpetual".equals(kind) && !"subscription".equals(kind)) {
                return fail("unsupported license kind");
            }
            long exp = Long.parseLong(fields.getOrDefault("exp", "-1"));
            long iat = Long.parseLong(fields.getOrDefault("iat", "0"));
            String id = fields.getOrDefault("id", "");
            if (id.isEmpty() || iat <= 0) return fail("malformed license payload");
            if ("perpetual".equals(kind) && exp != 0) return fail("perpetual license must not expire");
            if ("subscription".equals(kind) && exp <= 0) return fail("subscription license needs expiry");

            PublicKey publicKey = KeyFactory.getInstance("EC").generatePublic(
                    new X509EncodedKeySpec(Base64.getDecoder().decode(publicKeyB64)));
            Signature verifier = Signature.getInstance("SHA256withECDSA");
            verifier.initVerify(publicKey);
            verifier.update(payloadBytes);
            if (!verifier.verify(signatureBytes)) return fail("license signature invalid");

            boolean expired = exp > 0 && nowSeconds >= exp;
            return new Result(true, !expired, kind, exp, id,
                    expired ? "subscription expired; Pro locked, Free unchanged" : "");
        } catch (Exception e) {
            return fail("license verification failed");
        }
    }

    private static Map<String, String> parsePayload(String payload) {
        Map<String, String> out = new HashMap<>();
        for (String part : payload.split(";", -1)) {
            int eq = part.indexOf('=');
            if (eq <= 0 || eq == part.length() - 1) return null;
            String k = part.substring(0, eq);
            String v = part.substring(eq + 1);
            if (out.put(k, v) != null) return null;
        }
        return out;
    }

    public static Result current(Context ctx) {
        String key = prefs(ctx).getString("pro_license_key", "");
        if (key == null || key.trim().isEmpty()) {
            return new Result(false, false, "free", 0, "", "");
        }
        return verify(key);
    }

    public static boolean isPro(Context ctx) {
        return current(ctx).pro;
    }

    /** Stores only a signature-valid key. Expired subscription keys are
     *  stored so status can explain expiry, but they do not unlock Pro. */
    public static Result activate(Context ctx, String key) {
        Result r = verify(key);
        if (r.valid) {
            prefs(ctx).edit().putString("pro_license_key", key.trim()).apply();
        }
        return r;
    }

    public static void remove(Context ctx) {
        prefs(ctx).edit().remove("pro_license_key").apply();
    }

    public static JSONObject json(Context ctx) throws Exception {
        Result r = current(ctx);
        JSONObject o = new JSONObject();
        o.put("edition", r.pro ? "pro" : "free");
        o.put("pro", r.pro);
        o.put("license_valid", r.valid);
        o.put("license_kind", r.kind);
        o.put("license_expires_at", r.expiresAtSeconds);
        o.put("license_id", r.id);
        if (!r.error.isEmpty()) o.put("license_error", r.error);
        o.put("price_usd", 30);
        o.put("billing", "one_time_now_subscription_possible_later");
        return o;
    }

    public static String summary(Context ctx) {
        Result r = current(ctx);
        if (r.pro && "perpetual".equals(r.kind)) return "PRO (perpetual)";
        if (r.pro) return "PRO (subscription)";
        if (r.valid) return "FREE (subscription expired)";
        return "FREE";
    }
}
