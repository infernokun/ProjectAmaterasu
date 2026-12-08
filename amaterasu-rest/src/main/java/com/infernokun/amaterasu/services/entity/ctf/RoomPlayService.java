package com.infernokun.amaterasu.services.entity.ctf;

import com.infernokun.amaterasu.components.CurrentUser;
import com.infernokun.amaterasu.components.TeamResolver;
import com.infernokun.amaterasu.models.entities.ctf.TeamPointsAward;
import com.infernokun.amaterasu.repositories.ctf.TeamPointsAwardRepository;
import com.infernokun.amaterasu.models.PointsHistoryEntry;
import com.infernokun.amaterasu.models.entities.Team;
import com.infernokun.amaterasu.exceptions.ResourceNotFoundException;
import com.infernokun.amaterasu.models.entities.User;
import com.infernokun.amaterasu.models.entities.ctf.CTFEntity;
import com.infernokun.amaterasu.models.entities.ctf.CTFEntityAnswer;
import com.infernokun.amaterasu.models.entities.ctf.CTFEntityHintUsage;
import com.infernokun.amaterasu.models.entities.ctf.Hint;
import com.infernokun.amaterasu.models.entities.ctf.Room;
import com.infernokun.amaterasu.models.entities.ctf.RoomUser;
import com.infernokun.amaterasu.models.entities.ctf.dto.play.EnvironmentView;
import com.infernokun.amaterasu.models.entities.ctf.dto.play.LabCard;
import com.infernokun.amaterasu.models.entities.ctf.dto.play.LabChallenge;
import com.infernokun.amaterasu.models.entities.ctf.dto.play.RoomLive;
import com.infernokun.amaterasu.models.entities.ctf.dto.play.RoomOverview;
import com.infernokun.amaterasu.models.entities.ctf.dto.play.RoomOverview.ChallengeState;
import com.infernokun.amaterasu.models.entities.ctf.dto.play.RoomStandings;
import com.infernokun.amaterasu.models.enums.RoomUserStatus;
import com.infernokun.amaterasu.repositories.UserRepository;
import com.infernokun.amaterasu.repositories.ctf.CTFAnswerRepository;
import com.infernokun.amaterasu.repositories.ctf.LabFileRepository;
import com.infernokun.amaterasu.models.entities.ctf.dto.play.LabFileView;
import com.infernokun.amaterasu.services.entity.lab.LabEnvironmentService;
import com.infernokun.amaterasu.utils.ScenarioText;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.function.Function;
import java.util.stream.Collectors;

/** Read models for playing in a room: the room view, the scoreboard and the facilitator's live view. */
@Service
@RequiredArgsConstructor
@Transactional(readOnly = true)
public class RoomPlayService {
    static final Duration RECENT = Duration.ofMinutes(15);
    private static final int FEED_LIMIT = 60;

    private final RoomService roomService;
    private final RoomUserService roomUserService;
    private final CTFEntityService ctfEntityService;
    private final CTFAnswerRepository answerRepository;
    private final UserRepository userRepository;
    private final LabEnvironmentService labEnvironmentService;
    private final CurrentUser currentUser;
    private final LabFileRepository labFileRepository;
    private final TeamResolver teamResolver;
    private final TeamPointsAwardRepository teamAwards;

