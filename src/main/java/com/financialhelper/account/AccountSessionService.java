package com.financialhelper.account;

import com.financialhelper.guest.GuestSessionTokenService;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Optional;
import java.util.UUID;

@Service
public class AccountSessionService {
    private final AccountRepository accountRepository;
    private final AccountIdentityRepository identityRepository;
    private final AccountSessionRepository sessionRepository;
    private final GuestSessionTokenService tokenService;
    private final AccountProperties properties;
    private final JdbcTemplate jdbc;

    public AccountSessionService(AccountRepository accountRepository,
                                 AccountIdentityRepository identityRepository,
                                 AccountSessionRepository sessionRepository,
                                 GuestSessionTokenService tokenService,
                                 AccountProperties properties, JdbcTemplate jdbc) {
        this.accountRepository = accountRepository;
        this.identityRepository = identityRepository;
        this.sessionRepository = sessionRepository;
        this.tokenService = tokenService;
        this.properties = properties;
        this.jdbc = jdbc;
    }

    @Transactional(readOnly = true)
    public Optional<AccountPrincipal> resolve(String rawToken) {
        if (rawToken == null || rawToken.isBlank()) return Optional.empty();
        return sessionRepository.findActivePrincipal(tokenService.hashToken(rawToken), now());
    }

    @Transactional
    public LoginSession createSession(AccountProvider provider, String subject, String displayName) {
        if (provider == null || subject == null || subject.isBlank()) {
            throw new IllegalArgumentException("provider identity is required");
        }
        // There is no row to lock on first login. Serialize creation for this provider key until commit.
        jdbc.queryForObject("select 1 from pg_advisory_xact_lock(hashtextextended(?, 0))",
                Integer.class, provider.name() + "/" + subject);
        OffsetDateTime current = now();
        AccountIdentity identity = identityRepository.findByProviderAndProviderSubject(provider, subject)
                .orElseGet(() -> {
                    Account account = accountRepository.save(new Account(displayName, current));
                    return identityRepository.save(new AccountIdentity(account, provider, subject, current));
                });
        Account account = accountRepository.findActiveForLogin(identity.getAccount().getId())
                .orElseThrow(AccountAuthenticationException::unavailable);
        if (!identity.isPrimaryLogin() && !identityRepository.existsByAccountAndPrimaryLoginTrue(account)) {
            throw AccountAuthenticationException.unavailable();
        }
        identity.touch(current);
        account.refreshDisplayName(displayName, current);
        String raw = tokenService.generateRawToken();
        sessionRepository.save(new AccountSession(account, tokenService.hashToken(raw), current, current.plus(properties.sessionTtl())));
        return new LoginSession(raw, account);
    }

    @Transactional
    public void revoke(String rawToken) {
        if (rawToken != null && !rawToken.isBlank()) {
            sessionRepository.deleteByTokenHash(tokenService.hashToken(rawToken));
        }
    }

    public Optional<AccountIdentity> currentPrimaryIdentity() {
        Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
        if (authentication == null || !authentication.isAuthenticated()
                || !(authentication.getPrincipal() instanceof AccountPrincipal principal)) {
            return Optional.empty();
        }
        return identityRepository.findActivePrimary(principal.accountId());
    }

    public Optional<Account> currentAccount() {
        return currentPrimaryIdentity().map(AccountIdentity::getAccount);
    }

    public Optional<UUID> currentAccountId() {
        return currentAccount().map(Account::getId);
    }

    public boolean isAuthenticated() { return currentAccount().isPresent(); }

    public record LoginSession(String rawToken, Account account) { }
    private static OffsetDateTime now() { return OffsetDateTime.now(ZoneOffset.UTC); }
}
