package com.infernokun.amaterasu.security;

import com.infernokun.amaterasu.models.entities.User;
import com.infernokun.amaterasu.models.entities.ctf.CTFEntity;
import com.infernokun.amaterasu.models.entities.ctf.Flag;
import com.infernokun.amaterasu.models.entities.ctf.Room;
import com.infernokun.amaterasu.models.enums.Role;
import com.infernokun.amaterasu.websocket.AnswerSubmittedEvent;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Import;
import org.springframework.context.event.EventListener;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

/**
 * As many players answer at once as there are database connections. Every answer holds one connection until it
 * commits; if answering needed a second one (audit row, copy activity) every request would wait on the others
 * until the pool gives up. Here they must all finish well inside the pool's timeout.
 */
@SpringBootTest(properties = {
        // Its own database: this context is not shared with the other tests
        "spring.datasource.url=jdbc:h2:mem:answer-burst;DB_CLOSE_DELAY=-1",
        "spring.datasource.hikari.maximum-pool-size=" + AnswerBurstIntegrationTest.PLAYERS,
        "spring.datasource.hikari.connection-timeout=20000",
        "amaterasu.side-writes.async=true"})
@AutoConfigureMockMvc
@Import(AnswerBurstIntegrationTest.HoldAnswers.class)
class AnswerBurstIntegrationTest extends IntegrationSupport {
    static final int PLAYERS = 4;

    /** Keeps every answer inside its transaction until all of them are, so each holds its connection. */
    @TestConfiguration
    static class HoldAnswers {
        static volatile CyclicBarrier barrier;

        @EventListener
        public void onAnswer(AnswerSubmittedEvent event) throws Exception {
            CyclicBarrier armed = barrier;
            if (armed != null) {
                armed.await(30, TimeUnit.SECONDS);
            }
        }
    }

    @Test
    void asManyAnswersAsConnectionsAtOnceAllFinishWithoutWaitingForTheirTimeout() throws Exception {
        Room room = room();
        room.setAnswersPerMinute(0);
        roomRepository.save(room);
        CTFEntity question = challenge(room, "First flag", null, 0);
        question.setMaxAttempts(null);
        Flag flag = new Flag();
        flag.setFlag("burst");
        flag.setCtfEntity(question);
        question.setFlags(new ArrayList<>(List.of(flag)));
        ctfEntityRepository.save(question);

        List<String> tokens = new ArrayList<>();
        for (int i = 0; i < PLAYERS; i++) {
            User player = user(Role.MEMBER, team());
            tokens.add(token(player));
        }

        ExecutorService threads = Executors.newFixedThreadPool(PLAYERS);
        HoldAnswers.barrier = new CyclicBarrier(PLAYERS);
        try {
            long started = System.nanoTime();
            List<Future<Integer>> answers = new ArrayList<>();
            for (String token : tokens) {
                answers.add(threads.submit(() -> send(post("/api/answer"), Map.of("roomId", room.getId(),
                        "questionId", question.getId(), "flag", "burst"), token).andReturn().getResponse().getStatus()));
            }
            for (Future<Integer> answer : answers) {
                assertThat(answer.get(60, TimeUnit.SECONDS)).isEqualTo(200);
            }
            assertThat(Duration.ofNanos(System.nanoTime() - started)).isLessThan(Duration.ofSeconds(10));
        } finally {
            HoldAnswers.barrier = null;
            threads.shutdownNow();
        }

        // The audit rows still arrive, written off the request threads
        long deadline = System.currentTimeMillis() + 10_000;
        while (events("FLAG_SOLVED", question.getId()).size() < PLAYERS && System.currentTimeMillis() < deadline) {
            Thread.sleep(50);
        }
        assertThat(events("FLAG_SOLVED", question.getId())).hasSize(PLAYERS);
    }
}