    public RoomOverview overview(String roomId, String viewerId) {
        Room room = roomService.findByRoomId(roomId);
        if (currentUser.isAuthenticated()) {
            currentUser.requireCanSee(room);
        }
        List<CTFEntity> challenges = playable(ctfEntityService.findCTFEntitiesByRoomId(roomId));
        List<RoomUser> players = players(roomId);
        List<CTFEntityAnswer> answers = answerRepository.findByRoomUserRoomId(roomId);
        LocalDateTime now = LocalDateTime.now();

        Map<String, Long> solves = answers.stream().filter(answer -> Boolean.TRUE.equals(answer.getCorrect()))
                .collect(Collectors.groupingBy(answer -> answer.getCtfEntity().getId(), Collectors.counting()));

        User viewerUser = Optional.ofNullable(viewerId).flatMap(userRepository::findById).orElse(null);
        Optional<RoomUser> viewer = Optional.ofNullable(viewerUser).flatMap(user -> roomUserService.findByUserAndRoom(user, room));
        Map<String, CTFEntityAnswer> mine = viewer.map(roomUser -> answers.stream()
                        .filter(answer -> answer.getRoomUser().getId().equals(roomUser.getId()))
                        .collect(Collectors.toMap(answer -> answer.getCtfEntity().getId(), Function.identity(), (a, b) -> a)))
                .orElse(Map.of());

        Team myTeam = teamResolver.teamOf(room, viewerUser);
        Map<String, Team> teams = teamResolver.teamsByUser(room);
        RoomOverview.Me me = viewer.map(roomUser -> {
            List<RoomUser> ranked = rank(players);
            int rank = ranked.indexOf(ranked.stream()
                    .filter(other -> other.getId().equals(roomUser.getId())).findFirst().orElse(null)) + 1;
            int solved = (int) mine.values().stream().filter(answer -> Boolean.TRUE.equals(answer.getCorrect())).count();
            return new RoomOverview.Me(value(roomUser.getPoints()), rank, solved,
                    myTeam != null ? myTeam.getId() : null, myTeam != null ? myTeam.getName() : null);
        }).orElse(new RoomOverview.Me(0, 0, 0, myTeam != null ? myTeam.getId() : null,
                myTeam != null ? myTeam.getName() : null));

        // Who else on the viewer's team solved each question
        String myTeamId = myTeam != null ? myTeam.getId() : null;
        String myUserId = viewerUser != null ? viewerUser.getId() : null;
        Map<String, List<String>> teammates = new HashMap<>();
        if (myTeamId != null) {
            answers.stream()
                    .filter(answer -> Boolean.TRUE.equals(answer.getCorrect())
                            && !answer.getRoomUser().getUser().getId().equals(myUserId)
                            && myTeamId.equals(teamId(answer.getRoomUser(), teams)))
                    .forEach(answer -> teammates.computeIfAbsent(answer.getCtfEntity().getId(), key -> new ArrayList<>())
                            .add(answer.getRoomUser().getUser().getUsername()));
        }

        List<LabFileView> files = labFileRepository.listByRoom(roomId);
        Map<String, LabFileView> filesByName = files.stream()
                .collect(Collectors.toMap(LabFileView::name, Function.identity(), (a, b) -> a));
        List<RoomOverview.Challenge> views = challenges.stream()
                .map(challenge -> challengeView(challenge, mine.get(challenge.getId()),
                        solves.getOrDefault(challenge.getId(), 0L), now, filesByName,
                        teammates.getOrDefault(challenge.getId(), List.of())))
                .toList();

        boolean canRun = currentUser.isAuthenticated() && currentUser.canRun(room);
        return new RoomOverview(roomInfo(room, canRun), players.size(), teamCount(players, teams), me, views,
                labEnvironmentService.view(room, viewerUser, canRun), files);
    }

    /** Every lab for the Labs list, with the viewer's environment status and progress. */
    public List<LabCard> cards(String viewerId) {
        User viewer = Optional.ofNullable(viewerId).flatMap(userRepository::findById).orElse(null);
        List<LabCard> cards = new ArrayList<>();
        for (Room room : roomService.findAllRooms()) {
            if (!currentUser.canSee(room)) {
                continue;
            }
            List<CTFEntity> challenges = playable(ctfEntityService.findCTFEntitiesByRoomId(room.getId()));
            List<RoomUser> players = players(room.getId());
            Optional<RoomUser> seat = viewer == null ? Optional.empty() : roomUserService.findByUserAndRoom(viewer, room);
            Set<String> playableIds = challenges.stream().map(CTFEntity::getId).collect(Collectors.toSet());
            int solved = seat.map(roomUser -> (int) answerRepository.findByRoomUserId(roomUser.getId()).stream()
                    .filter(answer -> Boolean.TRUE.equals(answer.getCorrect()) && playableIds.contains(answer.getCtfEntity().getId()))
                    .count()).orElse(0);
            boolean canRun = currentUser.isAuthenticated() && currentUser.canRun(room);
            Team team = teamResolver.teamOf(room, viewer);
            cards.add(new LabCard(room.getId(), room.getName(), ScenarioText.summary(room.getScenario()),
                    room.effectiveMode(), labEnvironmentService.view(room, viewer, canRun, false), challenges.size(),
                    players.size(), seat.map(roomUser -> value(roomUser.getPoints())).orElse(0), solved,
                    canRun, team != null ? team.getId() : null, team != null ? team.getName() : null));
        }
        cards.sort(Comparator.comparing(LabCard::name, Comparator.nullsLast(String.CASE_INSENSITIVE_ORDER)));
        return cards;
    }

