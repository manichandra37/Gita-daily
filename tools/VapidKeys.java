import java.math.BigInteger;
import java.security.*;
import java.security.interfaces.*;
import java.security.spec.ECGenParameterSpec;
import java.util.Base64;

/** Makes the Web Push (VAPID) keys. Run from the app folder: java tools/VapidKeys.java */
public class VapidKeys {
    public static void main(String[] args) throws Exception {
        KeyPairGenerator gen = KeyPairGenerator.getInstance("EC");
        gen.initialize(new ECGenParameterSpec("secp256r1"));
        KeyPair kp = gen.generateKeyPair();
        ECPublicKey pub = (ECPublicKey) kp.getPublic();
        byte[] raw = new byte[65];
        raw[0] = 4;
        System.arraycopy(fixed(pub.getW().getAffineX()), 0, raw, 1, 32);
        System.arraycopy(fixed(pub.getW().getAffineY()), 0, raw, 33, 32);
        byte[] d = fixed(((ECPrivateKey) kp.getPrivate()).getS());
        Base64.Encoder b64 = Base64.getUrlEncoder().withoutPadding();
        System.out.println("VAPID_PUBLIC_KEY=" + b64.encodeToString(raw));
        System.out.println("VAPID_PRIVATE_KEY=" + b64.encodeToString(d));
    }
    static byte[] fixed(BigInteger n) {
        byte[] b = n.toByteArray(), out = new byte[32];
        int len = Math.min(b.length, 32);
        System.arraycopy(b, b.length - len, out, 32 - len, len);
        return out;
    }
}
