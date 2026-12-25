package com.financialhelper.retrieval;

import com.financialhelper.account.AccountAuthenticationException;
import com.financialhelper.account.AccountSessionService;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import java.time.*;
import java.util.UUID;

@Service
class GuidanceAllowance {
    static final int LIMIT = 3;
    static final ZoneId SEOUL = ZoneId.of("Asia/Seoul");
    record Usage(int limit, int used, int remaining, OffsetDateTime nextAvailableAt, boolean canStart) {}
    record Day(LocalDate date, OffsetDateTime midnight) {
        static Day at(Instant now) {
            LocalDate day = now.atZone(SEOUL).toLocalDate();
            return new Day(day,day.plusDays(1).atStartOfDay(SEOUL).toOffsetDateTime());
        }
    }
    private final JdbcTemplate db;
    private final AccountSessionService accounts;
    private final boolean enabled;
    private final GuidancePricing pricing;

    GuidanceAllowance(JdbcTemplate db, AccountSessionService accounts, @Value("${app.rag.enabled:false}") boolean enabled,
                      @Value("${app.rag.public-consultations-enabled:false}") boolean published,
                      @Value("${app.rag.responses-endpoint:https://api.openai.com/v1/responses}") String endpoint, GuidancePricing pricing) {
        this.db = db;
        this.accounts = accounts;
        this.pricing = pricing;
        // Live operation still requires a separate cutover. Only priced, local test traffic is enabled.
        var target=java.net.URI.create(endpoint);
        this.enabled = enabled && published && "http".equals(target.getScheme()) && "127.0.0.1".equals(target.getHost())
                && pricing.supported();
    }

    boolean admitsPublicTurns() { return enabled; }

    Day day() {
        return Day.at(db.queryForObject("select clock_timestamp()", OffsetDateTime.class).toInstant());
    }

    int used(UUID owner, Day day) {
        return db.queryForObject("select count(*) from document_guidance_session where account_id=? and charge_day=?",
                Integer.class,owner,day.date());
    }

    public Usage usage() {
        UUID owner = accounts.currentAccountId().orElseThrow(AccountAuthenticationException::required);
        Day day = day();
        int used = used(owner, day);
        boolean available=enabled && used<LIMIT && Boolean.TRUE.equals(db.queryForObject(
                "select daily_nano_usd>=? and monthly_nano_usd>=? and concurrent_turns>0 from guidance_budget_policy where singleton",
                Boolean.class,pricing.sessionReserve(),pricing.sessionReserve()));
        return new Usage(LIMIT,used,LIMIT-used,used==LIMIT ? day.midnight() : null,available);
    }
}
