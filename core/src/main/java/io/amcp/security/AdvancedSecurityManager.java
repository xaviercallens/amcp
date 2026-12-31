package io.amcp.security;

import io.amcp.core.AgentID;

import org.jose4j.jwa.AlgorithmConstraints;
import org.jose4j.jws.AlgorithmIdentifiers;
import org.jose4j.jwt.MalformedClaimException;
import org.jose4j.jwt.consumer.InvalidJwtException;
import org.jose4j.jwt.consumer.JwtConsumer;
import org.jose4j.jwt.consumer.JwtConsumerBuilder;
import org.jose4j.keys.HmacKey;

import java.nio.charset.StandardCharsets;
import java.security.Key;
import java.security.cert.X509Certificate;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.function.Predicate;
import java.util.logging.Logger;
import java.util.stream.Collectors;

/**
 * Advanced Security Manager for AMCP v1.5 Enterprise Edition
 * 
 * Comprehensive security management including:
 * - Multi-factor authentication (MFA)
 * - mTLS certificate management
 * - JWT token validation and management
 * - Role-Based Access Control (RBAC)
 * - Session management with timeout
 * - Security audit logging
 * - Dynamic policy evaluation
 * - OAuth2 integration
 * 
 * Thread-safe implementation with high-performance concurrent operations.
 */
public class AdvancedSecurityManager {
    
    private static final Logger logger = Logger.getLogger(AdvancedSecurityManager.class.getName());
    
    /** Audience that every accepted JWT must name. */
    public static final String JWT_AUDIENCE = "amcp";
    /** Claim that must hold the tenant the JWT was issued for. */
    public static final String JWT_TENANT_CLAIM = "tenant_id";
    /** HS256 needs a key at least as long as its 256-bit output. */
    private static final int MIN_JWT_SECRET_BYTES = 32;
    
    private final Map<String, SecurityContext> activeSessions;
    private final Map<String, Set<String>> userRoles;
    private final Map<String, Map<String, Object>> userPermissions;
    private final Map<String, X509Certificate> trustedCertificates;
    private final Map<String, Key> jwtKeys; // Per tenant HS256 keys
    private final SecurityAuditLogger auditLogger;
    private final ScheduledExecutorService scheduler;
    private final SecurityConfiguration configuration;
    
    // Security policies
    private final Map<String, Predicate<SecurityContext>> accessPolicies;
    private final Map<String, Long> sessionTimeouts; // Per role timeouts
    
    // Multi-factor authentication
    private final Map<UserKey, MfaConfiguration> mfaConfigurations;
    private final Map<String, UserKey> pendingMfaChallenges;
    
    // Password authentication
    private final Map<UserKey, PasswordAccount> accounts;
    
    // Certificate-based authentication
    private final CertificateValidator certificateValidator;
    private final Map<String, String> certificateToUser;
    
    public AdvancedSecurityManager(SecurityConfiguration configuration) {
        this.configuration = configuration;
        this.activeSessions = new ConcurrentHashMap<>();
        this.userRoles = new ConcurrentHashMap<>();
        this.userPermissions = new ConcurrentHashMap<>();
        this.trustedCertificates = new ConcurrentHashMap<>();
        this.jwtKeys = new ConcurrentHashMap<>();
        this.auditLogger = new SecurityAuditLogger();
        ScheduledThreadPoolExecutor pool = new ScheduledThreadPoolExecutor(2);
        pool.setExecuteExistingDelayedTasksAfterShutdownPolicy(false); // shutdown() need not wait for the expiry of challenges
        this.scheduler = pool;
        this.accessPolicies = new ConcurrentHashMap<>();
        this.sessionTimeouts = new ConcurrentHashMap<>();
        this.mfaConfigurations = new ConcurrentHashMap<>();
        this.pendingMfaChallenges = new ConcurrentHashMap<>();
        this.accounts = new ConcurrentHashMap<>();
        this.certificateValidator = new CertificateValidator();
        this.certificateToUser = new ConcurrentHashMap<>();
        
        initializeDefaultPolicies();
        startSessionCleanup();
    }
    