    /** The lab's environment for the viewer, for refreshing the environment bar alone. */
    public EnvironmentView environment(String roomId, String viewerId) {
        Room room = roomService.findByRoomId(roomId);
        User viewer = Optional.ofNullable(viewerId).flatMap(userRepository::findById).orElse(null);
        return labEnvironmentService.view(room, viewer, currentUser.isAuthenticated() && currentUser.canRun(room));
    }

    /** A playable question's solves, as everyone in the lab may see them. */
    public List<RoomOverview.Solve> solves(String roomId, String challengeId) {
        Room room = roomService.findByRoomId(roomId);
        CTFEntity challenge = playable(ctfEntityService.findCTFEntitiesByRoomId(roomId)).stream()
                .filter(candidate -> candidate.getId().equals(challengeId))
                .findFirst()
                .orElseThrow(() -> new ResourceNotFoundException("No question " + challengeId + " in this lab"));
        if (stateOf(challenge, LocalDateTime.now()) == ChallengeState.LOCKED) {
            return List.of();
        }
        Map<String, Team> teamsByUser = teamResolver.teamsByUser(room);
        List<CTFEntityAnswer> solved = answerRepository.findByCtfEntityId(challenge.getId()).stream()
                .filter(answer -> Boolean.TRUE.equals(answer.getCorrect()) && answer.getSolvedAt() != null
                        && answer.getCreditedBy() == null && answer.getRoomUser() != null
                        && roomId.equals(answer.getRoomUser().getRoom().getId()))
                .sorted(Comparator.comparing(CTFEntityAnswer::getSolvedAt))
                .toList();
        List<RoomOverview.Solve> solves = new ArrayList<>();
        for (CTFEntityAnswer answer : solved) {
            User user = answer.getRoomUser().getUser();
            Team team = teamsByUser.get(user.getId());
            solves.add(new RoomOverview.Solve(solves.size() + 1, user.getUsername(), team != null ? team.getName() : null,
                    toInstant(answer.getSolvedAt())));
        }
        return solves;
    }

    public RoomStandings standings(String roomId) {
        Room room = roomService.findByRoomId(roomId);
        List<RoomUser> ranked = rank(players(roomId));
        Map<String, List<CTFEntityAnswer>> answersByPlayer = answerRepository.findByRoomUserRoomId(roomId).stream()
                .collect(Collectors.groupingBy(answer -> answer.getRoomUser().getId()));
        Instant hourAgo = toInstant(LocalDateTime.now().minusHours(1));
        Map<String, Team> teamsByUser = teamResolver.teamsByUser(room);

        List<RoomStandings.Player> players = new ArrayList<>();
        for (int i = 0; i < ranked.size(); i++) {
            RoomUser roomUser = ranked.get(i);
            List<CTFEntityAnswer> answers = answersByPlayer.getOrDefault(roomUser.getId(), List.of());
            List<RoomStandings.Point> history = history(roomUser);
            Team team = teamsByUser.get(roomUser.getUser().getId());
            Map<String, Integer> byCategory = new TreeMap<>();
            answers.stream().filter(answer -> Boolean.TRUE.equals(answer.getCorrect()))
                    .forEach(answer -> byCategory.merge(categoryOf(answer.getCtfEntity()), 1, Integer::sum));
            players.add(new RoomStandings.Player(
                    i + 1,
                    roomUser.getUser().getId(),
                    roomUser.getUser().getUsername(),
                    team != null ? team.getId() : null,
                    team != null ? team.getName() : null,
                    value(roomUser.getPoints()),
                    (int) answers.stream().filter(answer -> Boolean.TRUE.equals(answer.getCorrect())).count(),
                    answers.stream().mapToInt(answer -> orEmpty(answer.getHintUsages()).size()).sum(),
                    answers.stream().mapToInt(RoomPlayService::wrongAttempts).sum(),
                    answers.stream().map(CTFEntityAnswer::getSolvedAt).filter(Objects::nonNull)
                            .max(Comparator.naturalOrder()).map(RoomPlayService::toInstant).orElse(null),
                    value(roomUser.getPoints()) - totalAt(history, hourAgo),
                    byCategory,
                    history));
        }

        return new RoomStandings(room.getId(), room.getName(),
                room.getCreatedAt() != null ? toInstant(room.getCreatedAt()) : null, players,
                teams(players, teamSizes(room), teamAwards(room), hourAgo));
    }

