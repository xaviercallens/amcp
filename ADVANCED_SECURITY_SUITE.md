# AMCP v1.5 Enterprise Edition - Advanced Security Suite

## 🔒 Overview

The **Advanced Security Suite** authenticates users (password, TOTP, X.509 certificate, JWT), checks permissions and logs security events. This page describes what the code does; the end of the next section lists what it does not do.

## ✨ Enterprise Security Features

### 🔐 Multi-Factor Authentication (MFA)
- **TOTP Support** - Time-based One-Time Password authentication
- **Configurable Policies** - `requireMfa(true)` refuses users without MFA
- SMS, e-mail, hardware keys and backup codes are not implemented; `configureMfa` refuses them

### 📋 Certificate-Based Authentication (mTLS)
- **Dates and key usage** of the certificate are checked, and required extensions if you list them
- **Trust** - the certificate must be signed by a key added with `addTrustedCertificate`. Intermediate authorities are not followed
- **Certificate mapping** - `mapCertificateToUser` ties a certificate to a user by its serial number alone, which two authorities can both use

### 🎫 JWT Token Management
- **HS256 only**, with one secret of at least 32 bytes per tenant
- **Checked claims** - expiry, subject, issuer, audience `amcp`, and `tenant_id`
- **Roles and permissions** are read from the claims `roles` (a list of strings) and `permissions` (an object)

### 🛡️ Role-Based Access Control (RBAC)
- **Permissions** per resource and action (`resource:action`)
- **Policies** - `addAccessPolicy` adds a condition that every authorization must meet
- Roles and permissions follow the user name in every tenant. Passwords and MFA settings belong to one tenant

### 📊 Security Audit
- **Logging** - security events are logged as text or JSON, through an asynchronous queue

### ⏰ Session Management
- **Session timeouts** - absolute and idle

### 🚧 Not implemented
- Certificates: revocation (CRL/OCSP; `checkRevocation = true` reports "not revoked" without checking), full chain validation, smart cards
- JWT: issuing, refresh and rotation, algorithms other than HS256, encrypted tokens. `AdvancedSecurityManager` does not use OAuth2/OIDC
- Accounts, sessions and settings are kept in memory: lost at restart, not shared between servers
- Role hierarchies, policy templates, limits on concurrent sessions, device tracking, geographic restrictions
- SIEM connectors, compliance reports, threat detection
- `maxConcurrentSessions`, `auditEnabled`, `certificateAuthEnabled` and `jwtExpiration` are accepted by the configuration, but nothing applies them

## 📚 API Documentation

### Basic Security Setup

```java
// Create security configuration
SecurityConfiguration config = SecurityConfiguration.builder()
    .defaultSessionTimeout(3600) // 1 hour
    .maxIdleTime(900) // 15 minutes
    .requireMfa(true)
    .build();

// Initialize Advanced Security Manager
AdvancedSecurityManager securityManager = new AdvancedSecurityManager(config);

// Setup user roles and permissions
securityManager.setUserRoles("john.doe", Set.of("USER", "DEVELOPER"));
securityManager.setUserPermissions("john.doe", Map.of(
    "event:publish", true,
    "event:subscribe", true,
    "agent:create", true,
    "agent:read", true,
    "project:deploy", false
));
```

### Password Authentication with MFA

```java
// Once: create the account. Only a salted hash is kept, in memory
securityManager.setUserPassword("admin", initialPassword, "tenant-1");

// Step 1: Initial authentication
CompletableFuture<AuthenticationResult> authFuture = 
    securityManager.authenticate("admin", password, "tenant-1");

AuthenticationResult result = authFuture.get();

if (result.isMfaRequired()) {
    // Step 2: Complete MFA challenge
    String challengeId = result.getMfaChallengeId();
    CompletableFuture<AuthenticationResult> mfaFuture = 
        securityManager.completeMfaAuthentication(challengeId, codeFromApp, "tenant-1");
    
    AuthenticationResult mfaResult = mfaFuture.get();
    if (mfaResult.isSuccess()) {
        SecurityContext context = mfaResult.getSecurityContext();
        System.out.println("Authenticated: " + context.getPrincipalId());
    }
}
```