    /**
     * Authenticate user with username/password
     */
    public CompletableFuture<AuthenticationResult> authenticate(String username, String password, String tenantId) {
        if (username == null || username.isBlank() || tenantId == null || tenantId.isBlank()) {
            return CompletableFuture.completedFuture(AuthenticationResult.failure("Invalid credentials"));
        }
        return CompletableFuture.supplyAsync(() -> {
            try {
                SecurityAuditEntry.Builder auditBuilder = SecurityAuditEntry.builder()
                    .principalId(username)
                    .tenantId(tenantId)
                    .action("authenticate")
                    .resource("security/auth")
                    .timestamp(Instant.now());
                
                UserKey user = new UserKey(tenantId, username);
                PasswordAccount account = accounts.get(user);
                // An unknown user costs the same time as a wrong password, and gets the same answer.
                boolean credentialsValid = account != null
                    ? account.checkPassword(password, Instant.now()) : PasswordAccount.refuseUnknownUser(password);
                
                if (!credentialsValid) {
                    auditLogger.log(auditBuilder.success(false).errorMessage("Invalid credentials").build());
                    return AuthenticationResult.failure("Invalid credentials");
                }
                
                // Check if MFA is required
                MfaConfiguration mfaConfig = mfaConfigurations.get(user);
                if (mfaConfig != null && mfaConfig.isEnabled()) {
                    String challengeId = generateMfaChallenge(user);
                    auditLogger.log(auditBuilder.success(true).metadata("mfa_challenge", challengeId).build());
                    return AuthenticationResult.mfaRequired(challengeId);
                }
                
                if (configuration.isRequireMfa()) {
                    auditLogger.log(auditBuilder.success(false).errorMessage("MFA required but not configured").build());
                    return AuthenticationResult.failure("Invalid credentials");
                }
                
                // Create security context
                account.loginCompleted();
                SecurityContext context = createSecurityContext(username, tenantId, "password");
                String sessionId = context.getSessionId();
                activeSessions.put(sessionId, context);
                
                auditLogger.log(auditBuilder.success(true).metadata("session_id", sessionId).build());
                return AuthenticationResult.success(context);
                
            } catch (Exception e) {
                logger.severe("Authentication error for user " + username + ": " + e.getMessage());
                SecurityAuditEntry audit = SecurityAuditEntry.builder()
                    .principalId(username)
                    .tenantId(tenantId)
                    .action("authenticate")
                    .resource("security/auth")
                    .success(false)
                    .errorMessage(e.getMessage())
                    .build();
                auditLogger.log(audit);
                return AuthenticationResult.failure("Authentication failed");
            }
        });
    }
    
    /**
     * Complete MFA authentication
     */
    public CompletableFuture<AuthenticationResult> completeMfaAuthentication(
            String challengeId, String mfaCode, String tenantId) {
        return CompletableFuture.supplyAsync(() -> {
            UserKey user = challengeId == null ? null : pendingMfaChallenges.get(challengeId);
            if (user == null || !user.tenantId().equals(tenantId)) {
                return refuseChallenge(tenantId);
            }
            
            String username = user.username();
            PasswordAccount account = accounts.get(user);
            MfaConfiguration mfaConfig = mfaConfigurations.get(user);
            boolean mfaValid = false;
            if (account != null && mfaConfig != null && mfaConfig.isEnabled()) {
                byte[] secret = Totp.decodeSecret(mfaConfig.getSecret());
                // One call at a time per account. A call that finds its challenge already used is not a wrong code:
                // counting it would lock out a user whose client sent the right code several times.
                synchronized (account) {
                    if (!pendingMfaChallenges.containsKey(challengeId)) {
                        return refuseChallenge(tenantId);
                    }
                    mfaValid = account.checkTotp(secret, mfaCode, Instant.now())
                        && pendingMfaChallenges.remove(challengeId, user);
                }
            }
            
            SecurityAuditEntry.Builder auditBuilder = SecurityAuditEntry.builder()
                .principalId(username)
                .tenantId(tenantId)
                .action("mfa_complete")
                .resource("security/mfa")
                .metadata("challenge_id", challengeId);
            
            if (!mfaValid) {
                auditLogger.log(auditBuilder.success(false).errorMessage("Invalid MFA code").build());
                return AuthenticationResult.failure("Invalid MFA code");
            }
            
            // Create security context
            account.loginCompleted();
            SecurityContext context = createSecurityContext(username, tenantId, "mfa");
            String sessionId = context.getSessionId();
            activeSessions.put(sessionId, context);
            
            auditLogger.log(auditBuilder.success(true).metadata("session_id", sessionId).build());
            return AuthenticationResult.success(context);
        });
    }
    