    public RoomLive live(String roomId) {
        Room room = roomService.findByRoomId(roomId);
        List<RoomUser> players = rank(players(roomId));
        List<CTFEntity> challenges = playable(ctfEntityService.findCTFEntitiesByRoomId(roomId));
        List<CTFEntityAnswer> answers = answerRepository.findByRoomUserRoomId(roomId);
        LocalDateTime since = LocalDateTime.now().minus(RECENT);
        Map<String, Team> teams = teamResolver.teamsByUser(room);

        int solvesRecent = 0;
        int solvesTotal = 0;
        int wrongRecent = 0;
        int hintsUnlocked = 0;
        int hintPoints = 0;
        Map<String, Integer> wrongRecentByChallenge = new HashMap<>();
        List<RoomLive.FeedItem> feed = new ArrayList<>();

        for (CTFEntityAnswer answer : answers) {
            User user = answer.getRoomUser().getUser();
            String team = teamName(answer.getRoomUser(), teams);
            CTFEntity challenge = answer.getCtfEntity();
            if (Boolean.TRUE.equals(answer.getCorrect())) {
                solvesTotal++;
                if (answer.getSolvedAt() != null && answer.getSolvedAt().isAfter(since)) {
                    solvesRecent++;
                }
                if (answer.getSolvedAt() != null) {
                    feed.add(new RoomLive.FeedItem(RoomLive.FeedKind.SOLVE, toInstant(answer.getSolvedAt()),
                            user.getUsername(), team, "solved " + challenge.getQuestion(), null, value(answer.getScore())));
                }
            }
            int wrong = recentWrongAttempts(answer, since);
            wrongRecent += wrong;
            if (wrong > 0) {
                wrongRecentByChallenge.merge(challenge.getId(), wrong, Integer::sum);
            }
            for (CTFEntityHintUsage usage : orEmpty(answer.getHintUsages())) {
                hintsUnlocked++;
                hintPoints += value(usage.getPointsDeducted());
                feed.add(new RoomLive.FeedItem(RoomLive.FeedKind.HINT, toInstant(usage.getUsedAt()), user.getUsername(),
                        team, "unlocked hint " + value(usage.getUsageOrder()) + " on " + challenge.getQuestion(), null,
                        -value(usage.getPointsDeducted())));
            }
        }

        for (RoomUser player : players) {
            for (PointsHistoryEntry entry : orEmpty(player.getPointsHistory())) {
                if (entry.getAwardedBy() != null) {
                    feed.add(new RoomLive.FeedItem(RoomLive.FeedKind.AWARD, toInstant(entry.getTimestamp()),
                            entry.getAwardedBy(), teamName(player, teams), awardText(entry, player),
                            entry.getReason(), value(entry.getPointsChange())));
                }
            }
        }
        for (TeamPointsAward award : teamAwards(room)) {
            feed.add(new RoomLive.FeedItem(RoomLive.FeedKind.AWARD, toInstant(award.getAwardedAt()), award.getAwardedBy(),
                    award.getTeamName(), "awarded the team " + award.getTeamName(), award.getReason(), value(award.getPoints())));
        }
        feed.sort(Comparator.comparing(RoomLive.FeedItem::at, Comparator.nullsLast(Comparator.reverseOrder())));

        Map<String, String> titles = challenges.stream().collect(Collectors.toMap(CTFEntity::getId, CTFEntity::getQuestion));
        RoomLive.TopWrong topWrong = wrongRecentByChallenge.entrySet().stream()
                .filter(entry -> titles.containsKey(entry.getKey()))
                .max(Map.Entry.comparingByValue())
                .map(entry -> new RoomLive.TopWrong(titles.get(entry.getKey()), entry.getValue()))
                .orElse(null);

        Map<String, List<CTFEntityAnswer>> byChallenge = answers.stream()
                .collect(Collectors.groupingBy(answer -> answer.getCtfEntity().getId()));
        List<RoomLive.ChallengeHealth> health = challenges.stream().map(challenge -> {
            List<CTFEntityAnswer> forChallenge = byChallenge.getOrDefault(challenge.getId(), List.of());
            return new RoomLive.ChallengeHealth(
                    challenge.getId(),
                    challenge.getQuestion(),
                    (int) forChallenge.stream().filter(answer -> Boolean.TRUE.equals(answer.getCorrect())).count(),
                    forChallenge.stream().mapToInt(RoomPlayService::wrongAttempts).sum(),
                    (int) forChallenge.stream().filter(answer -> value(answer.getAttempts()) > 0).count(),
                    forChallenge.stream().mapToInt(answer -> orEmpty(answer.getHintUsages()).size()).sum());
        }).sorted(Comparator.comparingInt(RoomLive.ChallengeHealth::wrongAttempts).reversed()
                .thenComparing(RoomLive.ChallengeHealth::title, Comparator.nullsLast(Comparator.naturalOrder()))).toList();

        List<RoomLive.PlayerRef> refs = players.stream().map(player -> new RoomLive.PlayerRef(
                player.getUser().getId(), player.getUser().getUsername(), teamName(player, teams),
                value(player.getPoints()))).toList();

        return new RoomLive(room.getId(), room.getName(), players.size(), teamCount(players, teams), solvesRecent,
                solvesTotal, wrongRecent, topWrong, hintsUnlocked, hintPoints,
                feed.size() > FEED_LIMIT ? feed.subList(0, FEED_LIMIT) : feed, health, refs);
    }

