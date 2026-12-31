package io.amcp.security;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Instant;
import java.util.Locale;

/**
 * Time-based one-time passwords (RFC 6238) as authenticator apps compute them: HMAC-SHA1, 6 digits, 30-second steps.
 */
public final class Totp {
    
    private static final String BASE32 = "ABCDEFGHIJKLMNOPQRSTUVWXYZ234567";
    private static final int STEP_SECONDS = 30;
    /** RFC 4226 asks for a shared secret of at least 128 bits. */
    private static final int MIN_SECRET_BYTES = 16;
    /** Codes of the previous and the next step are accepted, for clocks that differ a little. */
    private static final int WINDOW_STEPS = 1;
    
    private Totp() {
    }
    
    /** A new random 160-bit secret, in the Base32 form that authenticator apps read. */
    public static String newSecret() {
        SecureRandom random = new SecureRandom();
        StringBuilder secret = new StringBuilder();
        for (int i = 0; i < 32; i++) {
            secret.append(BASE32.charAt(random.nextInt(32)));
        }
        return secret.toString();
    }
    
    /** The code that an authenticator app shows at the given time. */
    public static String code(String base32Secret, Instant time) {
        return codeAtStep(decodeSecret(base32Secret), step(time));
    }
    
    /** The step whose code matches, or -1. Steps up to {@code lastUsedStep} are refused, so a code works only once. */
    static long matchingStep(byte[] secret, String code, Instant time, long lastUsedStep) {
        if (code == null || !code.matches("[0-9]{6}")) {
            return -1;
        }
        byte[] given = code.getBytes(StandardCharsets.US_ASCII);
        long now = step(time);
        for (long step = Math.max(now - WINDOW_STEPS, lastUsedStep + 1); step <= now + WINDOW_STEPS; step++) {
            if (MessageDigest.isEqual(codeAtStep(secret, step).getBytes(StandardCharsets.US_ASCII), given)) {
                return step;
            }
        }
        return -1;
    }
    
    /** @throws IllegalArgumentException if the text is not Base32 or holds fewer than 128 bits */
    static byte[] decodeSecret(String base32Secret) {
        String text = base32Secret == null ? ""
            : base32Secret.replace(" ", "").replaceAll("=+$", "").toUpperCase(Locale.ROOT);
        ByteBuffer bytes = ByteBuffer.allocate(text.length() * 5 / 8);
        int buffer = 0;
        int bits = 0;
        for (char c : text.toCharArray()) {
            int value = BASE32.indexOf(c);
            if (value < 0) {
                throw new IllegalArgumentException("TOTP secret is not Base32");
            }
            buffer = (buffer << 5 | value) & 0xFFF;
            bits += 5;
            if (bits >= 8) {
                bits -= 8;
                bytes.put((byte) (buffer >> bits));
            }
        }
        if (bytes.capacity() < MIN_SECRET_BYTES) {
            throw new IllegalArgumentException("TOTP secret must hold at least " + MIN_SECRET_BYTES * 8 + " bits");
        }
        return bytes.array();
    }
    
    private static long step(Instant time) {
        return Math.floorDiv(time.getEpochSecond(), STEP_SECONDS);
    }
    
    private static String codeAtStep(byte[] secret, long step) {
        try {
            Mac mac = Mac.getInstance("HmacSHA1");
            mac.init(new SecretKeySpec(secret, "HmacSHA1"));
            byte[] hash = mac.doFinal(ByteBuffer.allocate(Long.BYTES).putLong(step).array());
            int offset = hash[hash.length - 1] & 0xF;
            int number = ByteBuffer.wrap(hash, offset, Integer.BYTES).getInt() & 0x7FFFFFFF;
            return String.format(Locale.ROOT, "%06d", number % 1_000_000);
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("HmacSHA1 is not available", e);
        }
    }
}