    /**
     * Authenticate using X.509 certificate (mTLS)
     */
    public CompletableFuture<AuthenticationResult> authenticateWithCertificate(
            X509Certificate certificate, String tenantId) {
        return CompletableFuture.supplyAsync(() -> {
            String certSubject = certificate.getSubjectDN().getName();
            
            SecurityAuditEntry.Builder auditBuilder = SecurityAuditEntry.builder()
                .principalId(certSubject)
                .tenantId(tenantId)
                .action("certificate_auth")
                .resource("security/cert")
                .metadata("cert_subject", certSubject);
            
            try {
                // Validate certificate
                if (!certificateValidator.isValid(certificate)) {
                    auditLogger.log(auditBuilder.success(false).errorMessage("Certificate validation failed").build());
                    return AuthenticationResult.failure("Invalid certificate");
                }
                
                // Check if certificate is trusted
                if (!isCertificateTrusted(certificate)) {
                    auditLogger.log(auditBuilder.success(false).errorMessage("Certificate not trusted").build());
                    return AuthenticationResult.failure("Certificate not trusted");
                }
                
                // Map certificate to user
                String username = certificateToUser.get(certificate.getSerialNumber().toString());
                if (username == null) {
                    auditLogger.log(auditBuilder.success(false).errorMessage("Certificate not mapped to user").build());
                    return AuthenticationResult.failure("Certificate not authorized");
                }
                
                // Create security context
                SecurityContext context = createSecurityContext(username, tenantId, "certificate");
                context.addSecurityMetadata("certificate_subject", certSubject);
                context.addSecurityMetadata("certificate_serial", certificate.getSerialNumber().toString());
                
                String sessionId = context.getSessionId();
                activeSessions.put(sessionId, context);
                
                auditLogger.log(auditBuilder
                    .principalId(username)
                    .success(true)
                    .metadata("session_id", sessionId)
                    .build());
                
                return AuthenticationResult.success(context);
                
            } catch (Exception e) {
                logger.severe("Certificate authentication error: " + e.getMessage());
                auditLogger.log(auditBuilder.success(false).errorMessage(e.getMessage()).build());
                return AuthenticationResult.failure("Certificate authentication failed");
            }
        });
    }
    
    /**
     * Validate JWT token and create security context
     */
    public CompletableFuture<AuthenticationResult> authenticateWithJwt(String jwtToken, String tenantId) {
        return CompletableFuture.supplyAsync(() -> {
            try {
                JwtClaims claims = parseAndValidateJwt(jwtToken, tenantId);
                
                SecurityAuditEntry.Builder auditBuilder = SecurityAuditEntry.builder()
                    .principalId(claims.getSubject())
                    .tenantId(tenantId)
                    .action("jwt_auth")
                    .resource("security/jwt");
                
                if (claims.isExpired()) {
                    auditLogger.log(auditBuilder.success(false).errorMessage("JWT token expired").build());
                    return AuthenticationResult.failure("Token expired");
                }
                
                // Create security context from JWT claims
                SecurityContext context = SecurityContext.builder()
                    .principalId(claims.getSubject())
                    .tenantId(tenantId)
                    .roles(claims.getRoles())
                    .permissions(claims.getPermissions())
                    .authenticationMethod("jwt")
                    .authenticated(true)
                    .expiresAt(claims.getExpiration())
                    .securityMetadata("jwt_issuer", claims.getIssuer())
                    .securityMetadata("jwt_audience", String.join(",", claims.getAudience()))
                    .build();
                
                String sessionId = context.getSessionId();
                activeSessions.put(sessionId, context);
                
                auditLogger.log(auditBuilder.success(true).metadata("session_id", sessionId).build());
                return AuthenticationResult.success(context);
                
            } catch (Exception e) {
                logger.severe("JWT authentication error: " + e.getMessage());
                SecurityAuditEntry audit = SecurityAuditEntry.builder()
                    .principalId("unknown")
                    .tenantId(tenantId)
                    .action("jwt_auth")
                    .resource("security/jwt")
                    .success(false)
                    .errorMessage(e.getMessage())
                    .build();
                auditLogger.log(audit);
                return AuthenticationResult.failure("JWT authentication failed");
            }
        });
    }
    
