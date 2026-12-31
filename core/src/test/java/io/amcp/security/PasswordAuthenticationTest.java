package io.amcp.security;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;
import java.time.Instant;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PasswordAuthenticationTest {
    
    private static final String TENANT = "tenant-a";
    private static final String PASSWORD = "Correct-Horse-1";
    
    private AdvancedSecurityManager manager;
    
    @BeforeEach
    void setUp() {
        manager = new AdvancedSecurityManager(SecurityConfiguration.defaultConfig());
        manager.setUserPassword("alice", PASSWORD, TENANT);
    }
    
    @AfterEach
    void tearDown() {
        manager.shutdown();
    }
    
    @Test
    void acceptsTheRightPasswordOnly() throws Exception {
        assertTrue(login("alice", PASSWORD, TENANT).isSuccess());
        assertRefused(login("alice", "Wrong-Horse-1", TENANT));
        assertRefused(login("alice", null, TENANT));
    }
    
    @Test
    void refusesUnknownUserAndOtherTenantWithTheSameAnswer() throws Exception {
        String wrongPassword = login("alice", "Wrong-Horse-1", TENANT).getErrorMessage();
        
        AuthenticationResult unknown = login("mallory", PASSWORD, TENANT);
        assertRefused(unknown);
        assertEquals(wrongPassword, unknown.getErrorMessage());
        assertRefused(login("alice", PASSWORD, "tenant-b"));
    }
    
    @Test
    void locksAfterThreeFailuresEvenForTheRightPassword() throws Exception {
        for (int i = 0; i < 3; i++) {
            assertRefused(login("alice", "Wrong-Horse-1", TENANT));
        }
        assertRefused(login("alice", PASSWORD, TENANT));
    }
    
    @Test
    void theLockEnds() {
        PasswordAccount account = new PasswordAccount(PASSWORD, 1, 300);
        Instant start = Instant.now();
        
        assertFalse(account.checkPassword("Wrong-Horse-1", start));
        assertFalse(account.checkPassword(PASSWORD, start.plusSeconds(299)));
        assertTrue(account.checkPassword(PASSWORD, start.plusSeconds(300)));
    }
    
    @Test
    void changingThePasswordRefusesTheOldOne() throws Exception {
        manager.setUserPassword("alice", "Another-Horse-2", TENANT);
        
        assertRefused(login("alice", PASSWORD, TENANT));
        assertTrue(login("alice", "Another-Horse-2", TENANT).isSuccess());
    }
    
    @Test
    void refusesWeakPasswords() {
        for (String weak : List.of("Short1", "alllowercase1", "ALLUPPERCASE1", "NoDigitsHere", "Aa1".repeat(400))) {
            assertThrows(IllegalArgumentException.class, () -> manager.setUserPassword("bob", weak, TENANT), weak);
        }
        assertThrows(IllegalArgumentException.class, () -> manager.setUserPassword("bob", null, TENANT));
    }
    
    @Test
    void acceptsTheCodeOfTheAuthenticatorAppOnce() throws Exception {
        String secret = enrolAlice();
        String code = Totp.code(secret, Instant.now());
        
        AuthenticationResult first = login("alice", PASSWORD, TENANT);
        assertTrue(first.isMfaRequired());
        assertFalse(first.isSuccess());
        assertTrue(complete(first, code, TENANT).isSuccess());
        
        assertRefused(complete(first, code, TENANT));
        assertRefused(complete(login("alice", PASSWORD, TENANT), code, TENANT));
    }
    
    @Test
    void refusesWrongCodeOldCodeAndOtherTenant() throws Exception {
        String secret = enrolAlice();
        AuthenticationResult challenge = login("alice", PASSWORD, TENANT);
        
        assertRefused(complete(challenge, Totp.code(secret, Instant.now()), "tenant-b"));
        assertRefused(complete(challenge, Totp.code(Totp.newSecret(), Instant.now()), TENANT));
        assertRefused(complete(challenge, Totp.code(secret, Instant.now().minusSeconds(3600)), TENANT));
        assertTrue(complete(challenge, Totp.code(secret, Instant.now()), TENANT).isSuccess());
    }
    
    @Test
    void theRightPasswordDoesNotResetTheCountOfWrongCodes() throws Exception {
        String secret = enrolAlice();
        AuthenticationResult challenge = null;
        for (int i = 0; i < 3; i++) {
            challenge = login("alice", PASSWORD, TENANT);
            assertRefused(complete(challenge, "abcdef", TENANT));
        }
        
        assertRefused(complete(challenge, Totp.code(secret, Instant.now()), TENANT));
        assertFalse(login("alice", PASSWORD, TENANT).isMfaRequired());
    }
    
    @Test
    void oneChallengeOpensOneSessionUnderParallelCalls() throws Exception {
        String secret = enrolAlice();
        AuthenticationResult challenge = login("alice", PASSWORD, TENANT);
        String code = Totp.code(secret, Instant.now());
        
        List<CompletableFuture<AuthenticationResult>> calls = IntStream.range(0, 8)
            .mapToObj(i -> manager.completeMfaAuthentication(challenge.getMfaChallengeId(), code, TENANT)).toList();
        
        assertEquals(1, calls.stream().filter(call -> call.join().isSuccess()).count());
        assertEquals(1, manager.getSecurityStatistics().getActiveSessions());
    }
    
    @Test
    void parallelCallsWithTheRightCodeDoNotLockTheUserOut() throws Exception {
        manager.shutdown();
        manager = new AdvancedSecurityManager(SecurityConfiguration.builder().maxFailedAttempts(1).build());
        manager.setUserPassword("alice", PASSWORD, TENANT);
        String secret = enrolAlice();
        AuthenticationResult challenge = login("alice", PASSWORD, TENANT);
        String code = Totp.code(secret, Instant.now());
        
        List<CompletableFuture<AuthenticationResult>> calls;
        synchronized (onlyAccount()) {
            // Every call reads the pending challenge, then waits for this lock.
            calls = IntStream.range(0, 8)
                .mapToObj(i -> manager.completeMfaAuthentication(challenge.getMfaChallengeId(), code, TENANT)).toList();
            Thread.sleep(300);
        }
        
        assertEquals(1, calls.stream().filter(call -> call.join().isSuccess()).count());
        assertTrue(login("alice", PASSWORD, TENANT).isMfaRequired());
    }
    
    @Test
    void mfaOfOneTenantDoesNotTouchTheSameNameInAnother() throws Exception {
        manager.setUserPassword("alice", PASSWORD, "tenant-b");
        String secret = enrolAlice();
        
        assertTrue(login("alice", PASSWORD, "tenant-b").isSuccess());
        manager.configureMfa("alice", new AdvancedSecurityManager.MfaConfiguration("TOTP", false, null), "tenant-b");
        AuthenticationResult challenge = login("alice", PASSWORD, TENANT);
        assertTrue(challenge.isMfaRequired());
        assertTrue(complete(challenge, Totp.code(secret, Instant.now()), TENANT).isSuccess());
    }
    
    /** A lock held during the slow hash would make parallel logins slower for one kind of user, and tell who exists. */
    @Test
    void theHashIsComputedOutsideTheLockOfTheAccount() throws Exception {
        PasswordAccount account = new PasswordAccount(PASSWORD, 3, 300);
        Thread login = new Thread(() -> account.checkPassword(PASSWORD, Instant.now()));
        synchronized (account) {
            login.start();
            boolean hashed = false;
            for (int i = 0; i < 1000 && login.getState() != Thread.State.BLOCKED; i++) {
                hashed |= Arrays.stream(login.getStackTrace()).anyMatch(frame -> frame.getMethodName().equals("hash"));
                Thread.sleep(5);
            }
            assertTrue(hashed, "the hash ran while another thread held the lock");
        }
        login.join();
        assertFalse(PasswordAccount.refuseUnknownUser(PASSWORD));
    }
    
    @Test
    void parallelGuessesDoNotGetPastTheLimit() {
        PasswordAccount account = new PasswordAccount(PASSWORD, 3, 300);
        Instant now = Instant.now();
        
        IntStream.range(0, 3).parallel().forEach(i -> assertFalse(account.checkPassword("Wrong-Horse-" + i, now)));
        assertFalse(account.checkPassword(PASSWORD, now));
    }
    
    @Test
    void refusesMfaThatCannotBeVerified() {
        for (String type : List.of("SMS", "EMAIL")) {
            assertThrows(IllegalArgumentException.class, () -> manager.configureMfa("alice",
                new AdvancedSecurityManager.MfaConfiguration(type, true, Totp.newSecret()), TENANT));
        }
        for (String secret : List.of("", "DEMO_SECRET_KEY", "MFRGG")) {
            assertThrows(IllegalArgumentException.class, () -> manager.configureMfa("alice",
                new AdvancedSecurityManager.MfaConfiguration("TOTP", true, secret), TENANT), secret);
        }
    }
    
    @Test
    void refusesMissingArguments() throws Exception {
        AdvancedSecurityManager.MfaConfiguration mfa = new AdvancedSecurityManager.MfaConfiguration("TOTP", true, Totp.newSecret());
        assertThrows(IllegalArgumentException.class, () -> manager.configureMfa(null, mfa, TENANT));
        assertThrows(IllegalArgumentException.class, () -> manager.configureMfa("alice", mfa, null));
        assertThrows(IllegalArgumentException.class, () -> manager.configureMfa("alice", null, TENANT));
        assertRefused(login(null, PASSWORD, TENANT));
        assertRefused(login("alice", PASSWORD, null));
        assertRefused(manager.completeMfaAuthentication(null, null, null).get());
    }
    
    @Test
    void whenMfaIsRequiredAUserWithoutItCannotLogIn() throws Exception {
        AdvancedSecurityManager strict = new AdvancedSecurityManager(SecurityConfiguration.builder().requireMfa(true).build());
        try {
            strict.setUserPassword("alice", PASSWORD, TENANT);
            assertRefused(strict.authenticate("alice", PASSWORD, TENANT).get());
        } finally {
            strict.shutdown();
        }
    }
    
    /** Test vectors of RFC 6238, appendix B (SHA-1), last six digits. */
    @Test
    void totpMatchesTheRfc() {
        String secret = "GEZDGNBVGY3TQOJQGEZDGNBVGY3TQOJQ"; // ASCII 12345678901234567890
        
        assertEquals("287082", Totp.code(secret, Instant.ofEpochSecond(59)));
        assertEquals("081804", Totp.code(secret, Instant.ofEpochSecond(1111111109)));
        assertEquals("050471", Totp.code(secret, Instant.ofEpochSecond(1111111111)));
        assertEquals("005924", Totp.code(secret, Instant.ofEpochSecond(1234567890)));
        assertEquals("279037", Totp.code(secret, Instant.ofEpochSecond(2000000000)));
        assertEquals("353130", Totp.code(secret, Instant.ofEpochSecond(20000000000L)));
        assertNotEquals(Totp.newSecret(), Totp.newSecret());
    }
    
    private Object onlyAccount() throws ReflectiveOperationException {
        Field accounts = AdvancedSecurityManager.class.getDeclaredField("accounts");
        accounts.setAccessible(true);
        return ((Map<?, ?>) accounts.get(manager)).values().iterator().next();
    }
    
    private String enrolAlice() {
        String secret = Totp.newSecret();
        manager.configureMfa("alice", new AdvancedSecurityManager.MfaConfiguration("TOTP", true, secret), TENANT);
        return secret;
    }
    
    private AuthenticationResult login(String user, String password, String tenant) throws Exception {
        return manager.authenticate(user, password, tenant).get();
    }
    
    private AuthenticationResult complete(AuthenticationResult challenge, String code, String tenant) throws Exception {
        return manager.completeMfaAuthentication(challenge.getMfaChallengeId(), code, tenant).get();
    }
    
    private static void assertRefused(AuthenticationResult result) {
        assertFalse(result.isSuccess());
        assertFalse(result.isMfaRequired());
    }
}
