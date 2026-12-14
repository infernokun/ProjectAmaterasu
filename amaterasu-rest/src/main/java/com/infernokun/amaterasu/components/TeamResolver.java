package com.infernokun.amaterasu.components;

import com.infernokun.amaterasu.models.TeamStamp;
import com.infernokun.amaterasu.models.entities.Team;
import com.infernokun.amaterasu.models.entities.User;
import com.infernokun.amaterasu.models.entities.ctf.LabTeamMember;
import com.infernokun.amaterasu.models.entities.ctf.Room;
import com.infernokun.amaterasu.models.entities.lab.LabTracker;
import com.infernokun.amaterasu.models.enums.TeamMode;
import com.infernokun.amaterasu.repositories.TeamRepository;
import com.infernokun.amaterasu.repositories.UserRepository;
import com.infernokun.amaterasu.repositories.ctf.LabTeamMemberRepository;
import com.infernokun.amaterasu.repositories.ctf.RoomRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.Predicate;
import java.util.stream.Collectors;

/**
 * Which team a user plays on in a lab. Everything team-related in a lab goes through
 * {@link #teamOf}: SITE gives the user's site team, LAB their team in that lab, NONE no team.
 */
@Component
@RequiredArgsConstructor
public class TeamResolver {
    /** The key {@link #memberCounts} uses for players without a team. */
    public static final String SOLO = "solo";

    private final UserRepository userRepository;
    private final TeamRepository teamRepository;
    private final LabTeamMemberRepository memberRepository;
    private final RoomRepository roomRepository;

    /** The user's team in the lab, or null when they play solo there. */
    public Team teamOf(Room room, User user) {
        if (room == null || user == null) {
            return null;
        }
        return switch (room.effectiveTeamMode()) {
            case SITE -> user.getTeam();
            case NONE -> null;
            case LAB -> user.getId() == null ? null : memberRepository.findByRoomIdAndUserId(room.getId(), user.getId())
                    .map(LabTeamMember::getTeam).orElse(null);
        };
    }

    /** What to stamp on a score the user makes in the lab now: their team, and the lab's team mode. */
    public TeamStamp stamp(Room room, User user) {
        Team team = teamOf(room, user);
        return new TeamStamp(team != null ? team.getId() : null, room == null ? null : room.effectiveTeamMode());
    }

    /** Which team each score in the lab counts for, as the lab is set up now. */
    public Credits credits(Room room) {
        return new Credits(room.effectiveTeamMode(), teamsByUser(room),
                teamsIn(room).stream().collect(Collectors.toMap(Team::getId, team -> team, (a, b) -> a)));
    }

    /**
     * A score counts for the team stamped on it when it was made, so moving a player leaves what they scored with
     * their old team. A team since deleted has nothing on the boards. Scores made on no team, stamped under another
     * team mode, or never stamped count for the player's team now: switching the mode regroups everything.
     */
    public record Credits(TeamMode mode, Map<String, Team> current, Map<String, Team> playing) {
        public Team teamOf(String userId, TeamStamp stamp) {
            if (stamp == null || stamp.mode() == null || stamp.mode() != mode) {
                return current(userId);
            }
            // Scored on no team: nothing to stay with, so it counts for their team now
            return stamp.teamId() == null ? current(userId) : playing.get(stamp.teamId());
        }

        /** The user's team in the lab now. */
        public Team current(String userId) {
            return userId == null ? null : current.get(userId);
        }

        /** Whether the score counts for {@code team}. */
        public boolean countsFor(Team team, String userId, TeamStamp stamp) {
            Team credited = teamOf(userId, stamp);
            return team != null && credited != null && credited.getId().equals(team.getId());
        }
    }

    /** Every user's team in the lab, by user id. Users without one are left out. */
    public Map<String, Team> teamsByUser(Room room) {
        Map<String, Team> teams = new HashMap<>();
        switch (room.effectiveTeamMode()) {
            case SITE -> userRepository.findAll().stream().filter(user -> user.getTeam() != null)
                    .forEach(user -> teams.put(user.getId(), user.getTeam()));
            case LAB -> memberRepository.findByRoomId(room.getId())
                    .forEach(member -> teams.put(member.getUser().getId(), member.getTeam()));
            case NONE -> { }
        }
        return teams;
    }

