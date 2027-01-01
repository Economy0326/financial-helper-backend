package com.financialhelper.account;

import com.financialhelper.guest.GuestSessionTokenService;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.concurrent.TimeUnit;

@Service
public class OAuthLoginStates {
    private final OAuthLoginStateRepository states;
    private final GuestSessionTokenService tokens;

    public OAuthLoginStates(OAuthLoginStateRepository states, GuestSessionTokenService tokens) {
        this.states = states;
        this.tokens = tokens;
    }

    String issue(AccountProvider provider) {
        String state = tokens.generateRawToken();
        OffsetDateTime now = OffsetDateTime.now(ZoneOffset.UTC);
        states.save(new OAuthLoginState(provider, tokens.hashToken(state), now, now.plusMinutes(10)));
        return state;
    }

    String cookieName(String state) {
        return "financial_helper_oauth_state_" + tokens.hashToken(state);
    }

    void consume(AccountProvider provider, String state, String browserState) {
        if (!state.equals(browserState) || states.consume(tokens.hashToken(state), provider.name()) != 1) {
            throw AccountAuthenticationException.invalidCallback();
        }
    }

    @Scheduled(fixedDelay = 10, timeUnit = TimeUnit.MINUTES)
    public void removeExpired() {
        states.deleteExpired();
    }
}