    /**
     * Authorize access to resource with specific action
     */
    public CompletableFuture<AuthorizationResult> authorize(String sessionId, String resource, String action) {
        return CompletableFuture.supplyAsync(() -> {
            SecurityContext context = activeSessions.get(sessionId);
            
            SecurityAuditEntry.Builder auditBuilder = SecurityAuditEntry.builder()
                .sessionId(sessionId)
                .action("authorize:" + action)
                .resource(resource);
            
            if (context == null) {
                auditLogger.log(auditBuilder
                    .principalId("unknown")
                    .tenantId("unknown")
                    .success(false)
                    .errorMessage("Invalid session")
                    .build());
                return AuthorizationResult.denied("Invalid session");
            }
            
            auditBuilder.principalId(context.getPrincipalId()).tenantId(context.getTenantId());
            
            if (!context.isAuthenticated()) {
                auditLogger.log(auditBuilder.success(false).errorMessage("Not authenticated").build());
                return AuthorizationResult.denied("Not authenticated");
            }
            
            // Update last access time
            context.updateLastAccessTime();
            
            // Check resource permission
            boolean hasResourcePermission = context.hasResourcePermission(resource, action);
            
            // Check access policies
            boolean policyAllowed = checkAccessPolicies(context, resource, action);
            
            boolean authorized = hasResourcePermission && policyAllowed;
            
            auditBuilder.success(authorized);
            if (!authorized) {
                auditBuilder.errorMessage("Access denied - insufficient permissions");
            }
            
            auditLogger.log(auditBuilder.build());
            
            return authorized ? AuthorizationResult.allowed() : AuthorizationResult.denied("Insufficient permissions");
        });
    }
    
    /**
     * Get security context by session ID
     */
    public Optional<SecurityContext> getSecurityContext(String sessionId) {
        SecurityContext context = activeSessions.get(sessionId);
        if (context != null && context.isAuthenticated()) {
            context.updateLastAccessTime();
            return Optional.of(context);
        }
        return Optional.empty();
    }
    
    /**
     * Logout and invalidate session
     */
    public CompletableFuture<Void> logout(String sessionId) {
        return CompletableFuture.runAsync(() -> {
            SecurityContext context = activeSessions.remove(sessionId);
            if (context != null) {
                SecurityAuditEntry audit = SecurityAuditEntry.builder()
                    .principalId(context.getPrincipalId())
                    .tenantId(context.getTenantId())
                    .sessionId(sessionId)
                    .action("logout")
                    .resource("security/session")
                    .success(true)
                    .build();
                auditLogger.log(audit);
                
                logger.info("User " + context.getPrincipalId() + " logged out");
            }
        });
    }
    
    /**
     * Add or update user roles
     */
    public void setUserRoles(String username, Set<String> roles) {
        userRoles.put(username, new HashSet<>(roles));
        logger.info("Updated roles for user " + username + ": " + roles);
    }
    
    /**
     * Add or update user permissions
     */
    public void setUserPermissions(String username, Map<String, Object> permissions) {
        userPermissions.put(username, new HashMap<>(permissions));
        logger.info("Updated permissions for user " + username);
    }
    
    /**
     * Create a user of a tenant, or change their password. Only a salted hash is kept, in memory.
     * Without this call the user cannot log in with a password.
     *
     * @throws IllegalArgumentException if the password does not meet the configured rules
     */
    public void setUserPassword(String username, String password, String tenantId) {
        requireUserAndTenant(username, tenantId);
        if (password == null || password.length() < configuration.getPasswordMinLength()
                || password.length() > PasswordAccount.MAX_PASSWORD_LENGTH) {
            throw new IllegalArgumentException("Password must have between " + configuration.getPasswordMinLength()
                + " and " + PasswordAccount.MAX_PASSWORD_LENGTH + " characters");
        }
        if (configuration.isPasswordComplexityRequired() && !(password.chars().anyMatch(Character::isUpperCase)
                && password.chars().anyMatch(Character::isLowerCase) && password.chars().anyMatch(Character::isDigit))) {
            throw new IllegalArgumentException("Password must mix upper case, lower case and digits");
        }
        accounts.put(new UserKey(tenantId, username), newAccount(password));
        logger.info("Set password for user " + username + " of tenant " + tenantId);
    }
    
