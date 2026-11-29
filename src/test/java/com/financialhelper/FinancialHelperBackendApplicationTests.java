package com.financialhelper;

import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.ApplicationContext;
import org.springframework.security.provisioning.InMemoryUserDetailsManager;
import org.springframework.test.context.ActiveProfiles;

import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest
@ActiveProfiles("test")
class FinancialHelperBackendApplicationTests {

    @Test
    void sessionAuthenticationStartsWithoutABootGeneratedUser(ApplicationContext context) {
        assertThat(context.getBeanNamesForType(InMemoryUserDetailsManager.class)).isEmpty();
    }
}
