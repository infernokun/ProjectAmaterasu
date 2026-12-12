package com.infernokun.amaterasu.services;

import com.infernokun.amaterasu.components.CurrentUser;
import com.infernokun.amaterasu.components.TeamResolver;
import com.infernokun.amaterasu.exceptions.ResourceNotFoundException;
import org.springframework.context.ApplicationEventPublisher;
import com.infernokun.amaterasu.models.enums.RoomUserStatus;
import com.infernokun.amaterasu.websocket.RoomActivityEvent;
import java.time.LocalDateTime;
import com.infernokun.amaterasu.models.entities.User;
import com.infernokun.amaterasu.models.entities.ctf.CTFEntity;
import com.infernokun.amaterasu.models.entities.ctf.CTFEntityAnswer;
import com.infernokun.amaterasu.models.entities.ctf.Flag;
import com.infernokun.amaterasu.models.entities.ctf.Room;
import com.infernokun.amaterasu.models.entities.ctf.RoomUser;
import com.infernokun.amaterasu.models.entities.ctf.dto.CTFEntityAnswerRequest;
import com.infernokun.amaterasu.repositories.ctf.FlagRepository;
import com.infernokun.amaterasu.services.entity.UserService;
import com.infernokun.amaterasu.services.entity.ctf.CTFAnswerService;
import com.infernokun.amaterasu.services.entity.ctf.CTFEntityService;
import com.infernokun.amaterasu.services.entity.ctf.FlagService;
import com.infernokun.amaterasu.services.entity.ctf.RoomService;
import com.infernokun.amaterasu.services.entity.ctf.RoomUserService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import com.infernokun.amaterasu.services.entity.AuditService;
import org.modelmapper.ModelMapper;

import com.infernokun.amaterasu.exceptions.AnswerRateLimitException;
import com.infernokun.amaterasu.models.enums.FlagType;
import com.infernokun.amaterasu.services.alt.AnswerThrottle;
import com.infernokun.amaterasu.services.alt.MemoryAttemptCounter;