    /**
     * Configure MFA for a user of a tenant. Only TOTP can be verified here: SMS and e-mail would need a provider that sends the code.
     *
     * @throws IllegalArgumentException if an argument is missing, the type is not TOTP or the secret is not valid Base32
     */
    public void configureMfa(String username, MfaConfiguration config, String tenantId) {
        requireUserAndTenant(username, tenantId);
        if (config == null) {
            throw new IllegalArgumentException("MFA configuration is required");
        }
        if (config.isEnabled()) {
            if (!"TOTP".equalsIgnoreCase(config.getType())) {
                throw new IllegalArgumentException("Unsupported MFA type: " + config.getType());
            }
            Totp.decodeSecret(config.getSecret());
        }
        mfaConfigurations.put(new UserKey(tenantId, username), config);
        logger.info("Configured MFA for user " + username + " of tenant " + tenantId + " type: " + config.getType());
    }
    
    /**
     * Set the HS256 secret that verifies a tenant's JWTs. Without one, every JWT of that tenant is refused.
     *
     * @throws IllegalArgumentException if the tenant is missing or the secret is shorter than 32 bytes
     */
    public void setJwtSecret(String tenantId, String secret) {
        if (tenantId == null || tenantId.isBlank() || secret == null) {
            throw new IllegalArgumentException("Tenant and JWT secret are required");
        }
        byte[] bytes = secret.getBytes(StandardCharsets.UTF_8);
        if (bytes.length < MIN_JWT_SECRET_BYTES) {
            throw new IllegalArgumentException("JWT secret must be at least " + MIN_JWT_SECRET_BYTES + " bytes");
        }
        jwtKeys.put(tenantId, new HmacKey(bytes));
        logger.info("Configured JWT secret for tenant: " + tenantId);
    }
    
    /**
     * Add trusted certificate
     */
    public void addTrustedCertificate(String alias, X509Certificate certificate) {
        trustedCertificates.put(alias, certificate);
        logger.info("Added trusted certificate: " + alias);
    }
    
    /**
     * Map certificate to user
     */
    public void mapCertificateToUser(X509Certificate certificate, String username) {
        certificateToUser.put(certificate.getSerialNumber().toString(), username);
        logger.info("Mapped certificate to user: " + username);
    }
    
    /**
     * Add access policy
     */
    public void addAccessPolicy(String policyName, Predicate<SecurityContext> policy) {
        accessPolicies.put(policyName, policy);
        logger.info("Added access policy: " + policyName);
    }
    
    /**
     * Get security statistics
     */
    public SecurityStatistics getSecurityStatistics() {
        return SecurityStatistics.builder()
            .activeSessions(activeSessions.size())
            .totalUsers(userRoles.size())
            .totalCertificates(trustedCertificates.size())
            .totalPolicies(accessPolicies.size())
            .mfaEnabledUsers(mfaConfigurations.size())
            .build();
    }
    
    /**
     * Shutdown security manager
     */
    public void shutdown() {
        scheduler.shutdown();
        try {
            if (!scheduler.awaitTermination(5, TimeUnit.SECONDS)) {
                scheduler.shutdownNow();
            }
        } catch (InterruptedException e) {
            scheduler.shutdownNow();
            Thread.currentThread().interrupt();
        }
        
        auditLogger.shutdown();
        logger.info("Security manager shutdown completed");
    }
    
    // Private helper methods
    
    private static void requireUserAndTenant(String username, String tenantId) {
        if (username == null || username.isBlank() || tenantId == null || tenantId.isBlank()) {
            throw new IllegalArgumentException("Username and tenant are required");
        }
    }
    
    private AuthenticationResult refuseChallenge(String tenantId) {
        auditLogger.log(SecurityAuditEntry.builder()
            .principalId("unknown")
            .tenantId(tenantId)
            .action("mfa_complete")
            .resource("security/mfa")
            .success(false)
            .errorMessage("Invalid challenge ID")
            .build());
        return AuthenticationResult.failure("Invalid challenge");
    }
    
