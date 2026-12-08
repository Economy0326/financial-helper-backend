package com.financialhelper.account;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.transaction.annotation.Transactional;

import java.util.UUID;

public interface OAuthLoginStateRepository extends JpaRepository<OAuthLoginState, UUID> {
    @Modifying
    @Transactional
    @Query(value = """
            delete from oauth_login_state where state_hash = :hash and provider = :provider
            and expires_at > clock_timestamp()
            """, nativeQuery = true)
    int consume(@Param("hash") String hash, @Param("provider") String provider);

    @Modifying
    @Transactional
    @Query(value = "delete from oauth_login_state where expires_at <= current_timestamp", nativeQuery = true)
    int deleteExpired();
}