import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class FlagServiceTest {

    @Mock private CTFEntityService ctfEntityService;
    @Mock private UserService userService;
    @Mock private CTFAnswerService ctfAnswerService;
    @Mock private FlagRepository flagRepository;
    @Mock private RoomUserService roomUserService;
    @Mock private RoomService roomService;
    @Mock private ApplicationEventPublisher events;
    @Mock private AuditService auditService;
    @Mock private CurrentUser currentUser;
    @Mock private TeamResolver teamResolver;
    @Mock private jakarta.persistence.EntityManager entityManager;

    private FlagService flagService;
    private User user;
    private Room room;
    private RoomUser roomUser;
    private CTFEntity challenge;

    @BeforeEach
    void setUp() {
        flagService = new FlagService(ctfEntityService, userService, ctfAnswerService, flagRepository,
                new ModelMapper(), roomUserService, roomService, events, auditService, currentUser, teamResolver,
                new AnswerThrottle(new MemoryAttemptCounter(Clock.systemUTC())), entityManager);

        user = new User();
        user.setId("user1");

        room = new Room();
        room.setId("room1");

        roomUser = new RoomUser();
        roomUser.setId("ru1");
        roomUser.setUser(user);
        roomUser.setRoom(room);
        roomUser.setPoints(0);
        roomUser.setRoomUserStatus(RoomUserStatus.JOINED);

        challenge = new CTFEntity();
        challenge.setId("q1");
        challenge.setRoom(room);
        challenge.setPoints(50);
        challenge.setMaxAttempts(2);

        lenient().when(userService.findUserById("user1")).thenReturn(user);
        lenient().when(roomService.findByRoomId("room1")).thenReturn(room);
        lenient().when(ctfEntityService.findCTFEntityByIdWithFlags("q1")).thenReturn(challenge);
        lenient().when(roomUserService.findByUserAndRoom(user, room)).thenReturn(Optional.of(roomUser));
        lenient().when(roomUserService.seatFor(user, room)).thenReturn(roomUser);
        lenient().when(roomUserService.save(any(RoomUser.class))).thenAnswer(inv -> inv.getArgument(0));
        lenient().when(ctfAnswerService.saveAnsweredCTFEntity(any(CTFEntityAnswer.class)))
                .thenAnswer(inv -> inv.getArgument(0));
    }

    private CTFEntityAnswerRequest request(String flag) {
        return CTFEntityAnswerRequest.builder().flag(flag).questionId("q1").roomId("room1").userId("user1").build();
    }

    private CTFEntityAnswer existingAnswer(boolean correct, int attempts) {
        return CTFEntityAnswer.builder()
                .roomUser(roomUser)
                .ctfEntity(challenge)
                .correct(correct)
                .attempts(attempts)
                .answers(new ArrayList<>())
                .attemptTimes(new ArrayList<>())
                .build();
    }

    @Test
    void validateFlagHonorsCaseSensitivity() {
        Flag sensitive = new Flag();
        sensitive.setFlag("Secret");
        sensitive.setCaseSensitive(true);
        when(flagRepository.getFlagsByCtfEntityId("q1")).thenReturn(List.of(sensitive));

        assertThat(flagService.validateFlag(request(" Secret "))).isTrue();
        assertThat(flagService.validateFlag(request("secret"))).isFalse();

        sensitive.setCaseSensitive(false);
        assertThat(flagService.validateFlag(request("SECRET"))).isTrue();
    }

    @Test
    void aWrappedFlagMatchesWithOrWithoutTheWrapper() {
        room.setSurroundTag("AMA{x}");
        Flag wrapped = new Flag();
        wrapped.setFlag("inner");
        wrapped.setCaseSensitive(true);
        wrapped.setSurroundWithTag(true);
        when(flagRepository.getFlagsByCtfEntityId("q1")).thenReturn(List.of(wrapped));

        assertThat(flagService.validateFlag(request("inner"))).isTrue();
        assertThat(flagService.validateFlag(request("AMA{inner}"))).isTrue();
        assertThat(flagService.validateFlag(request("CTF{inner}"))).isFalse();

        wrapped.setSurroundWithTag(false);
        assertThat(flagService.validateFlag(request("AMA{inner}"))).isFalse();
    }

    @Test
    void awardsPointsOnlyOnFirstCorrectAnswer() {
        when(ctfAnswerService.findByRoomUserIdAndCtfEntityIdOptional("ru1", "q1"))
                .thenReturn(Optional.empty())
                .thenReturn(Optional.of(existingAnswer(true, 1)));

        flagService.addAnsweredCTFEntity("user1", request("flag"), true);
        flagService.addAnsweredCTFEntity("user1", request("flag"), true);

        assertThat(roomUser.getPoints()).isEqualTo(50);
        verify(roomUserService, times(1)).save(roomUser);
    }

    @Test
    void rejectsAnswerAfterMaxAttempts() {
        when(ctfAnswerService.findByRoomUserIdAndCtfEntityIdOptional("ru1", "q1"))
                .thenReturn(Optional.of(existingAnswer(false, 2)));

        assertThatThrownBy(() -> flagService.addAnsweredCTFEntity("user1", request("flag"), true))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("Maximum attempts");
        verify(ctfAnswerService, never()).saveAnsweredCTFEntity(any());
    }

    @Test
    void rejectsChallengeFromAnotherRoom() {
        Room otherRoom = new Room();
        otherRoom.setId("room2");
        challenge.setRoom(otherRoom);

        assertThatThrownBy(() -> flagService.addAnsweredCTFEntity("user1", request("flag"), true))
                .isInstanceOf(IllegalArgumentException.class);
        verify(ctfAnswerService, never()).saveAnsweredCTFEntity(any());
    }

    @Test
    void rejectsChallengesBeforeReleaseAndAfterExpiry() {
        challenge.setReleaseDate(LocalDateTime.now().plusHours(1));
        assertThatThrownBy(() -> flagService.addAnsweredCTFEntity("user1", request("flag"), true))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("not open yet");

        challenge.setReleaseDate(LocalDateTime.now().minusHours(2));
        challenge.setExpirationDate(LocalDateTime.now().minusHours(1));
        assertThatThrownBy(() -> flagService.addAnsweredCTFEntity("user1", request("flag"), true))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("closed");
        verify(ctfAnswerService, never()).saveAnsweredCTFEntity(any());
    }

    @Test
    void answersWithoutJoiningTheLab() {
        when(roomUserService.findByUserAndRoom(user, room)).thenReturn(Optional.empty());
        when(ctfAnswerService.findByRoomUserIdAndCtfEntityIdOptional("ru1", "q1")).thenReturn(Optional.empty());

        flagService.addAnsweredCTFEntity("user1", request("flag"), true);

        verify(roomUserService).seatFor(user, room);
        assertThat(roomUser.getPoints()).isEqualTo(50);
    }

    @Test
    void rejectsKickedPlayers() {
        roomUser.setRoomUserStatus(RoomUserStatus.KICKED);
        assertThatThrownBy(() -> flagService.addAnsweredCTFEntity("user1", request("flag"), true))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("no longer answer");
    }

    @Test
    void draftLabsAreNotAnswerable() {
        doThrow(new ResourceNotFoundException("Lab room1 not found")).when(currentUser).requireCanSee(room);
        assertThatThrownBy(() -> flagService.addAnsweredCTFEntity("user1", request("flag"), true))
                .isInstanceOf(ResourceNotFoundException.class);
    }

    @Test
    void announcesEveryAttemptToStaffAndEverySolveToTheRoom() {
        when(ctfAnswerService.findByRoomUserIdAndCtfEntityIdOptional("ru1", "q1")).thenReturn(Optional.empty());
        flagService.addAnsweredCTFEntity("user1", request("wrong"), false);
        verify(events).publishEvent(RoomActivityEvent.attempt("room1", "user1"));

        flagService.addAnsweredCTFEntity("user1", request("right"), true);
        verify(events).publishEvent(RoomActivityEvent.scored("room1", "user1"));
    }

    @Test
    void refusesAnswersOutsideTheLabClockAndWhilePaused() {
        room.setOpensAt(Instant.now().plusSeconds(3600));
        assertThatThrownBy(() -> flagService.addAnsweredCTFEntity("user1", request("flag"), true))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("This lab opens at");

        room.setOpensAt(Instant.now().minusSeconds(3600));
        room.setClosesAt(Instant.now().minusSeconds(60));
        assertThatThrownBy(() -> flagService.addAnsweredCTFEntity("user1", request("flag"), true))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("This lab closed at");

        room.setClosesAt(null);
        room.setEnvironment(new com.infernokun.amaterasu.models.entities.lab.Lab());
        room.setEnvironmentMode(com.infernokun.amaterasu.models.enums.EnvironmentMode.SHARED);
        room.setLabState(com.infernokun.amaterasu.models.enums.LabRunState.PAUSED);
        assertThatThrownBy(() -> flagService.addAnsweredCTFEntity("user1", request("flag"), true))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("paused");
        room.setLabState(com.infernokun.amaterasu.models.enums.LabRunState.STOPPED);
        assertThatThrownBy(() -> flagService.addAnsweredCTFEntity("user1", request("flag"), true))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("has not started");
        verify(ctfAnswerService, never()).saveAnsweredCTFEntity(any());
    }

    @Test
    void refusesAQuestionUntilItsPrerequisitesAreSolved() {
        CTFEntity before = new CTFEntity();
        before.setId("q0");
        before.setQuestion("Recon");
        before.setRoom(room);
        challenge.setRelatedChallengeIds(new ArrayList<>(List.of("q0")));
        when(ctfEntityService.findCTFEntitiesByRoomId("room1")).thenReturn(List.of(before, challenge));
        when(ctfAnswerService.solvedIds(roomUser, room)).thenReturn(Set.of());

        assertThatThrownBy(() -> flagService.addAnsweredCTFEntity("user1", request("flag"), true))
                .isInstanceOf(IllegalStateException.class).hasMessage("Solve Recon first");

        when(ctfAnswerService.solvedIds(roomUser, room)).thenReturn(Set.of("q0"));
        when(ctfAnswerService.findByRoomUserIdAndCtfEntityIdOptional("ru1", "q1")).thenReturn(Optional.empty());
        flagService.addAnsweredCTFEntity("user1", request("flag"), true);
        assertThat(roomUser.getPoints()).isEqualTo(50);
    }

    @Test
    void rateLimitedAnswersAreRefusedBeforeTheyCount() {
        room.setAnswersPerMinute(2);
        Flag flag = new Flag();
        flag.setFlag("right");
        when(flagRepository.getFlagsByCtfEntityId("q1")).thenReturn(List.of(flag));
        when(ctfAnswerService.findByRoomUserIdAndCtfEntityIdOptional("ru1", "q1")).thenReturn(Optional.empty());

        flagService.submit("user1", request("wrong"));
        flagService.submit("user1", request("wrong"));
        assertThatThrownBy(() -> flagService.submit("user1", request("right")))
                .isInstanceOf(AnswerRateLimitException.class)
                .satisfies(error -> assertThat(((AnswerRateLimitException) error).getRetryAfterSeconds()).isBetween(1L, 60L));
        verify(ctfAnswerService, times(2)).saveAnsweredCTFEntity(any());
    }

    @Test
    void noRateLimitWhenTheLabHasNone() {
        room.setAnswersPerMinute(0);
        when(flagRepository.getFlagsByCtfEntityId("q1")).thenReturn(List.of());
        when(ctfAnswerService.findByRoomUserIdAndCtfEntityIdOptional("ru1", "q1")).thenReturn(Optional.empty());
        for (int i = 0; i < 15; i++) {
            flagService.submit("user1", request("wrong"));
        }
        verify(ctfAnswerService, times(15)).saveAnsweredCTFEntity(any());
    }

    @Test
    void aTeammateWhoSolvedItWhileThisAnswerWaitedForTheTeamWins() {
        room.setTeamCredit(com.infernokun.amaterasu.models.enums.TeamCredit.SHARED_SOLVES);
        com.infernokun.amaterasu.models.entities.Team team = new com.infernokun.amaterasu.models.entities.Team();
        team.setId("red");
        when(teamResolver.teamOf(room, user)).thenReturn(team);
        Flag flag = new Flag();
        flag.setFlag("right");
        when(flagRepository.getFlagsByCtfEntityId("q1")).thenReturn(List.of(flag));
        when(ctfAnswerService.findByRoomUserIdAndCtfEntityIdOptional("ru1", "q1")).thenReturn(Optional.empty());
        // Nobody had solved it when the answer was checked; a teammate had by the time it held the team's lock
        when(ctfAnswerService.solvedByTeammate(roomUser, challenge)).thenReturn(Optional.empty())
                .thenReturn(Optional.of(new com.infernokun.amaterasu.models.entities.ctf.dto.play.AnswerFacts(
                        "a2", "ru2", "user2", "ana", "q1", true, LocalDateTime.now(), 1, 50, null, List.of(), null, null)));

        assertThatThrownBy(() -> flagService.submit("user1", request("right")))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("ana already solved this");
        verify(entityManager).find(com.infernokun.amaterasu.models.entities.Team.class, "red",
                jakarta.persistence.LockModeType.PESSIMISTIC_WRITE);
        verify(roomUserService, never()).save(any());
    }

    @Test
    void onlyTheLatestRunsKeepTheirCodeAndOutput() {
        challenge.setMaxAttempts(null);
        CTFEntityAnswer stored = CTFEntityAnswer.builder().roomUser(roomUser).ctfEntity(challenge).correct(false)
                .answers(new ArrayList<>()).attemptTimes(new ArrayList<>()).attempts(0).build();
        when(ctfAnswerService.findByRoomUserIdAndCtfEntityIdOptional("ru1", "q1")).thenReturn(Optional.of(stored));
        for (int i = 0; i < 7; i++) {
            flagService.recordRun("user1", request(null), false, new FlagService.Run("code " + i, "m".repeat(300), "out " + i));
        }

        List<CTFEntityAnswerRequest> attempts = stored.getAnswers();
        assertThat(attempts).hasSize(7);
        assertThat(attempts.subList(0, 2)).allSatisfy(old -> {
            assertThat(old.getCode()).isNull();
            assertThat(old.getOutput()).isNull();
            assertThat(old.getMessage()).hasSize(200);
        });
        assertThat(attempts.subList(2, 7)).extracting(CTFEntityAnswerRequest::getCode)
                .containsExactly("code 2", "code 3", "code 4", "code 5", "code 6");
        assertThat(attempts.getLast().getOutput()).isEqualTo("out 6");
    }

    @Test
    void refusesAnswersLongerThanAFlagCanBe() {
        assertThatThrownBy(() -> flagService.submit("user1", request("x".repeat(1001))))
                .isInstanceOf(IllegalArgumentException.class);
        verify(ctfAnswerService, never()).saveAnsweredCTFEntity(any());
    }

    @Test
    void regexFlagsAreCheckedLikeStaticOnes() {
        room.setSurroundTag("AMA{x}");
        Flag pattern = new Flag();
        pattern.setFlag("user-\\d{3}");
        pattern.setType(FlagType.REGEX);
        pattern.setCaseSensitive(true);
        pattern.setSurroundWithTag(true);
        when(flagRepository.getFlagsByCtfEntityId("q1")).thenReturn(List.of(pattern));

        assertThat(flagService.validateFlag(request(" user-042 "))).isTrue();
        assertThat(flagService.validateFlag(request("AMA{user-042}"))).isTrue();
        assertThat(flagService.validateFlag(request("USER-042"))).isFalse();
        assertThat(flagService.validateFlag(request("user-0420"))).isFalse();
    }
}