    /**
     * Questions that use a lab definition. Authors and admins see all of them; everyone else only sees
     * released questions in labs they can see.
     */
    public List<LabChallenge> forLab(String labId, String viewerId, boolean seeAll) {
        LocalDateTime now = LocalDateTime.now();
        Map<String, Optional<RoomUser>> seats = new HashMap<>();
        Optional<User> viewer = Optional.ofNullable(viewerId).flatMap(userRepository::findById);
        List<LabChallenge> result = new ArrayList<>();
        // Questions linked to the environment directly, then those of the labs that run it
        Map<String, CTFEntity> uses = new LinkedHashMap<>();
        ctfEntityService.findByLabId(labId).forEach(challenge -> uses.put(challenge.getId(), challenge));
        roomService.findAllRooms().stream().filter(room -> labId.equals(room.getEnvironmentId()))
                .flatMap(room -> ctfEntityService.findCTFEntitiesByRoomId(room.getId()).stream())
                .forEach(challenge -> uses.putIfAbsent(challenge.getId(), challenge));
        for (CTFEntity challenge : uses.values()) {
            Room room = challenge.getRoom();
            if (room == null) {
                continue;
            }
            Optional<RoomUser> seat = seats.computeIfAbsent(room.getId(), id -> viewer
                    .flatMap(user -> roomUserService.findByUserAndRoom(user, room)));
            ChallengeState state = stateOf(challenge, now);
            boolean released = !Boolean.FALSE.equals(challenge.getVisible()) && !Boolean.FALSE.equals(challenge.getIsActive())
                    && state != ChallengeState.LOCKED;
            if (!seeAll && !(room.isLive() && released)) {
                continue;
            }
            boolean solved = seat.flatMap(roomUser -> answerRepository
                            .findByRoomUserIdAndCtfEntityId(roomUser.getId(), challenge.getId()))
                    .map(answer -> Boolean.TRUE.equals(answer.getCorrect())).orElse(false);
            result.add(new LabChallenge(challenge.getId(), challenge.getQuestion(), challenge.getQuestion(), room.getId(),
                    room.getName(), categoryOf(challenge),
                    challenge.getDifficultyLevel() != null ? challenge.getDifficultyLevel().name() : null,
                    value(challenge.getPoints()), state, solved));
        }
        return result;
    }

