package com.financialhelper.retrieval;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/** Payload expiry and attempt fencing remain active when the model is switched off. */
@Component
class GuidanceRetention {
    private final JdbcTemplate db;

    GuidanceRetention(JdbcTemplate db) { this.db=db; }

    static final String INTERRUPT="""
            update document_guidance_session set state='FAILED',attempt=null,processing_until=null,verified=null,final_verified=null
            where attempt is not null and processing_until<=clock_timestamp()
            """;
    static final String EXPIRE="""
            update document_guidance_session set state='EXPIRED',question=null,submitted=null,verified=null,final_verified=null,attempt=null,processing_until=null
            where state<>'EXPIRED' and retain_until<=clock_timestamp()
            """;

    @Scheduled(fixedDelay=60000)
    public void expire() { db.update(INTERRUPT); db.update(EXPIRE); }

}
