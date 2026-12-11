package com.infernokun.amaterasu.services.entity;

import com.infernokun.amaterasu.models.PointsHistoryEntry;
import com.infernokun.amaterasu.components.CurrentUser;
import com.infernokun.amaterasu.components.TeamResolver;
import com.infernokun.amaterasu.repositories.TeamRepository;
import com.infernokun.amaterasu.repositories.ctf.LabTeamMemberRepository;
import com.infernokun.amaterasu.repositories.ctf.RoomRepository;
import com.infernokun.amaterasu.repositories.ctf.TeamPointsAwardRepository;
import com.infernokun.amaterasu.models.entities.Team;
import com.infernokun.amaterasu.models.entities.User;
import com.infernokun.amaterasu.models.entities.ctf.Room;
import com.infernokun.amaterasu.models.entities.ctf.RoomUser;
import com.infernokun.amaterasu.models.entities.ctf.dto.play.RoomStandings;
import com.infernokun.amaterasu.models.enums.RoomUserStatus;
import com.infernokun.amaterasu.repositories.UserRepository;
import com.infernokun.amaterasu.repositories.ctf.CTFAnswerRepository;
import com.infernokun.amaterasu.repositories.ctf.LabFileRepository;
import com.infernokun.amaterasu.services.entity.ctf.CTFEntityService;
import com.infernokun.amaterasu.services.entity.ctf.RoomPlayService;
import com.infernokun.amaterasu.services.entity.ctf.RoomService;
import com.infernokun.amaterasu.services.entity.lab.LabEnvironmentService;
import com.infernokun.amaterasu.services.entity.ctf.RoomUserService;
import org.junit.jupiter.api.Test;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class RoomPlayServiceTest {
    private final RoomService roomService = mock(RoomService.class);
    private final RoomUserService roomUserService = mock(RoomUserService.class);
    private final CTFAnswerRepository answers = mock(CTFAnswerRepository.class);
    private final UserRepository users = mock(UserRepository.class);
    private final RoomPlayService service = new RoomPlayService(roomService, roomUserService, mock(CTFEntityService.class),
            answers, users, mock(LabEnvironmentService.class), mock(CurrentUser.class), mock(LabFileRepository.class),
            new TeamResolver(users, mock(TeamRepository.class), mock(LabTeamMemberRepository.class), mock(RoomRepository.class)),
            mock(TeamPointsAwardRepository.class), mock(LabTeamMemberRepository.class),
            mock(com.infernokun.amaterasu.services.entity.ctf.LabFileService.class));

    private RoomUser player(String name, Team team, LocalDateTime joined, int... totals) {
        User user = new User(name, "x");
        user.setId(name);
        user.setTeam(team);
        RoomUser roomUser = RoomUser.builder().user(user).roomUserStatus(RoomUserStatus.JOINED).points(0)
                .pointsHistory(new ArrayList<>()).build();
        roomUser.setId("ru-" + name);
        roomUser.setCreatedAt(joined);
        LocalDateTime at = joined.withNano(0);
        int previous = 0;
        for (int total : totals) {
            roomUser.getPointsHistory().add(new PointsHistoryEntry(at, total, total - previous, "solve"));
            previous = total;
            at = at.plusMinutes(1);
        }
        roomUser.setPoints(previous);
        return roomUser;
    }

    @Test
    void ranksByPointsThenByWhoGotThereFirstAndSumsTeams() {
        Team red = new Team();
        red.setId("red");
        red.setName("Red Fox");
        LocalDateTime joined = LocalDateTime.of(2026, 11, 4, 9, 0, 0, 500_000_000);
        RoomUser late = player("late", red, joined, 100, 200);
        RoomUser early = player("early", red, joined, 200);
        RoomUser solo = player("solo", null, joined, 50);
        Room room = Room.builder().name("Winter Range").build();
        room.setId("r1");
        room.setCreatedAt(LocalDateTime.of(2026, 11, 4, 8, 30));
        when(roomService.findByRoomId("r1")).thenReturn(room);
        when(roomUserService.findByRoomIdOrderByPointsDesc("r1")).thenReturn(List.of(late, early, solo));
        when(answers.findByRoomUserRoomId("r1")).thenReturn(List.of());
        User idle = new User("idle", "x");
        idle.setTeam(red);
        when(users.findAll()).thenReturn(List.of(late.getUser(), early.getUser(), solo.getUser(), idle));

        RoomStandings standings = service.standings("r1");

        assertThat(standings.players()).extracting(RoomStandings.Player::username).containsExactly("early", "late", "solo");
        assertThat(standings.players().get(0).history().getFirst().total()).isZero();
        // The starting zero comes before the first change even though it was stored with sub-second precision
        assertThat(standings.players().get(0).history().getFirst().at())
                .isBeforeOrEqualTo(standings.players().get(0).history().get(1).at());
        assertThat(standings.teams()).hasSize(1);
        assertThat(standings.teams().getFirst().points()).isEqualTo(400);
        assertThat(standings.teams().getFirst().history().getLast().total()).isEqualTo(400);
        // Two of Red Fox's three members played this lab
        assertThat(standings.teams().getFirst().members()).isEqualTo(2);
        assertThat(standings.teams().getFirst().teamSize()).isEqualTo(3);
        assertThat(standings.openedAt()).isEqualTo(room.getCreatedAt().atZone(java.time.ZoneId.systemDefault()).toInstant());
    }

    @Test
    void afterTheFreezePlayersSeeStandingsAsOfTheFreeze() {
        LocalDateTime joined = LocalDateTime.of(2026, 11, 4, 9, 0);
        // Totals at 9:00 and 9:01; late joins after the freeze
        RoomUser early = player("early", null, joined, 100, 300);
        RoomUser steady = player("steady", null, joined, 200);
        RoomUser late = player("late", null, joined.plusMinutes(30), 500);
        Room room = Room.builder().name("Winter Range").build();
        room.setId("r1");
        room.setFreezeAt(joined.plusSeconds(30).atZone(java.time.ZoneId.systemDefault()).toInstant());
        when(roomService.findByRoomId("r1")).thenReturn(room);
        when(roomUserService.findByRoomIdOrderByPointsDesc("r1")).thenReturn(List.of(late, early, steady));
        when(answers.findByRoomUserRoomId("r1")).thenReturn(List.of());
        when(users.findAll()).thenReturn(List.of(early.getUser(), steady.getUser(), late.getUser()));

        RoomStandings standings = service.standings("r1");

        assertThat(standings.frozenAt()).isEqualTo(room.getFreezeAt());
        assertThat(standings.players()).extracting(RoomStandings.Player::username).containsExactly("steady", "early");
        assertThat(standings.players()).extracting(RoomStandings.Player::points).containsExactly(200, 100);
        assertThat(standings.players().get(1).history()).allMatch(point -> !point.at().isAfter(room.getFreezeAt()));
    }

    @Test
    void withoutAFreezeStandingsAreLive() {
        Room room = Room.builder().name("Open Range").build();
        room.setId("r2");
        room.setFreezeAt(java.time.Instant.now().plusSeconds(3600));
        RoomUser one = player("one", null, LocalDateTime.of(2026, 11, 4, 9, 0), 100, 300);
        when(roomService.findByRoomId("r2")).thenReturn(room);
        when(roomUserService.findByRoomIdOrderByPointsDesc("r2")).thenReturn(List.of(one));
        when(answers.findByRoomUserRoomId("r2")).thenReturn(List.of());
        when(users.findAll()).thenReturn(List.of(one.getUser()));

        RoomStandings standings = service.standings("r2");

        assertThat(standings.frozenAt()).isNull();
        assertThat(standings.players().getFirst().points()).isEqualTo(300);
    }
}