    private RoomOverview.Challenge challengeView(CTFEntity challenge, CTFEntityAnswer answer, long solves,
                                                 LocalDateTime now, Map<String, LabFileView> files, List<String> teammates) {
        ChallengeState state = stateOf(challenge, now);
        List<RoomOverview.HintView> hints = new ArrayList<>();
        List<Hint> ordered = orEmpty(challenge.getHints()).stream()
                .sorted(Comparator.comparing(Hint::getOrderIndex, Comparator.nullsLast(Comparator.naturalOrder())))
                .toList();
        for (int i = 0; i < ordered.size(); i++) {
            Hint hint = ordered.get(i);
            Optional<CTFEntityHintUsage> usage = answer == null ? Optional.empty() : orEmpty(answer.getHintUsages()).stream()
                    .filter(used -> used.getHint().getId().equals(hint.getId())).findFirst();
            hints.add(new RoomOverview.HintView(hint.getId(), i + 1, value(hint.getCost()),
                    value(hint.getUnlockAfterAttempts()), usage.isPresent(),
                    usage.map(used -> hint.getHint()).orElse(null),
                    usage.map(used -> toInstant(used.getUsedAt())).orElse(null)));
        }
        return new RoomOverview.Challenge(
                challenge.getId(),
                challenge.getQuestion(),
                categoryOf(challenge),
                challenge.getDifficultyLevel() != null ? challenge.getDifficultyLevel().name() : null,
                value(challenge.getPoints()),
                challenge.getAuthor(),
                challenge.getMaxAttempts(),
                solves,
                state,
                toInstant(challenge.getReleaseDate()),
                toInstant(challenge.getExpirationDate()),
                state == ChallengeState.LOCKED ? null : challenge.getDescription(),
                state == ChallengeState.LOCKED ? List.of() : orEmpty(challenge.getAttachments()).stream()
                        .map(name -> {
                            LabFileView file = files.get(name);
                            return new RoomOverview.Attachment(name, file != null ? file.id() : null,
                                    file != null ? file.size() : null);
                        }).toList(),
                state == ChallengeState.LOCKED ? List.of() : hints,
                answer != null ? value(answer.getAttempts()) : 0,
                answer != null && Boolean.TRUE.equals(answer.getCorrect()),
                answer != null ? toInstant(answer.getSolvedAt()) : null,
                teammates);
    }

    /** Whether flags and hints are accepted for a challenge right now. */
    public static ChallengeState stateOf(CTFEntity challenge, LocalDateTime now) {
        if (challenge.getReleaseDate() != null && now.isBefore(challenge.getReleaseDate())) {
            return ChallengeState.LOCKED;
        }
        if (challenge.getExpirationDate() != null && now.isAfter(challenge.getExpirationDate())) {
            return ChallengeState.EXPIRED;
        }
        return ChallengeState.OPEN;
    }

    private RoomOverview.RoomInfo roomInfo(Room room, boolean canRun) {
        String creator = room.getCreator() != null ? room.getCreator().getUsername() : null;
        List<String> facilitators = orEmpty(room.getFacilitators()).stream()
                .map(entry -> userRepository.findById(entry).map(User::getUsername).orElse(entry))
                .toList();
        return new RoomOverview.RoomInfo(room.getId(), room.getName(), room.getSurroundTag(), creator, facilitators,
                room.getScenario(), room.effectiveMode(), canRun, room.effectiveTeamCredit(), room.effectiveTeamMode(),
                currentUser.isAuthenticated() && currentUser.canSeeAdminScenario(room) ? room.getAdminScenario() : null);
    }

    /** Everyone who answered a question or unlocked a hint in the lab. */
    private List<RoomUser> players(String roomId) {
        return roomUserService.findByRoomIdOrderByPointsDesc(roomId).stream()
                .filter(roomUser -> roomUser.getRoomUserStatus() != RoomUserStatus.KICKED
                        && roomUser.getRoomUserStatus() != RoomUserStatus.BANNED)
                .toList();
    }

    private static List<CTFEntity> playable(List<CTFEntity> challenges) {
        return challenges.stream()
                .filter(challenge -> !Boolean.FALSE.equals(challenge.getVisible())
                        && !Boolean.FALSE.equals(challenge.getIsActive()))
                .sorted(CTFEntityService.ROOM_ORDER)
                .toList();
    }

    /** Points first; equal points go to whoever reached them first. */
    static List<RoomUser> rank(List<RoomUser> players) {
        return players.stream().sorted(Comparator
                        .comparing((RoomUser player) -> value(player.getPoints())).reversed()
                        .thenComparing(RoomPlayService::reachedAt, Comparator.nullsLast(Comparator.naturalOrder()))
                        .thenComparing(player -> player.getUser().getUsername(), Comparator.nullsLast(Comparator.naturalOrder())))
                .toList();
    }

