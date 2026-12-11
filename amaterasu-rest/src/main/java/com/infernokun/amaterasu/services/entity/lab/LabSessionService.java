package com.infernokun.amaterasu.services.entity.lab;

import com.infernokun.amaterasu.models.entities.Team;
import com.infernokun.amaterasu.models.entities.User;
import com.infernokun.amaterasu.models.entities.ctf.CTFEntityAnswer;
import com.infernokun.amaterasu.models.entities.ctf.Room;
import com.infernokun.amaterasu.models.entities.ctf.RoomUser;
import com.infernokun.amaterasu.models.entities.ctf.dto.manage.LabSessionView;
import com.infernokun.amaterasu.models.entities.lab.LabSession;
import com.infernokun.amaterasu.models.entities.lab.LabSessionPlayer;
import com.infernokun.amaterasu.models.enums.LabSessionEnd;
import com.infernokun.amaterasu.repositories.ctf.CTFAnswerRepository;
import com.infernokun.amaterasu.repositories.ctf.RoomUserRepository;
import com.infernokun.amaterasu.repositories.lab.LabSessionPlayerRepository;
import com.infernokun.amaterasu.repositories.lab.LabSessionRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Collectors;

/**
 * A lab's sessions: each Start to Stop is one, and the players who joined it may use its copies. Ending one keeps each
 * player's points and solved count as they stood; scores themselves are never touched here.
 */
@Service
@RequiredArgsConstructor
public class LabSessionService {
    private final LabSessionRepository sessions;
    private final LabSessionPlayerRepository players;
    private final RoomUserRepository roomUsers;
    private final CTFAnswerRepository answers;

    public Optional<LabSession> current(String roomId) {
        return sessions.findFirstByRoomIdAndEndedAtIsNullOrderByNumberDesc(roomId);
    }

    /** Whether the user joined the lab's open session. */
    public boolean joined(Room room, User user) {
        if (room == null || user == null || user.getId() == null) {
            return false;
        }
        return current(room.getId()).map(session -> players.existsBySessionIdAndUserId(session.getId(), user.getId()))
                .orElse(false);
    }

    /** The open session, or a new one numbered after the last. */
    public synchronized LabSession begin(Room room, String by, Instant at) {
        Optional<LabSession> open = current(room.getId());
        if (open.isPresent()) {
            return open.get();
        }
        int number = sessions.findFirstByRoomIdOrderByNumberDesc(room.getId())
                .map(last -> last.getNumber() == null ? 0 : last.getNumber()).orElse(0) + 1;
        return sessions.save(LabSession.builder().roomId(room.getId()).number(number).startedAt(at).startedBy(by).build());
    }

    public void paused(Room room, Instant at) {
        current(room.getId()).filter(session -> session.getPausedAt() == null).ifPresent(session -> {
            session.setPausedAt(at);
            session.setPauses((session.getPauses() == null ? 0 : session.getPauses()) + 1);
            sessions.save(session);
        });
    }

    public void resumed(Room room, Instant at) {
        current(room.getId()).filter(session -> session.getPausedAt() != null).ifPresent(session -> {
            session.setPausedSeconds(session.pausedSecondsAt(at));
            session.setPausedAt(null);
            sessions.save(session);
        });
    }

    /** Ends the open session, keeping each player's standing as it is now; nothing happens without one. */
    public Optional<LabSession> end(Room room, String by, LabSessionEnd reason, Instant at) {
        return current(room.getId()).map(session -> {
            Map<String, Standing> standings = standings(room);
            List<LabSessionPlayer> joined = players.findBySessionIdOrderByJoinedAtAsc(session.getId());
            for (LabSessionPlayer player : joined) {
                Standing standing = standings.getOrDefault(player.getUserId(), Standing.NONE);
                player.setPoints(standing.points());
                player.setSolved(standing.solved());
            }
            players.saveAll(joined);
            session.setPausedSeconds(session.pausedSecondsAt(at));
            session.setPausedAt(null);
            session.setEndedAt(at);
            session.setEndedBy(by);
            session.setEndReason(reason);
            return sessions.save(session);
        });
    }

    /**
     * Adds the user to the open session (one is begun when the lab runs without one), with their team now. False when
     * they were already in it.
     */
    public boolean record(Room room, User user, Team team) {
        LabSession session = current(room.getId())
                .orElseGet(() -> begin(room, room.getLabStateBy(), Instant.now().truncatedTo(ChronoUnit.MILLIS)));
        return add(session, user, team);
    }

