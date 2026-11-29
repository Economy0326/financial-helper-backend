package com.financialhelper.retrieval;

import java.util.List;
import java.util.UUID;

/** Request-local observation points for the in-process evaluation harness. */
interface DocumentSearchStages {
    void eligible(UUID generation, List<UUID> chunks);
    void branch(ReciprocalRankFusion.Branch branch, List<ReciprocalRankFusion.RankedHit> hits, Failure failure);
    void fused(List<UUID> chunks);
    void relevance(List<UUID> accepted);
    void decision(UUID chunk, DocumentClaimRelevance.Reason reason);
    void event(Event event, UUID chunk);

    enum Event { AMBIGUOUS_SCOPE, READY_RECHECK_DROPPED, FINAL_READY_RECHECK_FAILED, ACTIVE_GENERATION_CHANGED }

    enum Failure {
        NONE, ERROR, TIMEOUT;

        static Failure from(Throwable cause) {
            for (Throwable current = cause; current != null; current = current.getCause()) {
                if (current instanceof java.net.http.HttpTimeoutException
                        || current instanceof java.net.SocketTimeoutException
                        || current instanceof java.sql.SQLTimeoutException
                        || current instanceof org.springframework.dao.QueryTimeoutException
                        || current instanceof java.util.concurrent.TimeoutException) return TIMEOUT;
            }
            return ERROR;
        }
    }
}
