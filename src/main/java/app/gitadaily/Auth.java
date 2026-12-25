package app.gitadaily;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.HexFormat;
import java.util.Optional;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

/** Anonymous device accounts: the phone keeps "id.secret", the server keeps only sha256(secret). */
@Component
public class Auth {
    private static final SecureRandom RANDOM = new SecureRandom();
    private final Store store;

    public Auth(Store store) { this.store = store; }

    public record NewToken(String id, String token, String hash) {}

    public static NewToken newToken() {
        String id = hex(16), secret = hex(32);
        return new NewToken(id, id + "." + secret, sha256(secret));
    }

    public Optional<Store.User> user(String authorization) {
        if (authorization == null || !authorization.startsWith("Bearer ")) return Optional.empty();
        String[] parts = authorization.substring(7).trim().split("\\.");
        if (parts.length != 2 || !parts[0].matches("[0-9a-f]{32}") || !parts[1].matches("[0-9a-f]{64}")) return Optional.empty();
        return store.findUser(parts[0])
                .filter(u -> MessageDigest.isEqual(u.tokenHash().getBytes(StandardCharsets.US_ASCII),
                        sha256(parts[1]).getBytes(StandardCharsets.US_ASCII)));
    }

    public Store.User require(String authorization) {
        return user(authorization).orElseThrow(() -> new ApiException(HttpStatus.UNAUTHORIZED, "sign up first"));
    }

    /** Constant-time check of a shared secret such as ADMIN_KEY. Blank secrets never match. */
    public static boolean secretMatches(String expected, String given) {
        if (expected == null || expected.isBlank() || given == null) return false;
        return MessageDigest.isEqual(expected.getBytes(StandardCharsets.UTF_8), given.getBytes(StandardCharsets.UTF_8));
    }

    static String sha256(String s) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(s.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private static String hex(int bytes) {
        byte[] b = new byte[bytes];
        RANDOM.nextBytes(b);
        return HexFormat.of().formatHex(b);
    }
}
