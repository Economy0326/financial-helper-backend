package com.financialhelper.retrieval;

import com.financialhelper.account.*;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

@SpringBootTest
@ActiveProfiles("test")
@ExtendWith(OutputCaptureExtension.class)
class GuidanceSaveFailureIntegrationTest {
    @MockitoBean GuidanceTurn turn;
    @MockitoBean GuidanceBudget budget;
    @Autowired GuidanceSessions sessions;
    @Autowired AccountSessionService accounts;
    @Autowired JdbcTemplate db;

    @Test void failedCommitRetainsChargeAndNeverReexecutesClaim(CapturedOutput output) throws Exception {
        var owner=accounts.createSession(AccountProvider.NAVER,UUID.randomUUID().toString(),"fixture").account().getId();
        var original=SecurityContextHolder.getContext();
        var context=SecurityContextHolder.createEmptyContext();
        context.setAuthentication(UsernamePasswordAuthenticationToken.authenticated(
                new AccountPrincipal(owner,AccountProvider.NAVER,"fixture"),null,List.of()));
        SecurityContextHolder.setContext(context);
        var key=UUID.randomUUID();
        var constraint="save_fixture_"+owner.toString().replace("-","");
        try {
            db.execute("alter table document_guidance_session add constraint "+constraint+
                    " check (account_id<>'"+owner+"' or verified is null) not valid");
            var guide=new FinancialGuidance.Guide(DocumentRagService.Status.INSUFFICIENT,List.of(),List.of());
            when(turn.run(anyString(),anyList(),anyList(),any(),any())).thenReturn(
                    new GuidanceTurn.Verified(new FinancialGuidance.Draft(guide,List.of()),List.of()));
            var failed=sessions.start(key,"시연",true);
            assertThat(failed.state()).isEqualTo(GuidanceSessions.State.FAILED);
            assertThat(sessions.start(key,"시연",true)).isEqualTo(failed);
            assertThat(db.queryForObject("select count(*) from document_guidance_session where account_id=?",Integer.class,owner)).isOne();
            verify(turn,times(1)).run(anyString(),anyList(),anyList(),any(),any());
            assertThat(output.getAll()).contains("guidance_failure stage=SAVE code=DATABASE");
        } finally {
            SecurityContextHolder.setContext(original);
            db.execute("alter table document_guidance_session drop constraint if exists "+constraint);
            db.update("delete from account_session where account_id=?",owner);
            db.update("delete from account where id=?",owner);
        }
    }
}
