package com.phantom.CodeReviewer.service;

import io.jsonwebtoken.Claims;
import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.security.Keys;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Service;
import org.springframework.web.client.RestTemplate;

import javax.crypto.SecretKey;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.Date;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

@Service
public class AuthService {

    private static final SecureRandom SECURE_RANDOM = new SecureRandom();

    // In-memory thread-safe storage for OTPs: email -> OtpRecord
    private final Map<String, OtpRecord> otpStore = new ConcurrentHashMap<>();

    private final SecretKey secretKey;
    private final long tokenValidityMs = 1000L * 60 * 60 * 24; // 24 hours
    private final org.springframework.mail.javamail.JavaMailSender mailSender;

    @Value("${spring.mail.username:}")
    private String mailFrom;

    @Value("${spring.mail.password:}")
    private String mailPassword;

    @Value("${brevo.api.key:${BREVO_API_KEY:}}")
    private String brevoApiKey;

    @Value("${brevo.sender.email:${BREVO_SENDER_EMAIL:}}")
    private String brevoSenderEmail;

    @Value("${brevo.sender.name:${BREVO_SENDER_NAME:Phantom Code Reviewer}}")
    private String brevoSenderName;

    @Autowired(required = false)
    private RestTemplate restTemplate;

    public AuthService(
            @Value("${app.jwt.secret:${APP_JWT_SECRET:}}") String jwtSecret,
            @org.springframework.beans.factory.annotation.Autowired(required = false) org.springframework.mail.javamail.JavaMailSender mailSender
    ) {
        if (jwtSecret == null || jwtSecret.trim().length() < 32) {
            throw new IllegalStateException(
                    "CRITICAL SECURITY CONFIGURATION ERROR: 'app.jwt.secret' (or environment variable 'APP_JWT_SECRET') " +
                    "is required and must be at least 32 characters (256 bits). Application startup aborted."
            );
        }
        this.secretKey = Keys.hmacShaKeyFor(jwtSecret.trim().getBytes(StandardCharsets.UTF_8));
        this.mailSender = mailSender;
    }

    /**
     * Helper to extract and validate user email (subject) from Authorization: Bearer token header.
     * Returns null if missing or invalid.
     */
    public String extractEmailFromAuthHeader(String authHeader) {
        if (authHeader == null || !authHeader.startsWith("Bearer ")) {
            return null;
        }
        try {
            String token = authHeader.substring(7).trim();
            Claims claims = validateToken(token);
            return claims.getSubject() != null ? claims.getSubject().toLowerCase().trim() : null;
        } catch (Exception e) {
            return null;
        }
    }

    public record OtpRecord(String otp, long expiryTimeMillis) {}

    /**
     * Generates a 6-digit OTP, sends verification email (Brevo API or SMTP), and stores in memory (5 mins expiry).
     */
    public String generateAndSendOtp(String email) {
        String normalizedEmail = email.toLowerCase().trim();
        int randomPin = 100000 + SECURE_RANDOM.nextInt(900000);
        String otp = String.valueOf(randomPin);
        long expiry = System.currentTimeMillis() + (5 * 60 * 1000L); // 5 minutes

        otpStore.put(normalizedEmail, new OtpRecord(otp, expiry));

        try {
            sendOtpEmail(normalizedEmail, otp);
        } catch (RuntimeException ex) {
            otpStore.remove(normalizedEmail);
            throw ex;
        }

        return otp;
    }