### Certificate-Based Authentication (mTLS)

```java
// Load client certificate
X509Certificate clientCertificate = loadCertificateFromStore();

// Authenticate with certificate
CompletableFuture<AuthenticationResult> certAuthFuture = 
    securityManager.authenticateWithCertificate(clientCertificate, "tenant-1");

AuthenticationResult result = certAuthFuture.get();
if (result.isSuccess()) {
    SecurityContext context = result.getSecurityContext();
    System.out.println("Certificate authentication successful");
    System.out.println("Subject: " + context.getSecurityMetadata("certificate_subject"));
    System.out.println("Serial: " + context.getSecurityMetadata("certificate_serial"));
}

// Configure certificate validation
CertificateValidator validator = new CertificateValidator(
    Set.of("digitalSignature", "keyEncipherment", "clientAuth"), // allowed key usage
    Set.of("2.5.29.37"), // required extended key usage OID
    false, // revocation checking is not implemented
    300 // clock skew tolerance (5 minutes)
);
```

### JWT Token Authentication

```java
// Configure JWT authentication
// jwtSecret: at least 32 random bytes, read from your secret store, never written in the code
securityManager.setJwtSecret("tenant-1", jwtSecret);

// Authenticate with JWT token
String jwtToken = "eyJhbGciOiJIUzI1NiIsInR5cCI6IkpXVCJ9...";
CompletableFuture<AuthenticationResult> jwtAuthFuture = 
    securityManager.authenticateWithJwt(jwtToken, "tenant-1");

AuthenticationResult result = jwtAuthFuture.get();
if (result.isSuccess()) {
    SecurityContext context = result.getSecurityContext();
    System.out.println("JWT authentication successful");
    System.out.println("Issuer: " + context.getSecurityMetadata("jwt_issuer"));
    System.out.println("Audience: " + context.getSecurityMetadata("jwt_audience"));
}
```

### Authorization and Access Control

```java
// Get security context
Optional<SecurityContext> contextOpt = securityManager.getSecurityContext(sessionId);
if (contextOpt.isPresent()) {
    SecurityContext context = contextOpt.get();
    
    // Check specific permissions
    boolean canPublish = context.hasPermission("event:publish");
    boolean canAdmin = context.hasResourcePermission("system", "admin");
    
    // Check roles
    boolean isAdmin = context.hasRole("ADMIN");
    boolean hasAnyRole = context.hasAnyRole("USER", "DEVELOPER", "ADMIN");
    
    // Authorize specific actions
    CompletableFuture<AuthorizationResult> authzFuture = 
        securityManager.authorize(sessionId, "project", "deploy");
    
    AuthorizationResult authzResult = authzFuture.get();
    if (authzResult.isAllowed()) {
        System.out.println("Authorization granted");
    } else {
        System.out.println("Access denied: " + authzResult.getReason());
    }
}
```

### Security Audit Logging

```java
// Create audit entry
SecurityAuditEntry auditEntry = SecurityAuditEntry.builder()
    .principalId("john.doe")
    .tenantId("tenant-1")
    .sessionId("session-123")
    .action("data_access")
    .resource("sensitive/customer_data")
    .success(true)
    .ipAddress("192.168.1.100")
    .userAgent("AMCP-Client/1.5")
    .duration(250) // milliseconds
    .metadata("record_count", "150")
    .build();

// Log the audit entry
SecurityAuditLogger auditLogger = new SecurityAuditLogger();
auditLogger.log(auditEntry);

// Get structured log formats
String logEntry = auditEntry.toLogEntry(); // Human-readable
String jsonEntry = auditEntry.toJson(); // Machine-readable

// Check audit entry properties
AuditSeverity severity = auditEntry.getSeverity();
boolean isViolation = auditEntry.isSecurityViolation();
boolean isHighRisk = auditEntry.isHighRiskOperation();
```

### Dynamic Security Policies