    /** The teams that play in the lab, by name: the site teams, the lab's own, or none. */
    public List<Team> teamsIn(Room room) {
        return switch (room.effectiveTeamMode()) {
            case SITE -> teamRepository.findByLabIdIsNullOrderByNameAsc();
            case LAB -> teamRepository.findByLabIdOrderByNameAsc(room.getId());
            case NONE -> List.of();
        };
    }

    /** Whether the team plays in the lab as it is set up now. */
    public boolean playsIn(Room room, Team team) {
        return team != null && teamsIn(room).stream().anyMatch(other -> other.getId().equals(team.getId()));
    }

    /** Accounts per team id in the lab, with {@link #SOLO} counting everyone without a team. */
    public Map<String, Long> memberCounts(Room room) {
        Map<String, Team> teams = teamsByUser(room);
        Map<String, Long> counts = new HashMap<>();
        for (User user : userRepository.findAll()) {
            Team team = teams.get(user.getId());
            counts.merge(team != null ? team.getId() : SOLO, 1L, Long::sum);
        }
        return counts;
    }

    /** The users on a team in the lab. */
    public List<User> members(Room room, Team team) {
        if (team == null) {
            return List.of();
        }
        if (team.isLabTeam()) {
            return memberRepository.findByTeamId(team.getId()).stream().map(LabTeamMember::getUser).toList();
        }
        return userRepository.findAll().stream()
                .filter(user -> user.getTeam() != null && team.getId().equals(user.getTeam().getId()))
                .toList();
    }

    /** Members of a team wherever it plays: a site team's accounts, or a lab team's members. */
    public List<User> members(Team team) {
        return members(null, team);
    }

    /**
     * Whether the user works in a team or player copy: some lab with a copy per team or player running its environment
     * resolves them to it (their team's, or their own while they have no team there). A copy no lab runs falls back
     * to the site team that owns it, or the player who does.
     */
    public boolean worksIn(User user, LabTracker tracker) {
        return worksIn(user, tracker, room -> true);
    }

    /** As above, counting only the labs {@code counts} accepts; a copy no lab runs still falls back to its owner. */
    public boolean worksIn(User user, LabTracker tracker, Predicate<Room> counts) {
        if (user == null || tracker == null || tracker.isShared()) {
            return false;
        }
        // Only its author works in a test copy (CurrentUser checks it apart; this sends them its updates)
        if (tracker.isTestCopy()) {
            return tracker.getTesterUserId().equals(user.getId());
        }
        String environmentId = tracker.getLabStarted() != null ? tracker.getLabStarted().getId() : null;
        List<Room> rooms = environmentId == null ? List.of() : roomRepository.findAll().stream()
                .filter(room -> room.effectiveMode().ownsCopies() && environmentId.equals(room.getEnvironmentId()))
                .toList();
        if (tracker.isPlayerCopy()) {
            if (!tracker.getOwnerUserId().equals(user.getId())) {
                return false;
            }
            return rooms.isEmpty() || rooms.stream().filter(counts).anyMatch(room -> teamOf(room, user) == null);
        }
        if (rooms.isEmpty()) {
            Team owner = tracker.getLabOwner();
            if (tracker.isSolo()) {
                return user.getTeam() == null;
            }
            if (owner == null) {
                return false;
            }
            return owner.isLabTeam()
                    ? memberRepository.findByTeamId(owner.getId()).stream().anyMatch(member -> member.getUser().getId().equals(user.getId()))
                    : user.getTeam() != null && owner.getId().equals(user.getTeam().getId());
        }
        return rooms.stream().filter(counts).anyMatch(room -> owns(tracker, teamOf(room, user)));
    }

    /** Whether the copy is the team's own. The old solo copy is nobody's now: players without a team get their own. */
    public static boolean owns(LabTracker tracker, Team team) {
        if (tracker.isSolo()) {
            return false;
        }
        return team != null && tracker.getLabOwner() != null && Objects.equals(team.getId(), tracker.getLabOwner().getId());
    }
}
