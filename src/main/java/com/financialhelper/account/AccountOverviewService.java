package com.financialhelper.account;

import com.financialhelper.emergency.EmergencyHistoryRepository;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class AccountOverviewService {
    private final AccountSessionService sessions;
    private final EmergencyHistoryRepository emergencyHistory;

    public AccountOverviewService(AccountSessionService sessions, EmergencyHistoryRepository emergencyHistory) {
        this.sessions = sessions;
        this.emergencyHistory = emergencyHistory;
    }

    @Transactional(readOnly = true)
    public Page<AccountEmergencyHistoryItem> emergencyHistory(Pageable pageable) {
        Account account = sessions.currentAccount().orElseThrow(AccountAuthenticationException::required);
        return emergencyHistory.findByAccount_IdOrderByViewedAtDesc(account.getId(), pageable)
                .map(AccountEmergencyHistoryItem::from);
    }
}