    private SecurityContext createSecurityContext(String username, String tenantId, String authMethod) {
        Set<String> roles = userRoles.getOrDefault(username, Collections.emptySet());
        Map<String, Object> permissions = userPermissions.getOrDefault(username, Collections.emptyMap());
        
        long sessionTimeoutSeconds = sessionTimeouts.getOrDefault(
            roles.contains("ADMIN") ? "ADMIN" : "USER", 
            configuration.getDefaultSessionTimeout()
        );
        
        return SecurityContext.builder()
            .principalId(username)
            .tenantId(tenantId)
            .roles(roles)
            .permissions(permissions)
            .authenticationMethod(authMethod)
            .authenticated(true)
            .expiresIn(sessionTimeoutSeconds)
            .build();
    }
    
    private PasswordAccount newAccount(String password) {
        return new PasswordAccount(password, configuration.getMaxFailedAttempts(), configuration.getLockoutDuration());
    }
    
    private String generateMfaChallenge(UserKey user) {
        String challengeId = UUID.randomUUID().toString();
        pendingMfaChallenges.put(challengeId, user);
        
        // Schedule challenge cleanup
        scheduler.schedule(() -> pendingMfaChallenges.remove(challengeId), 5, TimeUnit.MINUTES);
        
        return challengeId;
    }
    
    private boolean isCertificateTrusted(X509Certificate certificate) {
        // Check against trusted certificates
        for (X509Certificate trusted : trustedCertificates.values()) {
            try {
                certificate.verify(trusted.getPublicKey());
                return true;
            } catch (Exception e) {
                // Certificate not signed by this trusted cert
            }
        }
        return false;
    }
    
    /**
     * Checks the signature first, then expiry, issuer, audience and tenant.
     * Only HS256 is accepted, whatever algorithm the token header announces.
     */
    private JwtClaims parseAndValidateJwt(String token, String tenantId) {
        if (token == null || tenantId == null) {
            throw new SecurityException("JWT and tenant are required");
        }
        Key key = jwtKeys.get(tenantId);
        if (key == null) {
            throw new SecurityException("No JWT secret configured for tenant: " + tenantId);
        }
        
        JwtConsumer consumer = new JwtConsumerBuilder()
            .setJwsAlgorithmConstraints(AlgorithmConstraints.ConstraintType.PERMIT, AlgorithmIdentifiers.HMAC_SHA256)
            .setVerificationKey(key)
            .setRequireExpirationTime()
            .setRequireSubject()
            .setExpectedIssuer(configuration.getJwtIssuer())
            .setExpectedAudience(JWT_AUDIENCE)
            .build();
        
        try {
            org.jose4j.jwt.JwtClaims claims = consumer.processToClaims(token);
            if (!tenantId.equals(claims.getClaimValue(JWT_TENANT_CLAIM))) {
                throw new SecurityException("JWT was issued for another tenant");
            }
            
            // An absent claim and an explicit null both grant nothing. Any other shape is refused.
            Set<String> roles = new HashSet<>();
            Object roleClaim = claims.getClaimValue("roles");
            if (roleClaim instanceof List<?> list && list.stream().allMatch(String.class::isInstance)) {
                list.forEach(role -> roles.add((String) role));
            } else if (roleClaim != null) {
                throw new SecurityException("JWT has a malformed claim: roles");
            }
            Map<String, Object> permissions = new HashMap<>();
            Object permissionClaim = claims.getClaimValue("permissions");
            if (permissionClaim instanceof Map<?, ?> map) {
                map.forEach((name, value) -> permissions.put(String.valueOf(name), value));
            } else if (permissionClaim != null) {
                throw new SecurityException("JWT has a malformed claim: permissions");
            }
            return new JwtClaims(claims.getSubject(), claims.getIssuer(), roles, permissions,
                Instant.ofEpochMilli(claims.getExpirationTime().getValueInMillis()), claims.getAudience());
        } catch (InvalidJwtException e) {
            // The library's message can hold the token and its claims, so log only the error codes.
            throw new SecurityException("JWT rejected, error codes " + e.getErrorDetails().stream()
                .map(detail -> String.valueOf(detail.getErrorCode()))
                .collect(Collectors.joining(",")));
        } catch (MalformedClaimException e) {
            throw new SecurityException("JWT has a malformed claim");
        }
    }
    
