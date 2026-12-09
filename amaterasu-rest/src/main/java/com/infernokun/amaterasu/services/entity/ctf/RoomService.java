package com.infernokun.amaterasu.services.entity.ctf;

import com.infernokun.amaterasu.exceptions.ResourceInUseException;
import com.infernokun.amaterasu.exceptions.ResourceNotFoundException;
import com.infernokun.amaterasu.models.entities.ctf.CTFEntity;
import com.infernokun.amaterasu.models.enums.CTFType;
import com.infernokun.amaterasu.models.entities.ctf.Room;
import com.infernokun.amaterasu.models.entities.ctf.dto.RoomRules;
import com.infernokun.amaterasu.models.entities.lab.Lab;
import com.infernokun.amaterasu.models.entities.lab.LabTracker;
import com.infernokun.amaterasu.models.enums.EnvironmentMode;
import com.infernokun.amaterasu.models.enums.LabStatus;
import com.infernokun.amaterasu.models.enums.TeamCredit;
import com.infernokun.amaterasu.models.enums.TeamMode;
import com.infernokun.amaterasu.models.entities.Team;
import com.infernokun.amaterasu.repositories.TeamRepository;
import com.infernokun.amaterasu.repositories.ctf.LabTeamMemberRepository;
import com.infernokun.amaterasu.repositories.ctf.TeamPointsAwardRepository;
import com.infernokun.amaterasu.repositories.ctf.RoomRepository;
import com.infernokun.amaterasu.repositories.ctf.RoomUserRepository;
import com.infernokun.amaterasu.repositories.lab.LabRepository;
import com.infernokun.amaterasu.repositories.lab.LabTrackerRepository;
import com.infernokun.amaterasu.repositories.lab.PlayerCopyWaitRepository;
import com.infernokun.amaterasu.utils.ScenarioText;
import org.springframework.transaction.annotation.Transactional;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.Objects;
import java.util.Set;

@Service
@RequiredArgsConstructor
public class RoomService {
    private static final Set<LabStatus> NOT_DEPLOYED = Set.of(LabStatus.STOPPED, LabStatus.DELETED, LabStatus.NONE);

    private final RoomRepository roomRepository;
    private final RoomUserRepository roomUserRepository;
    private final CTFEntityService ctfEntityService;
    private final LabRepository labRepository;
    private final LabTrackerRepository labTrackerRepository;
    private final LabFileService labFileService;
    private final TeamRepository teamRepository;
    private final LabTeamMemberRepository labTeamMemberRepository;
    private final TeamPointsAwardRepository teamPointsAwardRepository;
    private final PlayerCopyWaitRepository playerCopyWaits;

    public List<Room> findAllRooms() {
        return roomRepository.findAll();
    }

    public Room findByRoomName(String roomName) {
        return roomRepository.findByName(roomName)
                .orElseThrow(() -> new ResourceNotFoundException("Room with name '" + roomName + "' not found."));
    }

    public Room findByRoomId(String id) {
        return roomRepository.findById(id).orElseThrow(
                () -> new ResourceNotFoundException("Room with id '" + id + "' not found."));
    }

    public List<Room> findAllByIds(List<String> ids) {
        return roomRepository.findAllByIdIn(ids);
    }

    public Room saveRoom(Room room) { return roomRepository.save(room); }

    public List<Room> saveRooms(List<Room> rooms) {
        rooms.forEach(room -> room.setCategories(RoomCategories.normalize(room.getCategories())));
        return roomRepository.saveAll(rooms);
    }

    /**
     * Deletes a lab with its questions, the answers given and its own teams. Refused while its shared
     * environment or a lab team's copy is deployed; stopped ones go with it. Site team and solo copies
     * belong to the environment, so they stay.
     */
    @Transactional
    public Room deleteRoom(String id) {
        Room room = findByRoomId(id);
        List<LabTracker> shared = labTrackerRepository.findByRoomId(id);
        if (shared.stream().anyMatch(RoomService::deployed)) {
            throw new ResourceInUseException(room.getName() + "'s shared environment is still deployed. Stop it first.");
        }
        List<Team> labTeams = teamRepository.findByLabIdOrderByNameAsc(id);
        List<LabTracker> teamCopies = labTeams.stream()
                .flatMap(team -> labTrackerRepository.findLabTrackersByLabOwner(team).stream()).toList();
        if (teamCopies.stream().anyMatch(RoomService::deployed)) {
            throw new ResourceInUseException("A team of " + room.getName() + " still has its environment deployed. Stop it first.");
        }
        labTrackerRepository.deleteAll(shared);
        labTrackerRepository.deleteAll(teamCopies);
        labTeamMemberRepository.deleteAll(labTeamMemberRepository.findByRoomId(id));
        teamRepository.deleteAll(labTeams);
        teamPointsAwardRepository.deleteAll(teamPointsAwardRepository.findByRoomId(id));
        labFileService.deleteAll(id);
        ctfEntityService.deleteByRoomId(id);
        roomUserRepository.deleteAll(roomUserRepository.findByRoomId(id));
        playerCopyWaits.clear(id);
        roomRepository.delete(room);
        return room;
    }

