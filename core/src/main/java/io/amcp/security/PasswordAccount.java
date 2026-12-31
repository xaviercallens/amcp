package io.amcp.security;

import javax.crypto.SecretKeyFactory;
import javax.crypto.spec.PBEKeySpec;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Instant;

/**
 * One user of one tenant: a salted PBKDF2 hash of the password, never the password, and the count of failed attempts.
 * The methods are synchronized, so parallel guesses cannot get past the limit.
 */
final class PasswordAccount {
    
    /** OWASP's figure for PBKDF2-HMAC-SHA256. */
    private static final int ITERATIONS = 600_000;
    private static final int KEY_BITS = 256;
    private static final int SALT_BYTES = 16;
    static final int MAX_PASSWORD_LENGTH = 1024;
    
    private final byte[] salt = new byte[SALT_BYTES];
    private final byte[] hash;
    private final int maxFailedAttempts;
    private final long lockoutSeconds;
    private int failedAttempts;
    private Instant lockedUntil = Instant.MIN;
    private long lastTotpStep = -1;
    
    PasswordAccount(String password, int maxFailedAttempts, long lockoutSeconds) {
        new SecureRandom().nextBytes(salt);
        this.hash = hash(password, salt);
        this.maxFailedAttempts = maxFailedAttempts;
        this.lockoutSeconds = lockoutSeconds;
    }
    
    /** Always computes the hash, so the time taken does not tell whether the account is locked. */
    synchronized boolean checkPassword(String password, Instant now) {
        boolean matches = password != null && password.length() <= MAX_PASSWORD_LENGTH
            && MessageDigest.isEqual(hash, hash(password, salt));
        return !isLocked(now) && countFailure(matches, now);
    }
    
    synchronized boolean checkTotp(byte[] secret, String code, Instant now) {
        if (isLocked(now)) {
            return false;
        }
        long step = Totp.matchingStep(secret, code, now, lastTotpStep);
        if (step >= 0) {
            lastTotpStep = step;
        }
        return countFailure(step >= 0, now);
    }
    
    /** Called once every factor has passed. A correct password alone does not reset the count of failed codes. */
    synchronized void loginCompleted() {
        failedAttempts = 0;
    }
    
    private boolean isLocked(Instant now) {
        return now.isBefore(lockedUntil);
    }
    
    private boolean countFailure(boolean passed, Instant now) {
        if (!passed && ++failedAttempts >= maxFailedAttempts) {
            lockedUntil = now.plusSeconds(lockoutSeconds);
            failedAttempts = 0;
        }
        return passed;
    }
    
    private static byte[] hash(String password, byte[] salt) {
        PBEKeySpec spec = new PBEKeySpec(password.toCharArray(), salt, ITERATIONS, KEY_BITS);
        try {
            return SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).getEncoded();
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("PBKDF2WithHmacSHA256 is not available", e);
        } finally {
            spec.clearPassword();
        }
    }
}
