package com.infernokun.amaterasu.security;

import com.infernokun.amaterasu.models.entities.User;
import com.infernokun.amaterasu.models.entities.ctf.CTFEntity;
import com.infernokun.amaterasu.models.entities.ctf.CTFEntityAnswer;
import com.infernokun.amaterasu.models.entities.ctf.CTFEntityHintUsage;
import com.infernokun.amaterasu.models.entities.ctf.Hint;
import com.infernokun.amaterasu.models.entities.ctf.Room;
import com.infernokun.amaterasu.models.entities.ctf.RoomUser;
import com.infernokun.amaterasu.models.enums.Role;
import com.infernokun.amaterasu.repositories.ctf.CTFAnswerRepository;
import com.infernokun.amaterasu.repositories.ctf.HintRepository;
import jakarta.persistence.EntityManagerFactory;
import org.hibernate.SessionFactory;
import org.hibernate.stat.Statistics;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** The Labs list and a lab's boards take about as many queries for many labs and answers as for a few. */
@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:board-queries;DB_CLOSE_DELAY=-1",
        "spring.jpa.properties.hibernate.generate_statistics=true"})
@AutoConfigureMockMvc
class BoardQueriesIntegrationTest extends IntegrationSupport {
    @Autowired EntityManagerFactory entityManagerFactory;
    @Autowired CTFAnswerRepository answerRepository;
    @Autowired HintRepository hintRepository;

    private Statistics statistics;
    private User viewer;
    private String token;

    @BeforeEach
    void setUp() throws Exception {
        statistics = entityManagerFactory.unwrap(SessionFactory.class).getStatistics();
        viewer = user(Role.MEMBER, team());
        token = token(viewer);
    }

    private long statements(String path, String as) throws Exception {
        call(get(path), as).andExpect(status().isOk());
        statistics.clear();
        call(get(path), as).andExpect(status().isOk());
        return statistics.getPrepareStatementCount();
    }

    /** A lab with questions, and players who answered every one and unlocked a hint. */
    private Room busyLab(int players) {
        Room room = room();
        List<CTFEntity> questions = new ArrayList<>();
        for (int i = 0; i < 3; i++) {
            CTFEntity question = challenge(room, "Question " + i, null, i);
            Hint hint = new Hint();
            hint.setHint("Look closer");
            hint.setCost(5);
            hint.setOrderIndex(0);
            hint.setCtfEntity(question);
            hintRepository.save(hint);
            questions.add(question);
        }
        List<User> seated = new ArrayList<>(List.of(viewer));
        for (int i = 1; i < players; i++) {
            seated.add(user(Role.MEMBER, team()));
        }
        for (User player : seated) {
            RoomUser seat = join(player, room);
            for (CTFEntity question : questions) {
                CTFEntityAnswer answer = CTFEntityAnswer.builder().roomUser(seat).ctfEntity(question).correct(true)
                        .attempts(2).attemptTimes(new ArrayList<>(List.of(LocalDateTime.now(), LocalDateTime.now())))
                        .solvedAt(LocalDateTime.now()).score(100).build();
                answer.getHintUsages().add(CTFEntityHintUsage.builder().ctfEntityAnswer(answer)
                        .hint(hintRepository.findAll().stream().filter(h -> h.getCtfEntity().getId().equals(question.getId()))
                                .findFirst().orElseThrow())
                        .pointsDeducted(5).usageOrder(1).usedAt(LocalDateTime.now()).build());
                answerRepository.save(answer);
            }
        }
        return room;
    }

    @Test
    void theLabsListDoesNotQueryPerLab() throws Exception {
        busyLab(2);
        busyLab(2);
        long few = statements("/api/room/cards", token);
        for (int i = 0; i < 10; i++) {
            busyLab(2);
        }
        long many = statements("/api/room/cards", token);
        assertThat(many - few).isLessThanOrEqualTo(2);
    }

    @Test
    void aLabsBoardsDoNotQueryPerAnswer() throws Exception {
        Room small = busyLab(2);
        Room big = busyLab(12);
        String admin = admin();
        for (String view : List.of("/overview", "/standings", "/live")) {
            String as = view.equals("/live") ? admin : token;
            long few = statements("/api/room/" + small.getId() + view, as);
            long many = statements("/api/room/" + big.getId() + view, as);
            assertThat(many - few).as(view).isLessThanOrEqualTo(2);
        }
    }
}