    /** A trimmed, unused room name. */
    public String requireUniqueName(String name, String exceptId) {
        String trimmed = name == null ? "" : name.trim();
        if (trimmed.isEmpty()) {
            throw new IllegalArgumentException("Lab name required");
        }
        boolean taken = roomRepository.findAll().stream()
                .anyMatch(other -> trimmed.equalsIgnoreCase(other.getName()) && !other.getId().equals(exceptId));
        if (taken) {
            throw new IllegalArgumentException("A lab named " + trimmed + " already exists");
        }
        return trimmed;
    }

    public String requireScenario(String scenario) {
        if (scenario == null || scenario.isBlank()) {
            throw new IllegalArgumentException("A lab needs a scenario: the situation, objectives, how to get in and the rules");
        }
        if (scenario.length() > ScenarioText.MAX_LENGTH) {
            throw new IllegalArgumentException("Keep the scenario under " + ScenarioText.MAX_LENGTH + " characters");
        }
        return scenario.strip();
    }

    /** Blank clears the admin scenario. */
    public String adminScenario(String adminScenario) {
        if (adminScenario == null || adminScenario.isBlank()) {
            return null;
        }
        if (adminScenario.length() > ScenarioText.MAX_LENGTH) {
            throw new IllegalArgumentException("Keep the admin scenario under " + ScenarioText.MAX_LENGTH + " characters");
        }
        return adminScenario.strip();
    }

    /** Sets a new lab's environment: none, or a lab definition run shared or per team. */
    public void applyEnvironment(Room room, EnvironmentMode mode, String environmentId) {
        if (mode == EnvironmentMode.NONE) {
            room.setEnvironment(null);
            room.setEnvironmentMode(EnvironmentMode.NONE);
            return;
        }
        if (environmentId == null || environmentId.isBlank()) {
            throw new IllegalArgumentException("Pick the environment players work in, or choose no environment");
        }
        Lab environment = labRepository.findById(environmentId)
                .orElseThrow(() -> new ResourceNotFoundException("Environment " + environmentId + " not found"));
        room.setEnvironment(environment);
        room.setEnvironmentMode(mode);
    }

    /** Changes an existing lab's environment; refused while its shared copy is deployed. */
    public void changeEnvironment(Room room, EnvironmentMode mode, String environmentId) {
        // PER_TEAM and PER_PLAYER run the same way, so switching between them changes nothing
        boolean same = (mode == room.effectiveMode() || mode.ownsCopies() && room.effectiveMode().ownsCopies())
                && (mode == EnvironmentMode.NONE || Objects.equals(environmentId, room.getEnvironmentId()));
        if (same) {
            return;
        }
        if (labTrackerRepository.findByRoomId(room.getId()).stream().anyMatch(RoomService::deployed)) {
            throw new ResourceInUseException(room.getName() + "'s shared environment is deployed. Stop it before changing the environment.");
        }
        applyEnvironment(room, mode, environmentId);
        if (!mode.ownsCopies()) {
            playerCopyWaits.clear(room.getId());
        }
    }

    static final int MAX_PLAYER_COPIES = 500;

    /** Sets how many player copies may run at once; 0 or less clears the limit. Null leaves it as it is. */
    public void applyPlayerCopyLimit(Room room, Integer maxPlayerCopies) {
        if (maxPlayerCopies == null) {
            return;
        }
        if (maxPlayerCopies > MAX_PLAYER_COPIES) {
            throw new IllegalArgumentException("A lab runs at most " + MAX_PLAYER_COPIES + " player copies at once");
        }
        room.setMaxPlayerCopies(maxPlayerCopies < 1 ? null : maxPlayerCopies);
    }

