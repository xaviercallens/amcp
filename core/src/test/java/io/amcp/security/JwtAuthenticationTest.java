package io.amcp.security;

import org.jose4j.jws.AlgorithmIdentifiers;
import org.jose4j.jws.JsonWebSignature;
import org.jose4j.jwa.AlgorithmConstraints;
import org.jose4j.jwt.JwtClaims;
import org.jose4j.jwt.NumericDate;
import org.jose4j.keys.HmacKey;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class JwtAuthenticationTest {
    
    // Test-only values, 70 bytes each so that they are also long enough for HS512.
    private static final String SECRET = "test-secret-a-".repeat(5);
    private static final String OTHER_SECRET = "test-secret-b-".repeat(5);
    private static final String TENANT = "tenant-a";
    
    private AdvancedSecurityManager manager;
    
    @BeforeEach
    void setUp() {
        manager = new AdvancedSecurityManager(SecurityConfiguration.defaultConfig());
        manager.setJwtSecret(TENANT, SECRET);
    }
    
    @AfterEach
    void tearDown() {
        manager.shutdown();
    }
    
    @Test
    void acceptsValidTokenAndUsesItsClaims() throws Exception {
        AuthenticationResult result = authenticate(sign(claims(), SECRET));
        
        assertTrue(result.isSuccess());
        SecurityContext context = result.getSecurityContext();
        assertEquals("alice", context.getPrincipalId());
        assertEquals(TENANT, context.getTenantId());
        assertEquals(Set.of("OPERATOR"), context.getRoles());
    }
    
    @Test
    void givesNoRoleWhenTheTokenNamesNone() throws Exception {
        JwtClaims claims = claims();
        claims.unsetClaim("roles");
        
        AuthenticationResult result = authenticate(sign(claims, SECRET));
        
        assertTrue(result.isSuccess());
        assertTrue(result.getSecurityContext().getRoles().isEmpty());
    }
    
    @Test
    void refusesTextThatIsNotAToken() throws Exception {
        assertRefused("anything");
        assertRefused("");
        assertRefused(null);
    }
    
    @Test
    void refusesTokenSignedWithAnotherSecret() throws Exception {
        assertRefused(sign(claims(), OTHER_SECRET));
    }
    
    @Test
    void refusesTokenChangedAfterSigning() throws Exception {
        String[] parts = sign(claims(), SECRET).split("\\.");
        JwtClaims changed = claims();
        changed.setStringListClaim("roles", "ADMIN");
        String payload = Base64.getUrlEncoder().withoutPadding()
            .encodeToString(changed.toJson().getBytes(StandardCharsets.UTF_8));
        
        assertRefused(parts[0] + "." + payload + "." + parts[2]);
    }
    
    @Test
    void refusesUnsignedToken() throws Exception {
        JsonWebSignature jws = new JsonWebSignature();
        jws.setPayload(claims().toJson());
        jws.setAlgorithmConstraints(AlgorithmConstraints.NO_CONSTRAINTS);
        jws.setAlgorithmHeaderValue(AlgorithmIdentifiers.NONE);
        
        assertRefused(jws.getCompactSerialization());
    }
    
    @Test
    void refusesAnotherAlgorithmEvenWithTheRightSecret() throws Exception {
        assertRefused(sign(claims(), SECRET, AlgorithmIdentifiers.HMAC_SHA512));
    }
    
    @Test
    void refusesExpiredToken() throws Exception {
        JwtClaims claims = claims();
        claims.setExpirationTime(NumericDate.fromSeconds(NumericDate.now().getValue() - 60));
        
        assertRefused(sign(claims, SECRET));
    }
    
    @Test
    void refusesTokenWithoutExpiry() throws Exception {
        JwtClaims claims = claims();
        claims.unsetClaim("exp");
        
        assertRefused(sign(claims, SECRET));
    }
    
    @Test
    void refusesTokenWithoutSubject() throws Exception {
        JwtClaims claims = claims();
        claims.unsetClaim("sub");
        
        assertRefused(sign(claims, SECRET));
    }
    
    @Test
    void refusesOtherIssuerOrAudience() throws Exception {
        JwtClaims issuer = claims();
        issuer.setIssuer("someone-else");
        assertRefused(sign(issuer, SECRET));
        
        JwtClaims audience = claims();
        audience.setAudience("another-service");
        assertRefused(sign(audience, SECRET));
    }
    
    @Test
    void refusesTokenOfAnotherTenantEvenWhenTheSecretIsShared() throws Exception {
        JwtClaims claims = claims();
        claims.setClaim("tenant_id", "tenant-b");
        assertRefused(sign(claims, SECRET));
        
        claims.unsetClaim("tenant_id");
        assertRefused(sign(claims, SECRET));
    }
    
    @Test
    void refusesTenantWithoutSecret() throws Exception {
        JwtClaims claims = claims();
        claims.setClaim("tenant_id", "tenant-b");
        
        assertFalse(manager.authenticateWithJwt(sign(claims, SECRET), "tenant-b").get().isSuccess());
    }
    
    @Test
    void refusesShortSecret() {
        assertThrows(IllegalArgumentException.class, () -> manager.setJwtSecret(TENANT, "x".repeat(31)));
        assertThrows(IllegalArgumentException.class, () -> manager.setJwtSecret(TENANT, null));
        assertThrows(IllegalArgumentException.class, () -> manager.setJwtSecret(null, SECRET));
    }
    
    @Test
    void nullRolesAndPermissionsGrantNothing() throws Exception {
        JwtClaims claims = claims();
        claims.setClaim("roles", null);
        claims.setClaim("permissions", null);
        
        AuthenticationResult result = authenticate(sign(claims, SECRET));
        assertTrue(result.isSuccess());
        assertTrue(result.getSecurityContext().getRoles().isEmpty());
        assertTrue(result.getSecurityContext().getPermissions().isEmpty());
    }
    
    @Test
    void refusesRolesAndPermissionsOfAnotherShape() throws Exception {
        for (Object roles : List.of("ADMIN", 7, List.of("USER", 7), Map.of("ADMIN", true))) {
            JwtClaims claims = claims();
            claims.setClaim("roles", roles);
            assertRefused(sign(claims, SECRET));
        }
        for (Object permissions : List.of("event:publish", List.of("event:publish"))) {
            JwtClaims claims = claims();
            claims.setClaim("permissions", permissions);
            assertRefused(sign(claims, SECRET));
        }
    }
    
    private AuthenticationResult authenticate(String token) throws Exception {
        return manager.authenticateWithJwt(token, TENANT).get();
    }
    
    private void assertRefused(String token) throws Exception {
        assertFalse(authenticate(token).isSuccess());
        assertEquals(0, manager.getSecurityStatistics().getActiveSessions());
    }
    
    private static JwtClaims claims() {
        JwtClaims claims = new JwtClaims();
        claims.setSubject("alice");
        claims.setIssuer(SecurityConfiguration.defaultConfig().getJwtIssuer());
        claims.setAudience(AdvancedSecurityManager.JWT_AUDIENCE);
        claims.setExpirationTimeMinutesInTheFuture(5);
        claims.setClaim("tenant_id", TENANT);
        claims.setClaim("roles", List.of("OPERATOR"));
        claims.setClaim("permissions", Map.of("events", "read"));
        return claims;
    }
    
    private static String sign(JwtClaims claims, String secret) throws Exception {
        return sign(claims, secret, AlgorithmIdentifiers.HMAC_SHA256);
    }
    
    private static String sign(JwtClaims claims, String secret, String algorithm) throws Exception {
        JsonWebSignature jws = new JsonWebSignature();
        jws.setPayload(claims.toJson());
        jws.setKey(new HmacKey(secret.getBytes(StandardCharsets.UTF_8)));
        jws.setAlgorithmHeaderValue(algorithm);
        return jws.getCompactSerialization();
    }
}
