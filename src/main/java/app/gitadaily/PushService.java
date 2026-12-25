package app.gitadaily;

import java.math.BigInteger;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.*;
import java.security.interfaces.ECPublicKey;
import java.security.spec.ECGenParameterSpec;
import java.security.spec.ECParameterSpec;
import java.security.spec.ECPrivateKeySpec;
import java.time.Duration;
import java.util.Base64;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

/**
 * Standard Web Push (RFC 8030) signed with VAPID (RFC 8292). No Firebase or other push account needed:
 * Chrome on Android delivers it through Google's push service for free.
 *
 * We send an empty "tickle". The service worker then asks /api/push/today what to show,
 * so there's no payload encryption to get wrong, and the text is always today's verse.
 */
@Service
public class PushService {

    public enum Result { SENT, GONE }

    private static final Base64.Encoder B64 = Base64.getUrlEncoder().withoutPadding();
    private static final Base64.Decoder B64D = Base64.getUrlDecoder();

    private final String publicKey;
    private final String subject;
    private final PrivateKey privateKey;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();
    private final Map<String, String[]> jwtCache = new ConcurrentHashMap<>(); // audience -> [jwt, expiry seconds]

    public PushService(@Value("${app.push.vapid-public-key}") String publicKey,
                       @Value("${app.push.vapid-private-key}") String privateKey,
                       @Value("${app.push.vapid-subject}") String subject) throws GeneralSecurityException {
        this.publicKey = publicKey == null ? "" : publicKey.strip();
        this.subject = subject;
        this.privateKey = privateKey == null || privateKey.isBlank() ? null : loadPrivateKey(privateKey);
    }

    public boolean configured() { return privateKey != null && !publicKey.isBlank(); }

    public String publicKey() { return publicKey; }

    public Result sendTickle(String endpoint) throws Exception {
        if (!configured()) throw new IllegalStateException("VAPID keys are not set");
        URI uri = URI.create(endpoint);
        String audience = uri.getScheme() + "://" + uri.getAuthority();
        HttpRequest req = HttpRequest.newBuilder(uri)
                .timeout(Duration.ofSeconds(15))
                .header("Authorization", "vapid t=" + jwt(audience) + ", k=" + publicKey)
                .header("TTL", String.valueOf(12 * 3600))
                .header("Urgency", "normal")
                .POST(HttpRequest.BodyPublishers.noBody())
                .build();
        HttpResponse<String> res = http.send(req, HttpResponse.BodyHandlers.ofString());
        int code = res.statusCode();
        if (code == 404 || code == 410) return Result.GONE;
        if (code >= 200 && code < 300) return Result.SENT;
        String body = res.body() == null ? "" : res.body();
        throw new IllegalStateException("push service answered " + code + ": " + body.substring(0, Math.min(200, body.length())));
    }

    String jwt(String audience) throws GeneralSecurityException {
        long now = System.currentTimeMillis() / 1000;
        String[] cached = jwtCache.get(audience);
        if (cached != null && Long.parseLong(cached[1]) - now > 3600) return cached[0];
        long exp = now + 12 * 3600;
        String header = B64.encodeToString("{\"typ\":\"JWT\",\"alg\":\"ES256\"}".getBytes(StandardCharsets.UTF_8));
        String payload = B64.encodeToString(("{\"aud\":\"" + audience + "\",\"exp\":" + exp + ",\"sub\":\"" + subject + "\"}")
                .getBytes(StandardCharsets.UTF_8));
        String data = header + "." + payload;
        // P1363 format = raw r||s, which is what JWS ES256 expects.
        Signature sig = Signature.getInstance("SHA256withECDSAinP1363Format");
        sig.initSign(privateKey);
        sig.update(data.getBytes(StandardCharsets.US_ASCII));
        String jwt = data + "." + B64.encodeToString(sig.sign());
        jwtCache.put(audience, new String[] {jwt, String.valueOf(exp)});
        return jwt;
    }

    static ECParameterSpec p256() throws GeneralSecurityException {
        AlgorithmParameters params = AlgorithmParameters.getInstance("EC");
        params.init(new ECGenParameterSpec("secp256r1"));
        return params.getParameterSpec(ECParameterSpec.class);
    }

    static PrivateKey loadPrivateKey(String base64url) throws GeneralSecurityException {
        BigInteger d = new BigInteger(1, B64D.decode(base64url.strip()));
        return KeyFactory.getInstance("EC").generatePrivate(new ECPrivateKeySpec(d, p256()));
    }

    /** Makes a new VAPID key pair: [publicKey, privateKey], both base64url. */
    public static String[] generateKeys() throws GeneralSecurityException {
        KeyPairGenerator gen = KeyPairGenerator.getInstance("EC");
        gen.initialize(new ECGenParameterSpec("secp256r1"));
        KeyPair kp = gen.generateKeyPair();
        ECPublicKey pub = (ECPublicKey) kp.getPublic();
        byte[] x = fixed(pub.getW().getAffineX()), y = fixed(pub.getW().getAffineY());
        byte[] raw = new byte[65];
        raw[0] = 4;
        System.arraycopy(x, 0, raw, 1, 32);
        System.arraycopy(y, 0, raw, 33, 32);
        byte[] d = fixed(((java.security.interfaces.ECPrivateKey) kp.getPrivate()).getS());
        return new String[] {B64.encodeToString(raw), B64.encodeToString(d)};
    }

    private static byte[] fixed(BigInteger n) {
        byte[] b = n.toByteArray();
        byte[] out = new byte[32];
        int len = Math.min(b.length, 32);
        System.arraycopy(b, b.length - len, out, 32 - len, len);
        return out;
    }

    /** Run with: java -cp target/classes app.gitadaily.PushService  (or see README) */
    public static void main(String[] args) throws Exception {
        String[] k = generateKeys();
        System.out.println("VAPID_PUBLIC_KEY=" + k[0]);
        System.out.println("VAPID_PRIVATE_KEY=" + k[1]);
    }
}