    static final int MAX_PREPARE_LEAD_MINUTES = 240;

    /** The schedule switch and the roster's lead time; null leaves each as it is. */
    public void applyRunSettings(Room room, Boolean autoRun, Integer prepareLeadMinutes) {
        if (autoRun != null) {
            room.setAutoRun(autoRun);
        }
        if (prepareLeadMinutes != null) {
            if (prepareLeadMinutes < 0 || prepareLeadMinutes > MAX_PREPARE_LEAD_MINUTES) {
                throw new IllegalArgumentException("Prepare copies 0 to " + MAX_PREPARE_LEAD_MINUTES + " minutes before the lab opens");
            }
            room.setPrepareLeadMinutes(prepareLeadMinutes);
        }
    }

    /**
     * Publishes a draft once it is playable: it has questions with flags and, if it runs an environment,
     * that environment is published. Back to draft is always allowed.
     */
    public void changePublished(Room room, boolean published) {
        if (published && !room.isLive()) {
            List<CTFEntity> questions = ctfEntityService.findCTFEntitiesByRoomId(room.getId());
            if (questions.isEmpty()) {
                throw new IllegalStateException("Add at least one question before publishing " + room.getName());
            }
            if (questions.stream().anyMatch(question -> !answerable(question))) {
                throw new IllegalStateException("Every question needs a flag (or, for code and check questions, a check id) before "
                        + room.getName() + " is published");
            }
            if (room.getEnvironment() != null && !Boolean.TRUE.equals(room.getEnvironment().getPublished())) {
                throw new IllegalStateException(room.getEnvironment().getName() + " is still a draft. Publish the environment first.");
            }
        }
        room.setPublished(published);
    }

    /** A flag question needs a flag; code and check questions are judged by their check instead. */
    static boolean answerable(CTFEntity question) {
        if (question.getCtfType() == CTFType.CODE || question.getCtfType() == CTFType.CHECK) {
            return question.getCheckId() != null && !question.getCheckId().isBlank();
        }
        return question.getFlags() != null
                && question.getFlags().stream().anyMatch(flag -> flag.getFlag() != null && !flag.getFlag().isBlank());
    }

    static final int MAX_ANSWERS_PER_MINUTE = 600;

    /** Replaces the lab's clock, scoreboard freeze and answer rate; left as they are when null. */
    public void applyRules(Room room, RoomRules rules) {
        if (rules == null) {
            return;
        }
        if (rules.opensAt() != null && rules.closesAt() != null && !rules.closesAt().isAfter(rules.opensAt())) {
            throw new IllegalArgumentException("The lab has to close after it opens");
        }
        Integer rate = rules.answersPerMinute();
        if (rate != null && (rate < 0 || rate > MAX_ANSWERS_PER_MINUTE)) {
            throw new IllegalArgumentException("Answers per minute is 0 for no limit, or up to " + MAX_ANSWERS_PER_MINUTE);
        }
        room.setOpensAt(rules.opensAt());
        room.setClosesAt(rules.closesAt());
        room.setFreezeAt(rules.freezeAt());
        room.setAnswersPerMinute(rate == null || rate == 0 ? 0 : rate);
    }

    /** Sets how a team's solves count in the lab; left as it is when null. */
    public void applyTeamCredit(Room room, TeamCredit credit) {
        if (credit != null) {
            room.setTeamCredit(credit);
        }
    }

    /**
     * Changes whose teams count in the lab. Leaving LAB is refused while one of the lab's teams has its
     * copy deployed, since nobody could reach it.
     */
    public void changeTeamMode(Room room, TeamMode mode) {
        if (mode == null || mode == room.effectiveTeamMode()) {
            return;
        }
        if (room.effectiveTeamMode() == TeamMode.LAB) {
            boolean deployed = teamRepository.findByLabIdOrderByNameAsc(room.getId()).stream()
                    .flatMap(team -> labTrackerRepository.findLabTrackersByLabOwner(team).stream())
                    .anyMatch(RoomService::deployed);
            if (deployed) {
                throw new ResourceInUseException("Stop the lab teams' environments before " + room.getName()
                        + " stops using its own teams");
            }
        }
        room.setTeamMode(mode);
    }

    static boolean deployed(LabTracker tracker) {
        return tracker.getLabStatus() != null && !NOT_DEPLOYED.contains(tracker.getLabStatus());
    }
}