    /** How joining went: added now, already in, or no session is open (the lab stopped meanwhile). */
    public enum Joined { ADDED, ALREADY, CLOSED }

    /** Adds the user to the open session; never begins one, so a join racing Stop opens no stray session. */
    public Joined joinOpen(Room room, User user, Team team) {
        Optional<LabSession> open = current(room.getId());
        if (open.isEmpty()) {
            return Joined.CLOSED;
        }
        return add(open.get(), user, team) ? Joined.ADDED : Joined.ALREADY;
    }

    private boolean add(LabSession session, User user, Team team) {
        if (players.existsBySessionIdAndUserId(session.getId(), user.getId())) {
            return false;
        }
        try {
            players.save(LabSessionPlayer.builder().sessionId(session.getId()).userId(user.getId())
                    .username(user.getUsername()).teamId(team != null ? team.getId() : null)
                    .teamName(team != null ? team.getName() : null)
                    .joinedAt(Instant.now().truncatedTo(ChronoUnit.MILLIS)).build());
            return true;
        } catch (DataIntegrityViolationException alreadyIn) {
            // Two joins at once: the other one recorded it
            return false;
        }
    }

    public long joinedCount(LabSession session) {
        return players.countBySessionId(session.getId());
    }

    /** Every session of the lab, newest first. */
    public List<LabSessionView> sessions(Room room) {
        List<LabSession> all = sessions.findByRoomIdOrderByNumberDesc(room.getId());
        if (all.isEmpty()) {
            return List.of();
        }
        Map<String, List<LabSessionPlayer>> bySession = players.findBySessionIdIn(all.stream().map(LabSession::getId).toList())
                .stream().collect(Collectors.groupingBy(LabSessionPlayer::getSessionId));
        Map<String, Standing> live = all.stream().anyMatch(LabSession::isOpen) ? standings(room) : Map.of();
        Instant now = Instant.now();
        return all.stream().map(session -> {
            List<LabSessionView.Player> joined = bySession.getOrDefault(session.getId(), List.of()).stream()
                    .sorted(Comparator.comparing(LabSessionPlayer::getJoinedAt, Comparator.nullsLast(Comparator.naturalOrder())))
                    .map(player -> {
                        Standing standing = session.isOpen() ? live.getOrDefault(player.getUserId(), Standing.NONE)
                                : new Standing(value(player.getPoints()), value(player.getSolved()));
                        return new LabSessionView.Player(player.getUserId(), player.getUsername(), player.getTeamId(),
                                player.getTeamName(), player.getJoinedAt(), standing.points(), standing.solved());
                    }).toList();
            Instant end = session.getEndedAt() != null ? session.getEndedAt() : now;
            long duration = session.getStartedAt() == null ? 0
                    : Math.max(0, end.getEpochSecond() - session.getStartedAt().getEpochSecond());
            return new LabSessionView(session.getId(), value(session.getNumber()), session.getStartedAt(),
                    session.getStartedBy(), session.getEndedAt(), session.getEndedBy(), session.getEndReason(), duration,
                    session.pausedSecondsAt(end), value(session.getPauses()), session.getPausedAt() != null, joined);
        }).toList();
    }

    private record Standing(int points, int solved) {
        static final Standing NONE = new Standing(0, 0);
    }

    /** Each player's points in the lab and how many questions they solved, by user id. */
    private Map<String, Standing> standings(Room room) {
        Map<String, Integer> solved = new HashMap<>();
        for (CTFEntityAnswer answer : answers.findByRoomUserRoomId(room.getId())) {
            if (Boolean.TRUE.equals(answer.getCorrect()) && answer.getRoomUser() != null && answer.getRoomUser().getUser() != null) {
                solved.merge(answer.getRoomUser().getUser().getId(), 1, Integer::sum);
            }
        }
        Map<String, Standing> standings = new HashMap<>();
        for (RoomUser seat : roomUsers.findByRoomId(room.getId())) {
            if (seat.getUser() != null) {
                String userId = seat.getUser().getId();
                standings.put(userId, new Standing(value(seat.getPoints()), solved.getOrDefault(userId, 0)));
            }
        }
        return standings;
    }

    private static int value(Integer number) {
        return number == null ? 0 : number;
    }
}
