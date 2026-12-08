package com.financialhelper.account;

import org.junit.jupiter.api.Test;
import org.springframework.mock.web.*;
import java.time.Duration;
import java.util.Optional;
import java.util.UUID;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

class PublicSearchRateLimitTest {
    @Test
    void sharedIpAccountsAndNonSearchActionsKeepIndependentAllowances() throws Exception {
        var sessions = mock(AccountSessionService.class);
        var properties = mock(AccountProperties.class);
        when(properties.limits()).thenReturn(new AccountProperties.Limits(1000, 64, 262144, 1, Duration.ofMinutes(1), true));
        var filter = new RateLimitFilter(sessions, properties);
        String search = "/official-documents/search";
        when(sessions.currentAccountId()).thenReturn(Optional.empty());
        assertThat(post(filter, search)).isEqualTo(200);
        assertThat(post(filter, search)).isEqualTo(429);
        when(sessions.currentAccountId()).thenReturn(Optional.of(UUID.randomUUID()));
        assertThat(post(filter, search)).isEqualTo(200);
        assertThat(post(filter, search)).isEqualTo(429);
        assertThat(post(filter, "/guidance")).isEqualTo(200);
        when(sessions.currentAccountId()).thenReturn(Optional.of(UUID.randomUUID()));
        assertThat(post(filter, search)).isEqualTo(200);
    }

    private int post(RateLimitFilter filter, String path) throws Exception {
        var request = new MockHttpServletRequest("POST", "/service/api/v1" + path);
        request.setContextPath("/service");
        request.setRemoteAddr("127.0.0.1");
        var response = new MockHttpServletResponse();
        filter.doFilter(request, response, new MockFilterChain());
        return response.getStatus();
    }
}
