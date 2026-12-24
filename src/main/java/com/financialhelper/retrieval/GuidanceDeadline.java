package com.financialhelper.retrieval;

import java.time.Duration;
import org.springframework.jdbc.core.JdbcTemplate;

/** A monotonic budget shared by the blocking HTTP calls of one admitted servlet turn. */
record GuidanceDeadline(long expiresAtNanos) {
    static final Duration MAX_TURN = Duration.ofSeconds(90);
    private static final ThreadLocal<GuidanceDeadline> CURRENT = new ThreadLocal<>();

    static GuidanceDeadline start(Duration limit) {
        if (limit.isZero() || limit.isNegative() || limit.compareTo(MAX_TURN) > 0)
            throw new IllegalArgumentException("Invalid guidance deadline");
        return new GuidanceDeadline(System.nanoTime() + limit.toNanos());
    }

    Duration remaining() {
        long nanos = expiresAtNanos - System.nanoTime();
        if (nanos <= 0) throw GuidanceApiException.unavailable();
        return Duration.ofNanos(nanos);
    }

    static Duration limit(Duration perRequest) {
        var deadline = CURRENT.get();
        if (deadline == null) return perRequest;
        var remaining = deadline.remaining();
        return remaining.compareTo(perRequest) < 0 ? remaining : perRequest;
    }

    static boolean active() {
        return CURRENT.get() != null;
    }

    // Transaction-local, including row-lock waits; the pool connection keeps no session setting.
    void boundSql(JdbcTemplate db) {
        db.queryForObject("""
                select set_config('statement_timeout', least(nullif(setting::bigint,0),?::bigint)::text,true)
                from pg_settings where name='statement_timeout'
                """, String.class, Math.max(1, remaining().toMillis()));
    }

    static void boundCurrentSql(JdbcTemplate db) {
        var deadline = CURRENT.get();
        if (deadline != null) deadline.boundSql(db);
    }

    void during(Runnable turn) {
        if (CURRENT.get() != null) throw new IllegalStateException("Nested guidance turn");
        CURRENT.set(this);
        try {
            turn.run();
        } finally {
            CURRENT.remove();
        }
    }
}
