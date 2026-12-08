package com.financialhelper.retrieval;

import com.financialhelper.account.AccountPrincipal;
import com.financialhelper.account.AccountProvider;
import com.financialhelper.account.AccountSessionService;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import tools.jackson.databind.json.JsonMapper;

import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.verifyNoInteractions;

@SpringBootTest(properties={"app.rag.enabled=false","app.rag.public-consultations-enabled=false"})
@ActiveProfiles("test")
class GuidanceRecoveryIntegrationTest {
    @Autowired DocumentApiController api;
    @Autowired AccountSessionService accounts;
    @Autowired GuidanceAllowance allowance;
    @Autowired JdbcTemplate db;
    @Autowired JsonMapper json;
    @MockitoBean DocumentHybridSearch search;

    @Test
    void anExistingResultCanBeRecoveredWithoutStartingAnotherTurnWhenAiIsOff() {
        var owner=accounts.createSession(AccountProvider.NAVER, UUID.randomUUID().toString(),"fixture").account().getId();
        var previous=SecurityContextHolder.getContext();
        var context=SecurityContextHolder.createEmptyContext();
        context.setAuthentication(UsernamePasswordAuthenticationToken.authenticated(
                new AccountPrincipal(owner,AccountProvider.NAVER,"fixture"),null,List.of()));
        SecurityContextHolder.setContext(context);
        try {
            var day=allowance.day();
            var id=UUID.randomUUID();
            var key=UUID.randomUUID();
            var guide=new FinancialGuidance.Guide(DocumentRagService.Status.INSUFFICIENT,List.of(),List.of());
            var verified=new GuidanceTurn.Verified(new FinancialGuidance.Draft(guide,List.of()),List.of());
            db.update("""
                    insert into document_guidance_session(id,account_id,start_key,question,state,verified,
                        expires_at,charge_day,daily_slot,retain_until)
                    values(?,?,?,'fixture','READY',?::jsonb,?,?,1,?)
                    """,id,owner,key,json.writeValueAsString(verified),day.midnight(),day.date(),day.midnight().plusDays(1));
            assertThat(api.recoverable().getBody()).extracting(GuidanceSessions.Recoverable::id).containsExactly(id);
            var found=api.startStatus(new DocumentApiController.StartStatus(key)).getBody();
            assertThat(found).isEqualTo(api.view(id).getBody()).isEqualTo(api.skip(id).getBody());
            assertThat(found.guide()).isEqualTo(guide);
            assertThatThrownBy(() -> api.start(new DocumentApiController.Start(UUID.randomUUID(),"fixture",json.readTree("true"))))
                    .isInstanceOf(GuidanceApiException.class);
            assertThat(allowance.usage().used()).isEqualTo(1);
            verifyNoInteractions(search);
        } finally {
            SecurityContextHolder.setContext(previous);
            db.update("delete from account_session where account_id=?",owner);
            db.update("delete from account where id=?",owner);
        }
    }
}