```java
// Add custom security policy
securityManager.addAccessPolicy("business_hours", context -> {
    LocalTime now = LocalTime.now();
    boolean businessHours = now.isAfter(LocalTime.of(9, 0)) && 
                           now.isBefore(LocalTime.of(17, 0));
    
    // Admins can access anytime
    if (context.hasRole("ADMIN")) {
        return true;
    }
    
    return businessHours;
});

// Add geographic restriction policy
securityManager.addAccessPolicy("geographic_restriction", context -> {
    String userLocation = context.getAttribute("location");
    Set<String> allowedRegions = Set.of("US", "EU", "CANADA");
    
    return userLocation != null && allowedRegions.contains(userLocation);
});

// Add session security policy
securityManager.addAccessPolicy("session_security", context -> {
    // Require recent authentication for sensitive operations
    long lastAuthTime = Long.parseLong(
        context.getAttribute("last_auth_time", "0"));
    long currentTime = System.currentTimeMillis() / 1000;
    
    return (currentTime - lastAuthTime) < 1800; // 30 minutes
});
```

### Session Management

```java
// Manage sessions
SecurityContext context = securityManager.getSecurityContext(sessionId).orElse(null);
if (context != null) {
    // Check session validity
    boolean isValid = context.isAuthenticated() && !context.isExpired();
    
    // Update last access time
    context.updateLastAccessTime();
    
    // Check session metadata
    Instant created = context.getCreatedAt();
    Instant expires = context.getExpiresAt();
    Instant lastAccess = context.getLastAccessTime();
    
    System.out.println("Session created: " + created);
    System.out.println("Session expires: " + expires);
    System.out.println("Last access: " + lastAccess);
}

// Logout and cleanup
securityManager.logout(sessionId).thenRun(() -> {
    System.out.println("Session terminated and cleaned up");
});
```

## 🔧 Configuration Guide

### Security Configuration

```java
SecurityConfiguration config = SecurityConfiguration.builder()
    // Session settings
    .defaultSessionTimeout(3600) // 1 hour default
    .maxIdleTime(1800) // 30 minutes max idle
    
    // Authentication settings
    .requireMfa(true) // Require MFA for all users
    .passwordMinLength(12) // Minimum password length
    .passwordComplexityRequired(true) // Require complex passwords
    
    // Security policies
    .maxFailedAttempts(3) // Max failed login attempts
    .lockoutDuration(900) // 15 minute lockout
    
    // JWT settings
    .jwtIssuer("amcp-security") // JWT issuer
    .build();
```

### MFA Configuration

```java
// Configure TOTP MFA for user
AdvancedSecurityManager.MfaConfiguration totpConfig = 
    new AdvancedSecurityManager.MfaConfiguration("TOTP", true, Totp.newSecret());
securityManager.configureMfa("admin", totpConfig, "tenant-1");
```

### Certificate Configuration

```java
// Add trusted certificate authority
X509Certificate rootCA = loadRootCACertificate();
securityManager.addTrustedCertificate("RootCA", rootCA);

// Map certificate to user
X509Certificate userCert = loadUserCertificate();
securityManager.mapCertificateToUser(userCert, "john.doe");

// Configure certificate validator
CertificateValidator validator = new CertificateValidator(
    Set.of("digitalSignature", "keyEncipherment"), // Required key usages
    Set.of("2.5.29.37"), // Required extensions (Extended Key Usage)
    false, // Revocation checking is not implemented
    300 // Clock skew tolerance (5 minutes)
);
```

## 🔒 Security Best Practices

### Authentication Best Practices

1. **Strong Password Policies**
   - Minimum 12 characters
   - Require uppercase, lowercase, numbers, and special characters
   - Prevent password reuse
   - Regular password rotation

2. **Multi-Factor Authentication**
   - Enable MFA for all administrative accounts
   - Use TOTP applications (Google Authenticator, Authy)

3. **Certificate Management**
   - Use strong key sizes (RSA 2048+ or ECC P-256+)
   - Regular certificate rotation
   - Proper certificate chain validation
   - Monitor certificate expiration dates

### Authorization Best Practices

1. **Principle of Least Privilege**
   - Grant minimum required permissions
   - Regular permission audits
   - Time-bounded elevated privileges
   - Separation of duties

