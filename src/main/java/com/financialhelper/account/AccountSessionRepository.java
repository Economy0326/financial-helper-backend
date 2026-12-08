package com.financialhelper.account;

import org.springframework.data.jpa.repository.JpaRepository;

import org.springframework.data.jpa.repository.Query;

import java.time.OffsetDateTime;
import java.util.Optional;
import java.util.UUID;

public interface AccountSessionRepository extends JpaRepository<AccountSession, UUID> {
    @Query("""
            select new com.financialhelper.account.AccountPrincipal(a.id, i.provider, i.providerSubject)
            from AccountSession s join s.account a join AccountIdentity i on i.account = a
            where s.tokenHash = :tokenHash and s.expiresAt > :now and a.status = ACTIVE and i.primaryLogin = true
            """)
    Optional<AccountPrincipal> findActivePrincipal(String tokenHash, OffsetDateTime now);

    void deleteByTokenHash(String tokenHash);
}
