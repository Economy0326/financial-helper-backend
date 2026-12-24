package com.financialhelper.retrieval;

import java.io.InterruptedIOException;
import org.springframework.dao.DataAccessException;
import org.springframework.transaction.TransactionException;

import static com.financialhelper.retrieval.DocumentRagService.*;

/** In-memory failure location for a single turn. No user, evidence or generated text is retained. */
final class GuidanceTrace {
    enum Stage { SEARCH, GENERATE, DRAFT_CONTRACT, PRE_REVIEW_EVIDENCE, REVIEW_REQUEST, REVIEW_JSON,
        REVIEW_SCHEMA, REVIEW_REJECTED, REVIEW_BLOCKS, FINAL_EVIDENCE, SAVE, STALE_ATTEMPT }
    Stage stage=Stage.SEARCH;
    int blocks;
    int checked;

    void verify(String response, Status status, int blockCount) {
        blocks=blockCount;
        stage=Stage.REVIEW_JSON;
        var wrapper=RagChatTransport.parseDecision(response);
        stage=Stage.REVIEW_SCHEMA;
        fields(wrapper,"result");
        var review=wrapper.get("result");
        String verdict=string(review,"verdict",20);
        if ("REJECT".equals(verdict)) {
            fields(review,"verdict");
            stage=Stage.REVIEW_REJECTED;
            throw new IllegalArgumentException("Review rejected");
        }
        require(status.name().equals(verdict));
        if (blocks>0) {
            require(review.isObject() && review.size()==(review.has("checkedPoints")?2:1));
            stage=Stage.REVIEW_BLOCKS;
            var ids=array(review,"checkedPoints",8);
            checked=ids.size();
        }
        require(approved(review,status,blockCount));
    }

    String code(Exception error, GuidanceDeadline deadline) {
        if (System.nanoTime()-deadline.expiresAtNanos()>=0 || error instanceof InterruptedIOException
                || error instanceof org.springframework.dao.QueryTimeoutException || "TIMEOUT".equals(error.getMessage())) return "TIMEOUT";
        if (error instanceof DataAccessException || error instanceof TransactionException) return "DATABASE";
        if (error instanceof java.io.IOException) return "OUTPUT_LIMIT".equals(error.getMessage()) ? "OUTPUT_LIMIT" : "TRANSPORT";
        return switch (stage) {
            case REVIEW_REJECTED -> "REJECT";
            case REVIEW_JSON -> "INVALID_JSON";
            case REVIEW_SCHEMA -> "INVALID_SCHEMA";
            case REVIEW_BLOCKS -> "BLOCK_MISMATCH";
            case FINAL_EVIDENCE, PRE_REVIEW_EVIDENCE -> "RECHECK_FAILED";
            case STALE_ATTEMPT -> "STALE_ATTEMPT";
            default -> "OTHER";
        };
    }
}
