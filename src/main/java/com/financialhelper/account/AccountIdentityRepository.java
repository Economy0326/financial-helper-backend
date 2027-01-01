package com.financialhelper.account;

import org.springframework.data.jpa.repository.JpaRepository;

import org.springframework.data.jpa.repository.Query;

import java.util.Optional;
import java.util.UUID;

public interface AccountIdentityRepository extends JpaRepository<AccountIdentity, UUID> {
    Optional<AccountIdentity> findByProviderAndProviderSubject(AccountProvider provider, String providerSubject);
    @Query("""
            select i from AccountIdentity i join fetch i.account a
            where a.id = :accountId and i.primaryLogin = true and a.status = ACTIVE
            """)
    Optional<AccountIdentity> findActivePrimary(UUID accountId);

    boolean existsByAccountAndPrimaryLoginTrue(Account account);
}