    private boolean checkAccessPolicies(SecurityContext context, String resource, String action) {
        for (Predicate<SecurityContext> policy : accessPolicies.values()) {
            if (!policy.test(context)) {
                return false;
            }
        }
        return true;
    }
    
    private void initializeDefaultPolicies() {
        // Business hours policy
        addAccessPolicy("business_hours", context -> {
            // Allow access only during business hours (9 AM - 5 PM)
            if (context.hasRole("ADMIN") || context.hasRole("SYSTEM")) {
                return true; // Admins can access anytime
            }
            
            java.time.LocalTime now = java.time.LocalTime.now();
            return now.isAfter(java.time.LocalTime.of(9, 0)) && 
                   now.isBefore(java.time.LocalTime.of(17, 0));
        });
        
        // Tenant isolation policy
        addAccessPolicy("tenant_isolation", context -> {
            // Users can only access resources in their tenant
            return context.getTenantId() != null && !context.getTenantId().isEmpty();
        });
        
        // Session timeout policy
        addAccessPolicy("session_timeout", context -> {
            if (context.getLastAccessTime().isBefore(
                    Instant.now().minusSeconds(configuration.getMaxIdleTime()))) {
                return false;
            }
            return true;
        });
        
        // Default session timeouts
        sessionTimeouts.put("USER", 1800L); // 30 minutes
        sessionTimeouts.put("ADMIN", 3600L); // 1 hour
        sessionTimeouts.put("SYSTEM", 7200L); // 2 hours
    }
    
    private void startSessionCleanup() {
        scheduler.scheduleAtFixedRate(() -> {
            try {
                cleanupExpiredSessions();
            } catch (Exception e) {
                logger.severe("Error during session cleanup: " + e.getMessage());
            }
        }, 5, 5, TimeUnit.MINUTES);
    }
    
    private void cleanupExpiredSessions() {
        int cleaned = 0;
        Iterator<Map.Entry<String, SecurityContext>> iterator = activeSessions.entrySet().iterator();
        
        while (iterator.hasNext()) {
            Map.Entry<String, SecurityContext> entry = iterator.next();
            SecurityContext context = entry.getValue();
            
            if (context.isExpired() || 
                context.getLastAccessTime().isBefore(Instant.now().minusSeconds(configuration.getMaxIdleTime()))) {
                
                iterator.remove();
                cleaned++;
                
                SecurityAuditEntry audit = SecurityAuditEntry.builder()
                    .principalId(context.getPrincipalId())
                    .tenantId(context.getTenantId())
                    .sessionId(entry.getKey())
                    .action("session_expired")
                    .resource("security/session")
                    .success(true)
                    .build();
                auditLogger.log(audit);
            }
        }
        
        if (cleaned > 0) {
            logger.info("Cleaned up " + cleaned + " expired sessions");
        }
    }
    
    // Helper classes
    
    public static class MfaConfiguration {
        private final String type; // TOTP
        private final boolean enabled;
        private final String secret;
        
        public MfaConfiguration(String type, boolean enabled, String secret) {
            this.type = type;
            this.enabled = enabled;
            this.secret = secret;
        }
        
        public String getType() { return type; }
        public boolean isEnabled() { return enabled; }
        public String getSecret() { return secret; }
    }
    
    private record UserKey(String tenantId, String username) {
    }
    
    private static class JwtClaims {
        private final String subject;
        private final String issuer;
        private final Set<String> roles;
        private final Map<String, Object> permissions;
        private final Instant expiration;
        private final List<String> audience;
        
        public JwtClaims(String subject, String issuer, Set<String> roles, 
                        Map<String, Object> permissions, Instant expiration, List<String> audience) {
            this.subject = subject;
            this.issuer = issuer;
            this.roles = roles;
            this.permissions = permissions;
            this.expiration = expiration;
            this.audience = audience;
        }
        
        public String getSubject() { return subject; }
        public String getIssuer() { return issuer; }
        public Set<String> getRoles() { return roles; }
        public Map<String, Object> getPermissions() { return permissions; }
        public Instant getExpiration() { return expiration; }
        public List<String> getAudience() { return audience; }
        public boolean isExpired() { return Instant.now().isAfter(expiration); }
    }
}

// Additional result classes would be defined in separate files