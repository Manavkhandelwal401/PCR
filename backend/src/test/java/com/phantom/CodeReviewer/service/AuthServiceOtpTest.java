package com.phantom.CodeReviewer.service;

import com.phantom.CodeReviewer.controller.AuthController;
import com.phantom.CodeReviewer.dto.AuthResponse;
import com.phantom.CodeReviewer.dto.SignUpInitRequest;
import com.phantom.CodeReviewer.repository.UserRepository;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestTemplate;

import java.util.Map;

import static org.hamcrest.Matchers.allOf;
import static org.hamcrest.Matchers.containsString;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.*;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withStatus;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

class AuthServiceOtpTest {

    private static final String TEST_JWT_SECRET = "0123456789abcdef0123456789abcdef0123456789abcdef";

    @Test
    void generateAndSendOtp_usesBrevoHttpsApiAndVerifiesOnce() {
        RestTemplate restTemplate = new RestTemplate();
        MockRestServiceServer mockServer = MockRestServiceServer.createServer(restTemplate);

        AuthService authService = new AuthService(TEST_JWT_SECRET, null);
        ReflectionTestUtils.setField(authService, "restTemplate", restTemplate);
        ReflectionTestUtils.setField(authService, "brevoApiKey", "xkeysib-test-secret-key");
        ReflectionTestUtils.setField(authService, "brevoSenderEmail", "noreply@pcr.dev");
        ReflectionTestUtils.setField(authService, "brevoSenderName", "PCR Security");

        mockServer.expect(requestTo("https://api.brevo.com/v3/smtp/email"))
                .andExpect(method(HttpMethod.POST))
                .andExpect(header("api-key", "xkeysib-test-secret-key"))
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
                .andExpect(content().string(allOf(
                        containsString("\"email\":\"noreply@pcr.dev\""),
                        containsString("\"name\":\"PCR Security\""),
                        containsString("\"email\":\"dev@example.com\""),
                        containsString("\"htmlContent\""),
                        containsString("Your PCR Verification Code:")
                )))
                .andRespond(withSuccess("{\"messageId\":\"<msg-123>\"}", MediaType.APPLICATION_JSON));

        String otp = authService.generateAndSendOtp("Dev@Example.com ");
        mockServer.verify();

        assertNotNull(otp);
        assertTrue(otp.matches("^\\d{6}$"), "OTP must be 6 digits");
        assertTrue(authService.verifyOtp("dev@example.com", otp), "Valid OTP should verify");
        assertFalse(authService.verifyOtp("dev@example.com", otp), "OTP must be invalidated after single use");
    }

    @Test
    void verifyOtp_rejectsExpiredOtp() {
        AuthService authService = new AuthService(TEST_JWT_SECRET, null);
        @SuppressWarnings("unchecked")
        Map<String, AuthService.OtpRecord> otpStore =
                (Map<String, AuthService.OtpRecord>) ReflectionTestUtils.getField(authService, "otpStore");
        assertNotNull(otpStore);

        otpStore.put("expired@example.com", new AuthService.OtpRecord("123456", System.currentTimeMillis() - 1000L));

        assertFalse(authService.verifyOtp("expired@example.com", "123456"));
        assertFalse(otpStore.containsKey("expired@example.com"));
    }

    @Test
    void generateAndSendOtp_hidesProviderErrorAndApiKeyOnFailure() {
        RestTemplate restTemplate = new RestTemplate();
        MockRestServiceServer mockServer = MockRestServiceServer.createServer(restTemplate);

        AuthService authService = new AuthService(TEST_JWT_SECRET, null);
        ReflectionTestUtils.setField(authService, "restTemplate", restTemplate);
        ReflectionTestUtils.setField(authService, "brevoApiKey", "xkeysib-secret-should-never-leak");
        ReflectionTestUtils.setField(authService, "brevoSenderEmail", "noreply@pcr.dev");
        ReflectionTestUtils.setField(authService, "brevoSenderName", "PCR");

        mockServer.expect(requestTo("https://api.brevo.com/v3/smtp/email"))
                .andExpect(method(HttpMethod.POST))
                .andRespond(withStatus(HttpStatus.UNAUTHORIZED)
                        .contentType(MediaType.APPLICATION_JSON)
                        .body("{\"code\":\"unauthorized\",\"message\":\"Key not found xkeysib-secret-should-never-leak\"}"));

        IllegalStateException ex = assertThrows(
                IllegalStateException.class,
                () -> authService.generateAndSendOtp("fail@example.com")
        );
        mockServer.verify();

        assertFalse(ex.getMessage().contains("xkeysib-secret-should-never-leak"));
        assertFalse(ex.getMessage().contains("Key not found"));
        assertFalse(ex.getMessage().toLowerCase().contains("brevo"));

        @SuppressWarnings("unchecked")
        Map<String, AuthService.OtpRecord> otpStore =
                (Map<String, AuthService.OtpRecord>) ReflectionTestUtils.getField(authService, "otpStore");
        assertNotNull(otpStore);
        assertFalse(otpStore.containsKey("fail@example.com"), "Failed delivery must clear stored OTP");
    }

    @Test
    void sendSignUpOtp_controllerNeverExposesRawProviderError() {
        RestTemplate restTemplate = new RestTemplate();
        MockRestServiceServer mockServer = MockRestServiceServer.createServer(restTemplate);

        AuthService authService = new AuthService(TEST_JWT_SECRET, null);
        ReflectionTestUtils.setField(authService, "restTemplate", restTemplate);
        ReflectionTestUtils.setField(authService, "brevoApiKey", "xkeysib-secret-should-never-leak");
        ReflectionTestUtils.setField(authService, "brevoSenderEmail", "noreply@pcr.dev");

        mockServer.expect(requestTo("https://api.brevo.com/v3/smtp/email"))
                .andRespond(withStatus(HttpStatus.BAD_REQUEST)
                        .contentType(MediaType.APPLICATION_JSON)
                        .body("{\"message\":\"raw provider failure detail\"}"));

        UserRepository userRepository = mock(UserRepository.class);
        when(userRepository.existsByEmail("newuser@example.com")).thenReturn(false);

        AuthController controller = new AuthController(
                userRepository,
                authService,
                new BCryptPasswordEncoder(),
                restTemplate
        );

        ResponseEntity<AuthResponse> response = controller.sendSignUpOtp(
                new SignUpInitRequest("newuser@example.com", "StrongPass123")
        );
        mockServer.verify();

        assertEquals(HttpStatus.SERVICE_UNAVAILABLE, response.getStatusCode());
        assertNotNull(response.getBody());
        assertFalse(response.getBody().success());
        assertFalse(response.getBody().message().contains("raw provider failure detail"));
        assertFalse(response.getBody().message().contains("xkeysib-secret-should-never-leak"));
    }
}