    private static LocalDateTime reachedAt(RoomUser player) {
        List<PointsHistoryEntry> history = player.getPointsHistory();
        return history == null || history.isEmpty() ? null : history.getLast().getTimestamp();
    }

    private static List<RoomStandings.Point> history(RoomUser player) {
        List<RoomStandings.Point> points = new ArrayList<>();
        List<PointsHistoryEntry> entries = orEmpty(player.getPointsHistory());
        // History times are stored to the second, so the starting zero must not land after them
        LocalDateTime start = player.getCreatedAt() != null ? player.getCreatedAt().truncatedTo(ChronoUnit.SECONDS) : null;
        if (!entries.isEmpty() && entries.getFirst().getTimestamp() != null
                && (start == null || entries.getFirst().getTimestamp().isBefore(start))) {
            start = entries.getFirst().getTimestamp();
        }
        if (start != null) {
            points.add(new RoomStandings.Point(toInstant(start), 0));
        }
        for (PointsHistoryEntry entry : entries) {
            points.add(new RoomStandings.Point(toInstant(entry.getTimestamp()), value(entry.getTotalPoints())));
        }
        return points;
    }

    private static int totalAt(List<RoomStandings.Point> history, Instant at) {
        int total = 0;
        for (RoomStandings.Point point : history) {
            if (point.at() != null && point.at().isAfter(at)) {
                break;
            }
            total = point.total();
        }
        return total;
    }

    /** Members of each team in the lab, whether or not they played it. */
    private Map<String, Integer> teamSizes(Room room) {
        Map<String, Integer> sizes = new HashMap<>();
        teamResolver.memberCounts(room).forEach((team, count) -> {
            if (!TeamResolver.SOLO.equals(team)) {
                sizes.put(team, count.intValue());
            }
        });
        return sizes;
    }

    /** Points given to teams as a whole, for the teams that play in the lab now. */
    private List<TeamPointsAward> teamAwards(Room room) {
        Set<String> playing = teamResolver.teamsIn(room).stream().map(Team::getId).collect(Collectors.toSet());
        return teamAwards.findByRoomIdOrderByAwardedAtAsc(room.getId()).stream()
                .filter(award -> playing.contains(award.getTeamId())).toList();
    }

    private static String awardText(PointsHistoryEntry entry, RoomUser player) {
        String kind = entry.getKind();
        if ("CREDIT".equals(kind)) {
            return "gave " + player.getUser().getUsername() + " credit";
        }
        if ("RESET".equals(kind)) {
            return "reset " + player.getUser().getUsername() + "'s progress";
        }
        return "awarded " + player.getUser().getUsername();
    }

    static List<RoomStandings.TeamRow> teams(List<RoomStandings.Player> players, Map<String, Integer> sizes,
                                             List<TeamPointsAward> awards, Instant hourAgo) {
        Map<String, List<RoomStandings.Player>> byTeam = new LinkedHashMap<>();
        Map<String, String> names = new HashMap<>();
        players.stream().filter(player -> player.teamId() != null).forEach(player -> {
            byTeam.computeIfAbsent(player.teamId(), key -> new ArrayList<>()).add(player);
            names.putIfAbsent(player.teamId(), player.teamName());
        });
        Map<String, List<TeamPointsAward>> awardsByTeam = new LinkedHashMap<>();
        for (TeamPointsAward award : awards) {
            awardsByTeam.computeIfAbsent(award.getTeamId(), key -> new ArrayList<>()).add(award);
            byTeam.computeIfAbsent(award.getTeamId(), key -> new ArrayList<>());
            names.putIfAbsent(award.getTeamId(), award.getTeamName());
        }

        List<RoomStandings.TeamRow> rows = byTeam.entrySet().stream().map(entry -> {
            List<RoomStandings.Player> members = entry.getValue();
            List<TeamPointsAward> extra = awardsByTeam.getOrDefault(entry.getKey(), List.of());
            int bonus = extra.stream().mapToInt(award -> value(award.getPoints())).sum();
            int bonusLastHour = extra.stream().filter(award -> award.getAwardedAt() != null
                    && toInstant(award.getAwardedAt()).isAfter(hourAgo)).mapToInt(award -> value(award.getPoints())).sum();
            return new RoomStandings.TeamRow(0, entry.getKey(), names.get(entry.getKey()), members.size(),
                    Math.max(members.size(), sizes.getOrDefault(entry.getKey(), 0)),
                    members.stream().mapToInt(RoomStandings.Player::points).sum() + bonus,
                    members.stream().mapToInt(RoomStandings.Player::solves).sum(),
                    members.stream().mapToInt(RoomStandings.Player::hintsUsed).sum(),
                    members.stream().map(RoomStandings.Player::lastSolveAt).filter(Objects::nonNull)
                            .max(Comparator.naturalOrder()).orElse(null),
                    members.stream().mapToInt(RoomStandings.Player::lastHourChange).sum() + bonusLastHour,
                    teamHistory(members, extra));
        }).sorted(Comparator.comparingInt(RoomStandings.TeamRow::points).reversed()
                .thenComparing(row -> row.history().isEmpty() ? null : row.history().getLast().at(),
                        Comparator.nullsLast(Comparator.naturalOrder()))).toList();

        List<RoomStandings.TeamRow> ranked = new ArrayList<>();
        for (int i = 0; i < rows.size(); i++) {
            RoomStandings.TeamRow row = rows.get(i);
            ranked.add(new RoomStandings.TeamRow(i + 1, row.teamId(), row.name(), row.members(), row.teamSize(), row.points(),
                    row.solves(), row.hintsUsed(), row.lastSolveAt(), row.lastHourChange(), row.history()));
        }
        return ranked;
    }

