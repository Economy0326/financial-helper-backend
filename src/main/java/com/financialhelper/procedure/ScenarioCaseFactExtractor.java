package com.financialhelper.procedure;

import java.util.Set;

/** Allowed fields in historical procedure contracts. */
final class ScenarioCaseFactExtractor {
    static final Set<String> ALLOWED_FACT_KEYS = Set.of(
            "institution", "productType", "incidentDate", "transactionDate", "reported",
            "policeReported", "financialLossOccurred", "transactionChannel",
            "authenticationInfoExposed", "transferCompleted", "userInitiatedTransfer",
            "suspiciousTransfer", "reportedToFinancialInstitution", "maliciousAppInstalled",
            "unauthorizedTransaction", "transactionType", "accessCredentialExposed",
            "suspiciousLinkClicked", "remoteControlUsed", "personalInfoExposed", "moneyMoved",
            "scenario");

    private ScenarioCaseFactExtractor() {}
}