2. **Role Management**
   - Define clear role hierarchies
   - Avoid overly broad roles
   - Regular role-to-user mapping reviews
   - Document role responsibilities

### Session Management Best Practices

1. **Session Security**
   - Secure session token generation
   - Session fixation protection
   - Proper session invalidation
   - Monitor concurrent sessions

2. **Timeout Configuration**
   - Short timeouts for sensitive operations
   - Idle timeout enforcement
   - Grace period for user activity
   - Automatic cleanup of expired sessions

### Audit and Monitoring Best Practices

1. **Comprehensive Logging**
   - Log all authentication attempts
   - Record authorization decisions
   - Track administrative actions
   - Monitor failed access attempts

2. **Real-time Monitoring**
   - Set up security alerts
   - Monitor for suspicious patterns
   - Automated threat detection
   - Integration with SIEM systems

## 📊 Security Metrics and Monitoring

### Key Security Metrics

```java
SecurityStatistics stats = securityManager.getSecurityStatistics();

System.out.println("Security Health Dashboard:");
System.out.println("========================");
System.out.println("Active Sessions: " + stats.getActiveSessions());
System.out.println("Total Users: " + stats.getTotalUsers());
System.out.println("MFA Adoption: " + stats.getMfaAdoptionRate() + "%");
System.out.println("Certificate Count: " + stats.getTotalCertificates());
System.out.println("Active Policies: " + stats.getTotalPolicies());
```

### Health Checks

```java
// Audit logger health check
boolean auditHealthy = auditLogger.isHealthy();

// Detailed health information
Map<String, Object> healthInfo = Map.of(
    "audit_logger", auditHealthy,
    "active_sessions", stats.getActiveSessions(),
    "queue_size", auditLogger.getQueueSize()
);
```

### Alerting Rules

1. **High Priority Alerts**
   - Multiple failed authentication attempts
   - Privilege escalation attempts
   - Unusual access patterns
   - Certificate validation failures

2. **Medium Priority Alerts**
   - High number of concurrent sessions
   - Long-running sessions
   - Geographic anomalies
   - Policy violations

3. **Low Priority Alerts**
   - Session timeout warnings
   - Certificate expiration notices
   - Configuration changes
   - Performance degradation

## 🧪 Testing and Validation

### Security Testing

```java
@Test
public void testPasswordAuthentication() {
    AdvancedSecurityManager security = new AdvancedSecurityManager(testConfig());
    security.setUserPassword("testuser", "SecurePass123", "tenant-1");
    
    // Test successful authentication
    AuthenticationResult result = security.authenticate(
        "testuser", "SecurePass123", "tenant-1").get();
    assertTrue(result.isSuccess());
    
    // Test failed authentication
    AuthenticationResult failResult = security.authenticate(
        "testuser", "WrongPassword", "tenant-1").get();
    assertFalse(failResult.isSuccess());
}

@Test
public void testRbacAuthorization() {
    // Setup test context
    SecurityContext context = SecurityContext.builder()
        .principalId("testuser")
        .tenantId("tenant-1")
        .roles("USER")
        .permission("event:publish", true)
        .permission("admin:access", false)
        .build();
    
    // Test permissions
    assertTrue(context.hasPermission("event:publish"));
    assertFalse(context.hasPermission("admin:access"));
}
```

## 🚨 Security Incident Response

### Incident Types

1. **Authentication Failures**
   - Brute force attacks
   - Credential stuffing
   - Account lockouts

2. **Authorization Violations**
   - Privilege escalation attempts
   - Unauthorized access
   - Policy bypasses

3. **Session Attacks**
   - Session hijacking
   - Session fixation
   - Concurrent session abuse

### Response Procedures

1. **Immediate Response**
   - Lock compromised accounts
   - Invalidate suspicious sessions
   - Enable additional logging
   - Alert security team

2. **Investigation**
   - Analyze audit logs
   - Identify attack patterns
   - Assess impact scope
   - Collect evidence

3. **Recovery**
   - Reset compromised credentials
   - Update security policies
   - Patch vulnerabilities
   - Restore normal operations