    private void sendOtpEmail(String recipientEmail, String otp) {
        String htmlBody = buildOtpHtml(otp);
        String subject = "Your PCR Verification Code: " + otp;

        // 1. Prefer Brevo Transactional Email HTTPS API when configured (works on Render free tier where SMTP ports are blocked)
        if (brevoApiKey != null && !brevoApiKey.isBlank()) {
            if (brevoSenderEmail == null || brevoSenderEmail.isBlank()) {
                System.err.println("--> [PCR-MAIL-ERROR] BREVO_SENDER_EMAIL is missing while BREVO_API_KEY is set.");
                throw new IllegalStateException("Verification email service is not configured properly.");
            }
            try {
                RestTemplate client = restTemplate != null ? restTemplate : new RestTemplate();
                HttpHeaders headers = new HttpHeaders();
                headers.set("api-key", brevoApiKey.trim());
                headers.setAccept(List.of(MediaType.APPLICATION_JSON));
                headers.setContentType(MediaType.APPLICATION_JSON);

                String senderName = (brevoSenderName != null && !brevoSenderName.isBlank())
                        ? brevoSenderName.trim()
                        : "Phantom Code Reviewer";

                Map<String, Object> payload = Map.of(
                        "sender", Map.of(
                                "name", senderName,
                                "email", brevoSenderEmail.trim()
                        ),
                        "to", List.of(Map.of("email", recipientEmail)),
                        "subject", subject,
                        "htmlContent", htmlBody
                );

                client.postForEntity("https://api.brevo.com/v3/smtp/email", new HttpEntity<>(payload, headers), Map.class);
                System.out.println("--> [PCR-MAIL] Successfully dispatched OTP email via Brevo to: " + recipientEmail);
                return;
            } catch (Exception e) {
                System.err.println("--> [PCR-MAIL-ERROR] Brevo API failed for " + recipientEmail + ": " + e.getClass().getSimpleName());
                throw new IllegalStateException("Unable to send verification code right now. Please try again later.", e);
            }
        }

        // 2. Fallback to Spring JavaMailSender (Gmail SMTP)
        if (mailSender == null || mailFrom == null || mailFrom.isBlank() || mailPassword == null || mailPassword.isBlank()) {
            throw new IllegalStateException("Verification email service is not configured right now.");
        }

        try {
            jakarta.mail.internet.MimeMessage message = mailSender.createMimeMessage();
            org.springframework.mail.javamail.MimeMessageHelper helper =
                    new org.springframework.mail.javamail.MimeMessageHelper(message, true, "UTF-8");

            helper.setFrom(mailFrom.trim(), "Phantom Code Reviewer (PCR)");
            helper.setTo(recipientEmail);
            helper.setSubject(subject);
            helper.setText(htmlBody, true);

            mailSender.send(message);
            System.out.println("--> [PCR-MAIL] Successfully dispatched OTP email via SMTP to: " + recipientEmail);
        } catch (Exception e) {
            System.err.println("--> [PCR-MAIL-ERROR] Failed to send SMTP email to " + recipientEmail + ": " + e.getClass().getSimpleName());
            throw new IllegalStateException("Unable to send verification code right now. Please try again later.", e);
        }
    }

    private String buildOtpHtml(String otp) {
        return """
                <!DOCTYPE html>
                <html>
                <head>
                  <meta charset="utf-8">
                  <style>
                    body { font-family: -apple-system, BlinkMacSystemFont, 'Segoe UI', Roboto, Helvetica, Arial, sans-serif; background-color: #0b0f17; color: #e2e8f0; margin: 0; padding: 24px; }
                    .card { max-width: 480px; margin: 0 auto; background: #111827; border: 1px solid #1f2937; border-radius: 10px; padding: 32px; box-shadow: 0 4px 20px rgba(0,0,0,0.4); }
                    .header { text-align: center; margin-bottom: 24px; }
                    .logo { font-size: 20px; font-weight: 700; color: #f9fafb; letter-spacing: 2.5px; }
                    .title { font-size: 16px; color: #9ca3af; margin-top: 8px; font-weight: 500; }
                    .text { font-size: 14px; color: #9ca3af; line-height: 1.6; margin-bottom: 20px; }
                    .otp-box { background: #1f2937; border: 1px solid #374151; border-radius: 8px; padding: 18px; text-align: center; margin-bottom: 24px; }
                    .otp { font-family: 'SFMono-Regular', Consolas, 'Liberation Mono', Menlo, Courier, monospace; font-size: 32px; font-weight: 700; letter-spacing: 8px; color: #ffffff; }
                    .footer { font-size: 11px; color: #6b7280; text-align: center; border-top: 1px solid #1f2937; padding-top: 16px; margin-top: 12px; }
                  </style>
                </head>
                <body>
                  <div class="card">
                    <div class="header">
                      <div class="logo">PHANTOM CODE REVIEWER</div>
                      <div class="title">Verify Your Email Address</div>
                    </div>
                    <p class="text">Hello,</p>
                    <p class="text">Welcome to PCR. Please use the 6-digit verification code below to complete your registration. This code will expire in <strong>5 minutes</strong>.</p>
                    <div class="otp-box">
                      <span class="otp">%s</span>
                    </div>
                    <p class="text">If you did not request this verification code, please ignore this email.</p>
                    <div class="footer">
                      &copy; 2026 Phantom Code Reviewer (PCR). Automated Invariant & Security Auditing.
                    </div>
                  </div>
                </body>
                </html>
                """.formatted(otp);
    }

