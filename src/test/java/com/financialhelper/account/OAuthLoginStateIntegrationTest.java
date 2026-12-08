package com.financialhelper.account;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest
@ActiveProfiles("test")
class OAuthLoginStateIntegrationTest {
    @Autowired private OAuthLoginStates states;

    @Test
    void concurrentCallbacksConsumeEachLoginExactlyOnce() throws Exception {
        var jobs = new ArrayList<Callable<Boolean>>();
        String shared = states.issue(AccountProvider.KAKAO);
        for (int i = 0; i < 2; i++) jobs.add(() -> consume(shared));
        for (int i = 0; i < 10; i++) {
            String separate = states.issue(AccountProvider.KAKAO);
            jobs.add(() -> consume(separate));
        }
        List<Boolean> result;
        try (var workers = Executors.newVirtualThreadPerTaskExecutor()) {
            var start = new CountDownLatch(1);
            var ready = new CountDownLatch(jobs.size());
            var futures = jobs.stream().map(job -> workers.submit(() -> {
                ready.countDown();
                if (!start.await(10, TimeUnit.SECONDS)) throw new IllegalStateException("start timeout");
                return job.call();
            })).toList();
            assertThat(ready.await(10, TimeUnit.SECONDS)).isTrue();
            start.countDown();
            result = new ArrayList<>();
            for (var future : futures) result.add(future.get(20, TimeUnit.SECONDS));
        }
        assertThat(result.subList(0, 2)).containsExactlyInAnyOrder(true, false);
        assertThat(result.subList(2, result.size())).containsOnly(true);
        assertThat(consume(shared)).isFalse();
    }

    private boolean consume(String state) {
        try {
            states.consume(AccountProvider.KAKAO, state, state);
            return true;
        } catch (AccountAuthenticationException rejected) {
            return false;
        }
    }
}
