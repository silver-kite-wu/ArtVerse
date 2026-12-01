package com.artverse.security;

import com.artverse.common.BusinessException;
import com.artverse.config.ArtVerseProperties;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@DisplayName("AuthRiskService")
class AuthRiskServiceTest {

    private final SlidingWindowRateLimiter rateLimiter = mock(SlidingWindowRateLimiter.class);
    private final ArtVerseProperties properties = new ArtVerseProperties();
    private AuthRiskService service;

    @BeforeEach
    void setUp() {
        ArtVerseProperties.Risk risk = properties.getAuth().getRisk();
        risk.setHmacKey("unit-test-key");
        risk.setLoginAttemptLimit(10);
        risk.setLoginAttemptWindowSeconds(60);
        risk.setLoginIpHardLimit(100);
        risk.setLoginIpWindowSeconds(300);
        service = new AuthRiskService(properties, rateLimiter);
    }

    @Test
    @DisplayName("counts failed attempts per email and IP pair")
    void countsFailuresPerEmailAndIp() {
        when(rateLimiter.increment(anyString(), anyInt())).thenReturn(1L, 1L, 1L, 1L);

        service.recordLoginFailure("alice@example.com", "10.0.0.1");
        service.recordLoginFailure("alice@example.com", "10.0.0.1");
        service.recordLoginFailure("alice@example.com", "10.0.0.2");
        service.recordLoginFailure("bob@example.com", "10.0.0.1");

        ArgumentCaptor<String> keys = ArgumentCaptor.forClass(String.class);
        verify(rateLimiter, times(4)).increment(keys.capture(), eq(60));
        List<String> captured = keys.getAllValues();
        assertThat(captured.get(0)).isEqualTo(captured.get(1));
        assertThat(captured.get(2)).isNotEqualTo(captured.get(0));
        assertThat(captured.get(3)).isNotEqualTo(captured.get(0));
    }

    @Test
    @DisplayName("returns zero while the address and email stay under the failure limit")
    void underLimitReturnsZero() {
        when(rateLimiter.increment(anyString(), eq(60))).thenReturn(10L);

        assertThat(service.recordLoginFailure("alice@example.com", "10.0.0.1")).isZero();
    }

    @Test
    @DisplayName("returns the remaining wait time once the failure limit is exceeded")
    void overLimitReturnsRemainingSeconds() {
        when(rateLimiter.increment(anyString(), eq(60))).thenReturn(11L);
        when(rateLimiter.remainingSeconds(anyString(), eq(60))).thenReturn(42L);

        assertThat(service.recordLoginFailure("alice@example.com", "10.0.0.1")).isEqualTo(42L);
    }

    @Test
    @DisplayName("clears exactly the same email and IP failure key on success")
    void clearsTheSameFailureKey() {
        when(rateLimiter.increment(anyString(), anyInt())).thenReturn(1L);

        service.recordLoginFailure("alice@example.com", "10.0.0.1");
        service.clearLoginFailures("alice@example.com", "10.0.0.1");

        ArgumentCaptor<String> incrementKey = ArgumentCaptor.forClass(String.class);
        verify(rateLimiter).increment(incrementKey.capture(), eq(60));
        verify(rateLimiter).clear(incrementKey.getValue());
    }

    @Test
    @DisplayName("IP hard limit responds 429 with the remaining wait time")
    void ipHardLimitReturnsRemainingSeconds() {
        when(rateLimiter.increment(anyString(), eq(300))).thenReturn(101L);
        when(rateLimiter.remainingSeconds(anyString(), eq(300))).thenReturn(88L);

        assertThatThrownBy(() -> service.enforceLoginIpLimit("10.0.0.1"))
                .isInstanceOf(BusinessException.class)
                .matches(ex -> ((BusinessException) ex).getStatus() == 429)
                .matches(ex -> Integer.valueOf(AuthErrorCodes.AUTH_RATE_LIMITED).equals(((BusinessException) ex).getCode()))
                .hasMessageContaining("88");
    }
}
