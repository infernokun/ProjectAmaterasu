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
import com.infernokun.amaterasu.models.entities.ctf.dto.play.AnswerFacts;
import com.infernokun.amaterasu.models.entities.ctf.dto.play.EnvironmentView;
import com.infernokun.amaterasu.models.entities.ctf.dto.play.HintFacts;
import com.infernokun.amaterasu.models.entities.ctf.dto.play.RoomCount;
import com.infernokun.amaterasu.models.entities.ctf.dto.play.LabCard;
import com.infernokun.amaterasu.models.entities.ctf.dto.play.LabChallenge;
import com.infernokun.amaterasu.models.entities.ctf.dto.play.RoomLive;
import com.infernokun.amaterasu.models.entities.ctf.dto.play.RoomOverview;
import com.infernokun.amaterasu.models.entities.ctf.dto.play.RoomOverview.ChallengeState;
import com.infernokun.amaterasu.models.entities.ctf.dto.play.RoomStandings;
import com.infernokun.amaterasu.models.enums.LabPhase;
import com.infernokun.amaterasu.models.enums.RoomUserStatus;
import com.infernokun.amaterasu.repositories.UserRepository;
import com.infernokun.amaterasu.repositories.ctf.CTFAnswerRepository;
import com.infernokun.amaterasu.repositories.ctf.LabFileRepository;
import com.infernokun.amaterasu.repositories.ctf.LabTeamMemberRepository;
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
    private final LabTeamMemberRepository labTeamMembers;
    private final LabFileService labFileService;

    public RoomOverview overview(String roomId, String viewerId) {
        Room room = roomService.findByRoomId(roomId);
        if (currentUser.isAuthenticated()) {
            currentUser.requireCanSee(room);
        }
        Instant clock = Instant.now();
        boolean staff = isStaff(room);
        Instant frozenAt = staff ? null : room.frozenAt(clock);
        // Before the lab opens players see it, but not its questions
        boolean hidden = room.phaseAt(clock) == LabPhase.UPCOMING && !isAuthor(room);
        List<CTFEntity> challenges = hidden ? List.of() : playable(ctfEntityService.findCTFEntitiesByRoomId(roomId));
        List<RoomUser> players = players(roomId);
        List<AnswerFacts> answers = answerRepository.factsByRoom(roomId);
        LocalDateTime now = LocalDateTime.now();

        Map<String, Long> solves = answers.stream().filter(answer -> solvedBy(answer, frozenAt))
                .collect(Collectors.groupingBy(AnswerFacts::questionId, Collectors.counting()));

        User viewerUser = Optional.ofNullable(viewerId).flatMap(userRepository::findById).orElse(null);
        Optional<RoomUser> viewer = Optional.ofNullable(viewerUser).flatMap(user -> roomUserService.findByUserAndRoom(user, room));
        // Only the viewer's own records in full, for their hints and attempts
        Map<String, CTFEntityAnswer> mine = viewer.map(roomUser -> answerRepository.findByRoomUserId(roomUser.getId()).stream()
                        .collect(Collectors.toMap(answer -> answer.getCtfEntity().getId(), Function.identity(), (a, b) -> a)))
                .orElse(Map.of());

        Team myTeam = teamResolver.teamOf(room, viewerUser);
        TeamResolver.Credits credits = teamResolver.credits(room);
        Map<String, Team> teams = credits.current();
        RoomOverview.Me me = viewer.map(roomUser -> {
            List<RoomUser> ranked = rank(players, frozenAt);
            int rank = ranked.indexOf(ranked.stream()
                    .filter(other -> other.getId().equals(roomUser.getId())).findFirst().orElse(null)) + 1;
            int solved = (int) mine.values().stream().filter(answer -> Boolean.TRUE.equals(answer.getCorrect())).count();
            return new RoomOverview.Me(value(roomUser.getPoints()), rank, solved,
                    myTeam != null ? myTeam.getId() : null, myTeam != null ? myTeam.getName() : null);
        }).orElse(new RoomOverview.Me(0, 0, 0, myTeam != null ? myTeam.getId() : null,
                myTeam != null ? myTeam.getName() : null));

        // Who else solved each question for the viewer's team
        String myUserId = viewerUser != null ? viewerUser.getId() : null;
        Map<String, List<String>> teammates = new HashMap<>();
        if (myTeam != null) {
            answers.stream()
                    .filter(answer -> Boolean.TRUE.equals(answer.correct())
                            && !answer.userId().equals(myUserId)
                            && credits.countsFor(myTeam, answer.userId(), answer.teamStamp()))
                    .forEach(answer -> teammates.computeIfAbsent(answer.questionId(), key -> new ArrayList<>())
                            .add(answer.username()));
        }

        // What the viewer has solved, with the team's solves when they count for everyone on it
        Set<String> solvedIds = mine.values().stream().filter(answer -> Boolean.TRUE.equals(answer.getCorrect()))
                .map(answer -> answer.getCtfEntity().getId()).collect(Collectors.toCollection(java.util.HashSet::new));
        if (room.effectiveTeamCredit() == com.infernokun.amaterasu.models.enums.TeamCredit.SHARED_SOLVES) {
            solvedIds.addAll(teammates.keySet());
        }
        Map<String, String> titles = challenges.stream()
                .collect(Collectors.toMap(CTFEntity::getId, challenge -> Objects.toString(challenge.getQuestion(), ""), (a, b) -> a));

        List<LabFileView> files = labFileRepository.listByRoom(roomId);
        // Locked questions' files stay off the list too
        List<LabFileView> shown = labFileService.visible(room, viewerId);
        Map<String, LabFileView> filesByName = files.stream()
                .collect(Collectors.toMap(LabFileView::name, Function.identity(), (a, b) -> a));
        List<RoomOverview.Challenge> views = challenges.stream()
                .map(challenge -> challengeView(challenge, mine.get(challenge.getId()),
                        solves.getOrDefault(challenge.getId(), 0L), now, filesByName,
                        teammates.getOrDefault(challenge.getId(), List.of()),
                        Prerequisites.unmet(challenge, solvedIds, titles.keySet()).stream()
                                .map(id -> new RoomOverview.Requirement(id, titles.get(id))).toList()))
                .toList();

        boolean canRun = currentUser.isAuthenticated() && currentUser.canRun(room);
        return new RoomOverview(roomInfo(room, canRun, clock, frozenAt != null), players.size(), teamCount(players, teams), me, views,
                labEnvironmentService.view(room, viewerUser, canRun), shown);
    }

    /** Every lab for the Labs list, with the viewer's environment status and progress. */
    public List<LabCard> cards(String viewerId) {
        User viewer = Optional.ofNullable(viewerId).flatMap(userRepository::findById).orElse(null);
        // Counts for every lab at once, not each lab's questions, seats and answers
        Map<String, Long> questions = byRoom(ctfEntityService.playableCountsByRoom());
        Map<String, Long> seated = byRoom(roomUserService.countsByRoom(List.of(RoomUserStatus.KICKED, RoomUserStatus.BANNED)));
        Map<String, RoomUser> seats = new HashMap<>();
        Map<String, Long> solvedByRoom = Map.of();
        Map<String, Team> labTeams = new HashMap<>();
        if (viewer != null && viewer.getId() != null) {
            roomUserService.findAllByUserId(viewer.getId()).stream().filter(seat -> seat.getRoom() != null)
                    .forEach(seat -> seats.putIfAbsent(seat.getRoom().getId(), seat));
            solvedByRoom = byRoom(answerRepository.playableSolvesByRoom(viewer.getId()));
            labTeamMembers.findByUserId(viewer.getId()).stream()
                    .filter(member -> member.getRoomId() != null && member.getTeam() != null)
                    .forEach(member -> labTeams.putIfAbsent(member.getRoomId(), member.getTeam()));
        }
        List<LabCard> cards = new ArrayList<>();
        for (Room room : roomService.findAllRooms()) {
            if (!currentUser.canSee(room)) {
                continue;
            }
            Optional<RoomUser> seat = Optional.ofNullable(seats.get(room.getId()));
            int solved = seat.isPresent() ? solvedByRoom.getOrDefault(room.getId(), 0L).intValue() : 0;
            boolean canRun = currentUser.isAuthenticated() && currentUser.canRun(room);
            Team team = teamOf(room, viewer, labTeams);
            cards.add(new LabCard(room.getId(), room.getName(), ScenarioText.summary(room.getScenario()),
                    List.copyOf(orEmpty(room.getCategories())),
                    room.effectiveMode(), labEnvironmentService.view(room, viewer, canRun, false),
                    questions.getOrDefault(room.getId(), 0L).intValue(), seated.getOrDefault(room.getId(), 0L).intValue(),
                    seat.map(roomUser -> value(roomUser.getPoints())).orElse(0), solved,
                    canRun, team != null ? team.getId() : null, team != null ? team.getName() : null));
        }
        cards.sort(Comparator.comparing(LabCard::name, Comparator.nullsLast(String.CASE_INSENSITIVE_ORDER)));
        return cards;
    }

    private static Map<String, Long> byRoom(List<RoomCount> counts) {
        return counts.stream().collect(Collectors.toMap(RoomCount::roomId, RoomCount::count, Long::sum));
    }

    /** As {@link TeamResolver#teamOf}, with the viewer's lab teams looked up once for every lab. */
    private static Team teamOf(Room room, User viewer, Map<String, Team> labTeams) {
        if (viewer == null) {
            return null;
        }
        return switch (room.effectiveTeamMode()) {
            case SITE -> viewer.getTeam();
            case NONE -> null;
            case LAB -> labTeams.get(room.getId());
        };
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
        Instant clock = Instant.now();
        if (stateOf(challenge, LocalDateTime.now()) == ChallengeState.LOCKED
                || (room.phaseAt(clock) == LabPhase.UPCOMING && !isAuthor(room))) {
            return List.of();
        }
        Instant frozenAt = isStaff(room) ? null : room.frozenAt(clock);
        TeamResolver.Credits credits = teamResolver.credits(room);
        List<AnswerFacts> solved = answerRepository.factsByRoomAndQuestion(roomId, challenge.getId()).stream()
                .filter(answer -> solvedBy(answer, frozenAt) && answer.solvedAt() != null && answer.creditedBy() == null)
                .sorted(Comparator.comparing(AnswerFacts::solvedAt))
                .toList();
        List<RoomOverview.Solve> solves = new ArrayList<>();
        for (AnswerFacts answer : solved) {
            Team team = credits.teamOf(answer.userId(), answer.teamStamp());
            solves.add(new RoomOverview.Solve(solves.size() + 1, answer.username(), team != null ? team.getName() : null,
                    toInstant(answer.solvedAt())));
        }
        return solves;
    }

    /** Live for the lab's staff; for everyone else as of the scoreboard freeze once it has passed. */
    public RoomStandings standings(String roomId) {
        Room room = roomService.findByRoomId(roomId);
        return standings(room, isStaff(room) ? null : room.frozenAt(Instant.now()));
    }

    /** Each team's live points in the lab, as the Teams board shows them to staff. */
    public List<RoomStandings.TeamRow> teamPoints(Room room) {
        return standings(room, null).teams();
    }

    /** The standings as they were at {@code cutoff}, or as they are now when it is null. */
    RoomStandings standings(Room room, Instant cutoff) {
        String roomId = room.getId();
        List<RoomUser> seated = players(roomId).stream()
                .filter(player -> cutoff == null || player.getCreatedAt() == null || !toInstant(player.getCreatedAt()).isAfter(cutoff))
                .toList();
        List<RoomUser> ranked = rank(seated, cutoff);
        Map<String, List<AnswerFacts>> answersByPlayer = answerRepository.factsByRoom(roomId).stream()
                .collect(Collectors.groupingBy(AnswerFacts::roomUserId));
        Map<String, List<HintFacts>> hintsByAnswer = hintsByAnswer(roomId);
        Map<String, String> categories = ctfEntityService.findCTFEntitiesByRoomId(roomId).stream()
                .collect(Collectors.toMap(CTFEntity::getId, RoomPlayService::categoryOf, (a, b) -> a));
        Instant hourAgo = (cutoff != null ? cutoff : Instant.now()).minus(Duration.ofHours(1));
        TeamResolver.Credits credits = teamResolver.credits(room);
        Map<String, Team> teamsByUser = credits.current();

        List<RoomStandings.Player> players = new ArrayList<>();
        for (int i = 0; i < ranked.size(); i++) {
            RoomUser roomUser = ranked.get(i);
            List<AnswerFacts> answers = answersByPlayer.getOrDefault(roomUser.getId(), List.of());
            List<AnswerFacts> solved = answers.stream().filter(answer -> solvedBy(answer, cutoff)).toList();
            List<RoomStandings.Point> history = upTo(history(roomUser), cutoff);
            int points = cutoff == null ? value(roomUser.getPoints()) : history.isEmpty() ? 0 : history.getLast().total();
            Team team = teamsByUser.get(roomUser.getUser().getId());
            Map<String, Integer> byCategory = new TreeMap<>();
            solved.forEach(answer -> byCategory.merge(categories.getOrDefault(answer.questionId(), "General"), 1, Integer::sum));
            players.add(new RoomStandings.Player(
                    i + 1,
                    roomUser.getUser().getId(),
                    roomUser.getUser().getUsername(),
                    team != null ? team.getId() : null,
                    team != null ? team.getName() : null,
                    points,
                    solved.size(),
                    answers.stream().mapToInt(answer -> (int) hintsByAnswer.getOrDefault(answer.id(), List.of()).stream()
                            .filter(usage -> cutoff == null || !isAfter(usage.usedAt(), cutoff)).count()).sum(),
                    answers.stream().mapToInt(answer -> wrongAttempts(answer, cutoff)).sum(),
                    solved.stream().map(AnswerFacts::solvedAt).filter(Objects::nonNull)
                            .max(Comparator.naturalOrder()).map(RoomPlayService::toInstant).orElse(null),
                    points - totalAt(history, hourAgo),
                    byCategory,
                    history));
        }

        List<TeamPointsAward> awards = teamAwards(room).stream()
                .filter(award -> cutoff == null || !isAfter(award.getAwardedAt(), cutoff)).toList();
        Scores scores = new Scores(seated, answersByPlayer, hintsByAnswer, credits, cutoff);
        return new RoomStandings(room.getId(), room.getName(),
                room.getCreatedAt() != null ? toInstant(room.getCreatedAt()) : null, players,
                teams(players, scores, teamSizes(room), awards, hourAgo), cutoff);
    }

    public RoomLive live(String roomId) {
        Room room = roomService.findByRoomId(roomId);
        List<RoomUser> players = rank(players(roomId));
        List<CTFEntity> questions = ctfEntityService.findCTFEntitiesByRoomId(roomId);
        List<CTFEntity> challenges = playable(questions);
        Map<String, String> questionTitles = questions.stream()
                .collect(Collectors.toMap(CTFEntity::getId, question -> Objects.toString(question.getQuestion(), ""), (a, b) -> a));
        List<AnswerFacts> answers = answerRepository.factsByRoom(roomId);
        Map<String, List<HintFacts>> hintsByAnswer = hintsByAnswer(roomId);
        LocalDateTime since = LocalDateTime.now().minus(RECENT);
        TeamResolver.Credits credits = teamResolver.credits(room);
        Map<String, Team> teams = credits.current();

        int solvesRecent = 0;
        int solvesTotal = 0;
        int wrongRecent = 0;
        int hintsUnlocked = 0;
        int hintPoints = 0;
        Map<String, Integer> wrongRecentByChallenge = new HashMap<>();
        List<RoomLive.FeedItem> feed = new ArrayList<>();

        for (AnswerFacts answer : answers) {
            String team = name(credits.teamOf(answer.userId(), answer.teamStamp()));
            String question = questionTitles.getOrDefault(answer.questionId(), "");
            if (Boolean.TRUE.equals(answer.correct())) {
                solvesTotal++;
                if (answer.solvedAt() != null && answer.solvedAt().isAfter(since)) {
                    solvesRecent++;
                }
                if (answer.solvedAt() != null) {
                    feed.add(new RoomLive.FeedItem(RoomLive.FeedKind.SOLVE, toInstant(answer.solvedAt()),
                            answer.username(), team, "solved " + question, null, value(answer.score())));
                }
            }
            int wrong = recentWrongAttempts(answer, since);
            wrongRecent += wrong;
            if (wrong > 0) {
                wrongRecentByChallenge.merge(answer.questionId(), wrong, Integer::sum);
            }
            for (HintFacts usage : hintsByAnswer.getOrDefault(answer.id(), List.of())) {
                hintsUnlocked++;
                hintPoints += value(usage.pointsDeducted());
                feed.add(new RoomLive.FeedItem(RoomLive.FeedKind.HINT, toInstant(usage.usedAt()), answer.username(),
                        name(credits.teamOf(answer.userId(), usage.teamStamp())), "unlocked hint " + value(usage.usageOrder()) + " on " + question, null,
                        -value(usage.pointsDeducted())));
            }
        }

        for (RoomUser player : players) {
            for (PointsHistoryEntry entry : orEmpty(player.getPointsHistory())) {
                if (entry.getAwardedBy() != null) {
                    feed.add(new RoomLive.FeedItem(RoomLive.FeedKind.AWARD, toInstant(entry.getTimestamp()),
                            entry.getAwardedBy(), name(credits.teamOf(player.getUser().getId(), entry.teamStamp())),
                            awardText(entry, player),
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

        Map<String, List<AnswerFacts>> byChallenge = answers.stream()
                .collect(Collectors.groupingBy(AnswerFacts::questionId));
        List<RoomLive.ChallengeHealth> health = challenges.stream().map(challenge -> {
            List<AnswerFacts> forChallenge = byChallenge.getOrDefault(challenge.getId(), List.of());
            return new RoomLive.ChallengeHealth(
                    challenge.getId(),
                    challenge.getQuestion(),
                    (int) forChallenge.stream().filter(answer -> Boolean.TRUE.equals(answer.correct())).count(),
                    forChallenge.stream().mapToInt(RoomPlayService::wrongAttempts).sum(),
                    (int) forChallenge.stream().filter(answer -> value(answer.attempts()) > 0).count(),
                    forChallenge.stream().mapToInt(answer -> hintsByAnswer.getOrDefault(answer.id(), List.of()).size()).sum());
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
                    && state != ChallengeState.LOCKED && room.phaseAt(Instant.now()) != LabPhase.UPCOMING;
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
                                                 LocalDateTime now, Map<String, LabFileView> files, List<String> teammates,
                                                 List<RoomOverview.Requirement> requires) {
        ChallengeState state = stateOf(challenge, now);
        if (state == ChallengeState.OPEN && !requires.isEmpty()) {
            state = ChallengeState.LOCKED;
        }
        // Held back by its prerequisites: the title shows, the rest waits
        boolean hide = state == ChallengeState.LOCKED || !requires.isEmpty();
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
                // Extra attempts staff gave this player count as their limit
                CTFEntityAnswer.attemptLimit(challenge.getMaxAttempts(), answer != null ? answer.getExtraAttempts() : null),
                solves,
                state,
                toInstant(challenge.getReleaseDate()),
                toInstant(challenge.getExpirationDate()),
                hide ? null : challenge.getDescription(),
                hide ? List.of() : orEmpty(challenge.getAttachments()).stream()
                        .map(name -> {
                            LabFileView file = files.get(name);
                            return new RoomOverview.Attachment(name, file != null ? file.id() : null,
                                    file != null ? file.size() : null);
                        }).toList(),
                hide ? List.of() : hints,
                answer != null ? value(answer.getAttempts()) : 0,
                answer != null && Boolean.TRUE.equals(answer.getCorrect()),
                answer != null ? toInstant(answer.getSolvedAt()) : null,
                teammates,
                requires,
                challenge.runsInLab() ? challenge.getCtfType().name() : "FLAG",
                challenge.getLanguage(),
                hide ? null : challenge.getStarterCode());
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

    private RoomOverview.RoomInfo roomInfo(Room room, boolean canRun, Instant clock, boolean frozen) {
        String creator = room.getCreator() != null ? room.getCreator().getUsername() : null;
        List<String> facilitators = orEmpty(room.getFacilitators()).stream()
                .map(entry -> userRepository.findById(entry).map(User::getUsername).orElse(entry))
                .toList();
        return new RoomOverview.RoomInfo(room.getId(), room.getName(), room.getSurroundTag(), creator, facilitators,
                List.copyOf(orEmpty(room.getCategories())),
                room.getScenario(), room.effectiveMode(), canRun, room.effectiveTeamCredit(), room.effectiveTeamMode(),
                currentUser.isAuthenticated() && currentUser.canSeeAdminScenario(room) ? room.getAdminScenario() : null,
                room.phaseAt(clock), room.getOpensAt(), room.getClosesAt(), room.getFreezeAt(), frozen, room.answersClosed(),
                room.getAnswersPerMinute(), clock,
                room.effectiveMode() == com.infernokun.amaterasu.models.enums.EnvironmentMode.NONE ? null : room.runState());
    }

    /** Admins and the lab's facilitators, who always see it live. */
    private boolean isStaff(Room room) {
        return currentUser.isAuthenticated() && currentUser.canRun(room);
    }

    /** Staff and authors, who see a lab's questions before it opens. */
    private boolean isAuthor(Room room) {
        return currentUser.isAuthenticated() && currentUser.canSeeAdminScenario(room);
    }

    /** A correct answer, solved by {@code cutoff} when there is one. */
    private static boolean solvedBy(AnswerFacts answer, Instant cutoff) {
        return Boolean.TRUE.equals(answer.correct())
                && (cutoff == null || (answer.solvedAt() != null && !isAfter(answer.solvedAt(), cutoff)));
    }

    /** The lab's unlocked hints by answer record. */
    private Map<String, List<HintFacts>> hintsByAnswer(String roomId) {
        return answerRepository.hintFactsByRoom(roomId).stream().collect(Collectors.groupingBy(HintFacts::answerId));
    }

    private static boolean isAfter(LocalDateTime time, Instant cutoff) {
        return time != null && toInstant(time).isAfter(cutoff);
    }

    private static List<RoomStandings.Point> upTo(List<RoomStandings.Point> history, Instant cutoff) {
        return cutoff == null ? history
                : history.stream().filter(point -> point.at() == null || !point.at().isAfter(cutoff)).toList();
    }

    /** Everyone who answered a question or unlocked a hint in the lab. */
    private List<RoomUser> players(String roomId) {
        return roomUserService.findByRoomIdOrderByPointsDesc(roomId).stream()
                .filter(roomUser -> roomUser.getRoomUserStatus() != RoomUserStatus.KICKED
                        && roomUser.getRoomUserStatus() != RoomUserStatus.BANNED)
                .toList();
    }

    static List<CTFEntity> playable(List<CTFEntity> challenges) {
        return challenges.stream()
                .filter(challenge -> !Boolean.FALSE.equals(challenge.getVisible())
                        && !Boolean.FALSE.equals(challenge.getIsActive()))
                .sorted(CTFEntityService.ROOM_ORDER)
                .toList();
    }

    /** Points first; equal points go to whoever reached them first. */
    static List<RoomUser> rank(List<RoomUser> players) {
        return rank(players, null);
    }

    /** As {@link #rank(List)}, with points as they were at {@code cutoff} when there is one. */
    static List<RoomUser> rank(List<RoomUser> players, Instant cutoff) {
        return players.stream().sorted(Comparator
                        .comparing((RoomUser player) -> pointsAt(player, cutoff)).reversed()
                        .thenComparing(player -> reachedAt(player, cutoff), Comparator.nullsLast(Comparator.naturalOrder()))
                        .thenComparing(player -> player.getUser().getUsername(), Comparator.nullsLast(Comparator.naturalOrder())))
                .toList();
    }

    private static int pointsAt(RoomUser player, Instant cutoff) {
        if (cutoff == null) {
            return value(player.getPoints());
        }
        List<RoomStandings.Point> history = upTo(history(player), cutoff);
        return history.isEmpty() ? 0 : history.getLast().total();
    }

    private static LocalDateTime reachedAt(RoomUser player, Instant cutoff) {
        List<PointsHistoryEntry> history = orEmpty(player.getPointsHistory()).stream()
                .filter(entry -> cutoff == null || !isAfter(entry.getTimestamp(), cutoff)).toList();
        return history.isEmpty() ? null : history.getLast().getTimestamp();
    }

    private static List<RoomStandings.Point> history(RoomUser player) {
        List<RoomStandings.Point> points = new ArrayList<>();
        List<PointsHistoryEntry> entries = orEmpty(player.getPointsHistory());
        LocalDateTime start = startOf(player);
        if (start != null) {
            points.add(new RoomStandings.Point(toInstant(start), 0));
        }
        for (PointsHistoryEntry entry : entries) {
            points.add(new RoomStandings.Point(toInstant(entry.getTimestamp()), value(entry.getTotalPoints())));
        }
        return points;
    }

    /** Where the player's points chart starts, at zero. */
    private static LocalDateTime startOf(RoomUser player) {
        List<PointsHistoryEntry> entries = orEmpty(player.getPointsHistory());
        // History times are stored to the second, so the starting zero must not land after them
        LocalDateTime start = player.getCreatedAt() != null ? player.getCreatedAt().truncatedTo(ChronoUnit.SECONDS) : null;
        if (!entries.isEmpty() && entries.getFirst().getTimestamp() != null
                && (start == null || entries.getFirst().getTimestamp().isBefore(start))) {
            start = entries.getFirst().getTimestamp();
        }
        return start;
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

    /** What the Teams board reads: the seated players' points history, solves and hints, up to {@code cutoff}. */
    record Scores(List<RoomUser> seated, Map<String, List<AnswerFacts>> answersByPlayer,
                  Map<String, List<HintFacts>> hintsByAnswer, TeamResolver.Credits credits, Instant cutoff) {
    }

    /**
     * Each team's row. Points, solves and hints count for the team the player was on when they made them (see
     * {@link TeamResolver.Credits}), so a player who moves leaves what they scored with their old team.
     * {@code members} are the seated players on the team now.
     */
    static List<RoomStandings.TeamRow> teams(List<RoomStandings.Player> players, Scores scores, Map<String, Integer> sizes,
                                             List<TeamPointsAward> awards, Instant hourAgo) {
        record Change(Instant at, int points) { }
        final class Tally {
            final String name;
            int members;
            int solves;
            int hints;
            Instant lastSolveAt;
            final List<Change> changes = new ArrayList<>();

            Tally(String name) {
                this.name = name;
            }
        }
        Map<String, Tally> byTeam = new LinkedHashMap<>();
        players.stream().filter(player -> player.teamId() != null)
                .forEach(player -> byTeam.computeIfAbsent(player.teamId(), key -> new Tally(player.teamName())).members++);

        Instant cutoff = scores.cutoff();
        TeamResolver.Credits credits = scores.credits();
        for (RoomUser seat : scores.seated()) {
            String userId = seat.getUser().getId();
            Set<String> touched = new java.util.HashSet<>();
            Team now = credits.current(userId);
            if (now != null) {
                touched.add(now.getId());
            }
            for (PointsHistoryEntry entry : orEmpty(seat.getPointsHistory())) {
                if (cutoff != null && isAfter(entry.getTimestamp(), cutoff)) {
                    continue;
                }
                Team team = credits.teamOf(userId, entry.teamStamp());
                if (team != null) {
                    byTeam.computeIfAbsent(team.getId(), key -> new Tally(team.getName())).changes
                            .add(new Change(toInstant(entry.getTimestamp()), value(entry.getPointsChange())));
                    touched.add(team.getId());
                }
            }
            // Each team's chart starts at zero where the player's does
            LocalDateTime start = startOf(seat);
            if (start != null && (cutoff == null || !isAfter(start, cutoff))) {
                touched.stream().filter(byTeam::containsKey)
                        .forEach(teamId -> byTeam.get(teamId).changes.add(new Change(toInstant(start), 0)));
            }
            for (AnswerFacts answer : scores.answersByPlayer().getOrDefault(seat.getId(), List.of())) {
                if (solvedBy(answer, cutoff)) {
                    Team team = credits.teamOf(userId, answer.teamStamp());
                    if (team != null) {
                        Tally tally = byTeam.computeIfAbsent(team.getId(), key -> new Tally(team.getName()));
                        tally.solves++;
                        Instant at = toInstant(answer.solvedAt());
                        if (at != null && (tally.lastSolveAt == null || at.isAfter(tally.lastSolveAt))) {
                            tally.lastSolveAt = at;
                        }
                    }
                }
                for (HintFacts usage : scores.hintsByAnswer().getOrDefault(answer.id(), List.of())) {
                    if (cutoff != null && isAfter(usage.usedAt(), cutoff)) {
                        continue;
                    }
                    Team team = credits.teamOf(userId, usage.teamStamp());
                    if (team != null) {
                        byTeam.computeIfAbsent(team.getId(), key -> new Tally(team.getName())).hints++;
                    }
                }
            }
        }
        for (TeamPointsAward award : awards) {
            byTeam.computeIfAbsent(award.getTeamId(), key -> new Tally(award.getTeamName())).changes
                    .add(new Change(toInstant(award.getAwardedAt()), value(award.getPoints())));
        }

        List<RoomStandings.TeamRow> rows = byTeam.entrySet().stream().map(entry -> {
            Tally tally = entry.getValue();
            List<Change> changes = tally.changes.stream()
                    .sorted(Comparator.comparing(Change::at, Comparator.nullsFirst(Comparator.naturalOrder()))).toList();
            List<RoomStandings.Point> history = new ArrayList<>();
            int running = 0;
            int lastHour = 0;
            for (Change change : changes) {
                running += change.points();
                if (change.at() != null && change.at().isAfter(hourAgo)) {
                    lastHour += change.points();
                }
                history.add(new RoomStandings.Point(change.at(), running));
            }
            return new RoomStandings.TeamRow(0, entry.getKey(), tally.name, tally.members,
                    Math.max(tally.members, sizes.getOrDefault(entry.getKey(), 0)), running, tally.solves, tally.hints,
                    tally.lastSolveAt, lastHour, history);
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

    private static int wrongAttempts(AnswerFacts answer) {
        return Math.max(0, value(answer.attempts()) - (Boolean.TRUE.equals(answer.correct()) ? 1 : 0));
    }

    private static int wrongAttempts(AnswerFacts answer, Instant cutoff) {
        if (cutoff == null) {
            return wrongAttempts(answer);
        }
        int before = (int) orEmpty(answer.attemptTimes()).stream().filter(time -> !isAfter(time, cutoff)).count();
        return Math.max(0, before - (solvedBy(answer, cutoff) ? 1 : 0));
    }

    private static int recentWrongAttempts(AnswerFacts answer, LocalDateTime since) {
        int recent = (int) orEmpty(answer.attemptTimes()).stream().filter(time -> time != null && time.isAfter(since)).count();
        boolean solvedRecently = answer.solvedAt() != null && answer.solvedAt().isAfter(since);
        return Math.max(0, recent - (solvedRecently ? 1 : 0));
    }

    private static int teamCount(List<RoomUser> players, Map<String, Team> teams) {
        return (int) players.stream().map(player -> teamId(player, teams)).filter(Objects::nonNull).distinct().count();
    }

    private static String teamId(RoomUser player, Map<String, Team> teams) {
        return player.getUser() != null ? teamId(player.getUser().getId(), teams) : null;
    }

    private static String teamId(String userId, Map<String, Team> teams) {
        Team team = userId != null ? teams.get(userId) : null;
        return team != null ? team.getId() : null;
    }

    private static String name(Team team) {
        return team != null ? team.getName() : null;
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