    /**
     * Verifies provided OTP against stored record.
     */
    public boolean verifyOtp(String email, String inputOtp) {
        String key = email.toLowerCase().trim();
        OtpRecord record = otpStore.get(key);
        if (record == null) {
            return false;
        }
        if (System.currentTimeMillis() > record.expiryTimeMillis()) {
            otpStore.remove(key);
            return false;
        }
        boolean matches = record.otp().equals(inputOtp.trim());
        if (matches) {
            otpStore.remove(key); // invalidate once used
        }
        return matches;
    }

    /**
     * Issues a standard signed HMAC SHA-256 JWT for authenticated users.
     */
    public String generateUserToken(String email, String role) {
        long now = System.currentTimeMillis();
        return Jwts.builder()
                .setSubject(email)
                .claim("role", role)
                .setIssuedAt(new Date(now))
                .setExpiration(new Date(now + tokenValidityMs))
                .signWith(secretKey)
                .compact();
    }

    /**
     * Issues a short-lived (10 mins) signed HMAC SHA-256 state token for OAuth CSRF protection.
     */
    public String generateOAuthState(String email) {
        long now = System.currentTimeMillis();
        return Jwts.builder()
                .setSubject(email.toLowerCase().trim())
                .claim("type", "oauth_state")
                .setIssuedAt(new Date(now))
                .setExpiration(new Date(now + 10 * 60 * 1000L)) // 10 minutes validity
                .signWith(secretKey)
                .compact();
    }

    /**
     * Validates OAuth state token against expected user email.
     */
    public boolean validateOAuthState(String stateToken, String expectedEmail) {
        if (stateToken == null || stateToken.isBlank()) {
            return false;
        }
        try {
            Claims claims = Jwts.parserBuilder()
                    .setSigningKey(secretKey)
                    .build()
                    .parseClaimsJws(stateToken.trim())
                    .getBody();
            return "oauth_state".equals(claims.get("type")) &&
                    expectedEmail != null &&
                    expectedEmail.equalsIgnoreCase(claims.getSubject());
        } catch (Exception e) {
            return false;
        }
    }

    /**
     * Validates that an OAuth state token was signed by PCR and has not expired,
     * returning the subject (e.g. email or "anonymous_login") if valid, or null if invalid.
     */
    public String validateAnyOAuthState(String stateToken) {
        if (stateToken == null || stateToken.isBlank()) {
            return null;
        }
        try {
            Claims claims = Jwts.parserBuilder()
                    .setSigningKey(secretKey)
                    .build()
                    .parseClaimsJws(stateToken.trim())
                    .getBody();
            if ("oauth_state".equals(claims.get("type"))) {
                return claims.getSubject();
            }
            return null;
        } catch (Exception e) {
            return null;
        }
    }

    /**
     * Validates JWT token and extracts claims.
     */
    public Claims validateToken(String token) {
        return Jwts.parserBuilder()
                .setSigningKey(secretKey)
                .build()
                .parseClaimsJws(token)
                .getBody();
    }
}
