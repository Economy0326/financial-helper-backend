package com.financialhelper.procedure;

import java.util.Set;

/** Allowed fields in historical procedure contracts. */
final class CardCaseFactExtractor {
    static final Set<String> ALLOWED_FACT_KEYS = Set.of(
            "institution", "productType", "cardLost", "unauthorizedPayment",
            "transactionType", "domestic", "reported", "incidentDate", "transactionDate",
            "compensationStatus", "resultDisputed");

    private CardCaseFactExtractor() {}
}