    /** The team's total after every change by any member, and every award to the team as a whole. */
    private static List<RoomStandings.Point> teamHistory(List<RoomStandings.Player> members, List<TeamPointsAward> awards) {
        record Change(Instant at, String member, int total) { }
        List<Change> changes = new ArrayList<>();
        for (RoomStandings.Player member : members) {
            for (RoomStandings.Point point : member.history()) {
                changes.add(new Change(point.at(), member.userId(), point.total()));
            }
        }
        int running = 0;
        for (TeamPointsAward award : awards) {
            running += value(award.getPoints());
            changes.add(new Change(toInstant(award.getAwardedAt()), "team-award", running));
        }
        changes.sort(Comparator.comparing(Change::at, Comparator.nullsFirst(Comparator.naturalOrder())));
        Map<String, Integer> current = new HashMap<>();
        List<RoomStandings.Point> history = new ArrayList<>();
        for (Change change : changes) {
            current.put(change.member(), change.total());
            history.add(new RoomStandings.Point(change.at(),
                    current.values().stream().mapToInt(Integer::intValue).sum()));
        }
        return history;
    }

    private static int wrongAttempts(CTFEntityAnswer answer) {
        return Math.max(0, value(answer.getAttempts()) - (Boolean.TRUE.equals(answer.getCorrect()) ? 1 : 0));
    }

    private static int recentWrongAttempts(CTFEntityAnswer answer, LocalDateTime since) {
        int recent = (int) orEmpty(answer.getAttemptTimes()).stream().filter(time -> time != null && time.isAfter(since)).count();
        boolean solvedRecently = answer.getSolvedAt() != null && answer.getSolvedAt().isAfter(since);
        return Math.max(0, recent - (solvedRecently ? 1 : 0));
    }

    private static int teamCount(List<RoomUser> players, Map<String, Team> teams) {
        return (int) players.stream().map(player -> teamId(player, teams)).filter(Objects::nonNull).distinct().count();
    }

    private static String teamId(RoomUser player, Map<String, Team> teams) {
        Team team = player.getUser() != null ? teams.get(player.getUser().getId()) : null;
        return team != null ? team.getId() : null;
    }

    private static String teamName(RoomUser player, Map<String, Team> teams) {
        Team team = player.getUser() != null ? teams.get(player.getUser().getId()) : null;
        return team != null ? team.getName() : null;
    }

    private static String categoryOf(CTFEntity challenge) {
        return challenge.getCategory() == null || challenge.getCategory().isBlank() ? "General" : challenge.getCategory();
    }

    private static <T> List<T> orEmpty(List<T> list) {
        return list == null ? List.of() : list.stream().filter(Objects::nonNull).toList();
    }

    private static int value(Integer number) {
        return number == null ? 0 : number;
    }

    static Instant toInstant(LocalDateTime time) {
        return time == null ? null : time.atZone(ZoneId.systemDefault()).toInstant();
    }
}
