package com.financialhelper.retrieval;

import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.boot.jdbc.autoconfigure.DataSourceProperties;
import org.springframework.context.event.EventListener;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.SimpleDriverDataSource;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import javax.sql.DataSource;
import java.sql.SQLException;
import java.util.UUID;

@Component
class DocumentIndexBuilds {
    private final JdbcTemplate db;
    private final TransactionTemplate write;
    private final DataSource owners;

    DocumentIndexBuilds(JdbcTemplate db, PlatformTransactionManager manager, DataSourceProperties properties) {
        this.db=db;
        write=new TransactionTemplate(manager);
        // One autocommit session per physical build. It holds no DB transaction and does
        // not occupy a connection from the pool needed by the short publication transaction.
        owners=properties.initializeDataSourceBuilder().type(SimpleDriverDataSource.class).build();
    }

    void run(UUID id, String hash, Runnable build) {
        try (var owner=owners.getConnection(); var lock=owner.prepareStatement("select pg_try_advisory_lock(?)");
             var register=owner.prepareStatement("""
                insert into document_search_build(id,corpus_sha256) select ?,?
                where not exists(select from document_search_pointer where active_id=?)
                and not exists(select from retired_document_search_index where id=?)
                """)) {
            lock.setLong(1,id.getLeastSignificantBits());
            try (var result=lock.executeQuery()) {
                if (!result.next() || !result.getBoolean(1)) throw new IllegalStateException("Document generation already owned");
            }
            register.setObject(1,id);
            register.setString(2,hash);
            register.setObject(3,id);
            register.setObject(4,id);
            if (register.executeUpdate()!=1) throw new IllegalStateException("Document generation already used");
            try {
                build.run();
            } catch (RuntimeException failure) {
                write.executeWithoutResult(tx -> retire(id));
                throw failure;
            }
        } catch (SQLException failure) {
            throw new IllegalStateException("Document build ownership session failed",failure);
        }
    }

    // Fence a disconnected builder even if its HTTP request subsequently succeeds.
    void lockForStage(UUID id) {
        db.queryForObject("select id from document_search_build where id=? for update",UUID.class,id);
    }

    void consumeForPublication(UUID id) {
        if (db.update("delete from document_search_build where id=?",id)!=1)
            throw new IllegalStateException("Document build no longer owned");
    }

    @EventListener(ApplicationReadyEvent.class)
    @Scheduled(cron="${app.managed-documents.check-cron:0 0 3 * * *}",zone="Asia/Seoul")
    public void recover() {
        for (UUID id:db.queryForList("select id from document_search_build",UUID.class)) {
            write.executeWithoutResult(tx -> {
                if (Boolean.TRUE.equals(db.queryForObject("select pg_try_advisory_xact_lock(?)",Boolean.class,id.getLeastSignificantBits())))
                    retire(id);
            });
        }
    }

    private void retire(UUID id) {
        int retired=db.update("""
                with abandoned as (
                    delete from document_search_build where id=?
                    and not exists(select from document_search_pointer where active_id=?) returning id,corpus_sha256
                ) insert into retired_document_search_index select id,corpus_sha256 from abandoned
                """,id,id);
        if (retired==1) db.update("delete from document_search_member where index_id=?",id);
    }
}
