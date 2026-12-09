package com.infernokun.amaterasu.controllers.entity.ctf;

import com.infernokun.amaterasu.components.CurrentUser;
import com.infernokun.amaterasu.models.ApiResponse;
import com.infernokun.amaterasu.models.LabActionResult;
import com.infernokun.amaterasu.models.entities.ctf.Room;
import com.infernokun.amaterasu.models.entities.ctf.dto.play.EnvironmentView;
import com.infernokun.amaterasu.models.entities.ctf.dto.play.LabCard;
import com.infernokun.amaterasu.models.entities.ctf.dto.play.LabRunView.Roster;
import com.infernokun.amaterasu.models.entities.ctf.dto.play.RoomLive;
import com.infernokun.amaterasu.models.entities.ctf.dto.play.RoomOverview;
import com.infernokun.amaterasu.models.entities.ctf.dto.play.RoomStandings;
import com.infernokun.amaterasu.services.entity.ctf.RoomPlayService;
import com.infernokun.amaterasu.services.entity.ctf.RoomService;
import com.infernokun.amaterasu.services.entity.lab.LabEnvironmentService;
import com.infernokun.amaterasu.services.entity.lab.LabRunService;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.function.Predicate;

import static com.infernokun.amaterasu.utils.AmaterasuConstants.buildSuccessResponse;

/**
 * Lab views for players, the scoreboard and facilitators, and running a lab's environment. Only admins and the lab's
 * facilitators run it (the lab, and each copy) or see /live; SecurityConfig also limits them to staff. Players only
 * arrive, which brings up their copy once the lab is started, and leave the waiting line.
 */
@RestController
@RequiredArgsConstructor
@RequestMapping("/api/room")
public class RoomPlayController {
    private final RoomPlayService roomPlayService;
    private final CurrentUser currentUser;
    private final RoomService roomService;
    private final LabEnvironmentService labEnvironmentService;
    private final LabRunService labRunService;
    private final jakarta.persistence.EntityManager entityManager;

    /** How an environment action went, with the environment as it is now. */
    public record EnvironmentActionResult(boolean successful, String message, EnvironmentView environment) {
    }

    /**
     * Which copy: "shared", "team:" and a team's id, "player:" and a user's id, or the old "solo". A shared environment
     * needs none, nor does leaving the line for the caller's own copy. fresh starts a new copy elsewhere when the
     * copy's server is offline.
     */
    public record CopyRequest(String target, String remoteServerId, boolean fresh) {
    }

    /** Whose copies to prepare; save keeps it as the lab's roster, which the schedule prepares before it opens. */
    public record RosterRequest(Boolean everyone, List<String> teamIds, List<String> playerIds, Boolean save) {
        Roster roster() {
            return new Roster(Boolean.TRUE.equals(everyone), teamIds, playerIds);
        }
    }

    /** Start lab, optionally preparing copies for a roster. */
    public record LabStartRequest(RosterRequest roster) {
    }

    @GetMapping("/cards")
    public ResponseEntity<ApiResponse<List<LabCard>>> cards() {
        return buildSuccessResponse("Labs", roomPlayService.cards(currentUser.id()), HttpStatus.OK);
    }

    @GetMapping("/{roomId}/overview")
    public ResponseEntity<ApiResponse<RoomOverview>> overview(@PathVariable String roomId) {
        return buildSuccessResponse("Room overview", roomPlayService.overview(roomId, currentUser.id()), HttpStatus.OK);
    }

    @GetMapping("/{roomId}/environment")
    public ResponseEntity<ApiResponse<EnvironmentView>> environment(@PathVariable String roomId) {
        currentUser.requireCanSee(roomService.findByRoomId(roomId));
        return buildSuccessResponse("Environment", roomPlayService.environment(roomId, currentUser.id()), HttpStatus.OK);
    }

    /**
     * The caller opened the lab: once staff started it, their copy comes up (their team's, their own, or the shared
     * one; through the running limit and line) and a paused one resumes. Before that it does nothing. Idempotent.
     */
    @PostMapping("/{roomId}/environment/arrive")
    public ResponseEntity<ApiResponse<EnvironmentActionResult>> arrive(@PathVariable String roomId) {
        Room room = currentUser.requireCanSee(roomService.findByRoomId(roomId));
        // A copy that cannot start now is no fault of the request: still 200, with successful false
        ResponseEntity<ApiResponse<EnvironmentActionResult>> response = acted(roomId, labEnvironmentService.arrive(room),
                "Arrived", "Your copy could not start", environment -> true);
        return response.getStatusCode().is2xxSuccessful() ? response
                : buildSuccessResponse(response.getBody().getMessage(), response.getBody().getData(), HttpStatus.OK);
    }

    /** Starts or resumes one copy of the lab's environment: admins and the lab's facilitators. */
    @PostMapping("/{roomId}/environment/start")
    public ResponseEntity<ApiResponse<EnvironmentActionResult>> start(@PathVariable String roomId,
                                                                      @RequestBody(required = false) CopyRequest request) {
        Room room = runnable(roomId);
        return acted(roomId, labEnvironmentService.start(room, target(request), request == null ? null : request.remoteServerId(),
                        request != null && request.fresh()),
                "Environment started", "The environment did not start");
    }

    /** Start lab: arriving players get their copies from now on. A roster's copies are prepared too. */
    @PostMapping("/{roomId}/environment/lab/start")
    public ResponseEntity<ApiResponse<EnvironmentActionResult>> startLab(@PathVariable String roomId,
                                                                         @RequestBody(required = false) LabStartRequest request) {
        RosterRequest roster = request == null ? null : request.roster();
        return acted(roomId, labRunService.start(runnable(roomId), roster == null ? null : roster.roster(),
                roster != null && Boolean.TRUE.equals(roster.save())), "Lab started", "The lab did not start", environment -> true);
    }

    /** Pause lab: every copy pauses and keeps its state. */
    @PostMapping("/{roomId}/environment/lab/pause")
    public ResponseEntity<ApiResponse<EnvironmentActionResult>> pauseLab(@PathVariable String roomId) {
        return acted(roomId, labRunService.pause(runnable(roomId)), "Lab paused", "The lab did not pause", environment -> true);
    }

    /** Stop lab: every copy stops and the waiting line empties. */
    @PostMapping("/{roomId}/environment/lab/stop")
    public ResponseEntity<ApiResponse<EnvironmentActionResult>> stopLab(@PathVariable String roomId) {
        return acted(roomId, labRunService.stop(runnable(roomId)), "Lab stopped", "The lab did not stop", environment -> true);
    }

    /** Prepares copies for a roster now, a few at a time. */
    @PostMapping("/{roomId}/environment/lab/prepare")
    public ResponseEntity<ApiResponse<EnvironmentActionResult>> prepare(@PathVariable String roomId,
                                                                        @RequestBody RosterRequest request) {
        return acted(roomId, labRunService.prepare(runnable(roomId), request == null ? null : request.roster(),
                request != null && Boolean.TRUE.equals(request.save())), "Preparing copies", "Copies were not prepared",
                environment -> true);
    }

    /** Saves the roster prepared before the lab opens; an empty one clears it. */
    @PostMapping("/{roomId}/environment/lab/roster")
    public ResponseEntity<ApiResponse<EnvironmentActionResult>> roster(@PathVariable String roomId,
                                                                       @RequestBody(required = false) RosterRequest request) {
        return acted(roomId, labRunService.saveRoster(runnable(roomId), request == null ? null : request.roster()),
                "Roster saved", "The roster was not saved", environment -> true);
    }

    @PostMapping("/{roomId}/environment/pause")
    public ResponseEntity<ApiResponse<EnvironmentActionResult>> pause(@PathVariable String roomId,
                                                                      @RequestBody(required = false) CopyRequest request) {
        return acted(roomId, labEnvironmentService.pause(runnable(roomId), target(request)),
                "Environment paused", "The environment did not pause");
    }

    @PostMapping("/{roomId}/environment/stop")
    public ResponseEntity<ApiResponse<EnvironmentActionResult>> stop(@PathVariable String roomId,
                                                                     @RequestBody(required = false) CopyRequest request) {
        return acted(roomId, labEnvironmentService.stop(runnable(roomId), target(request)),
                "Environment stopped", "The environment did not stop");
    }

    /** Destroys a copy and brings it back fresh on the same server; scores are kept. */
    @PostMapping("/{roomId}/environment/rebuild")
    public ResponseEntity<ApiResponse<EnvironmentActionResult>> rebuild(@PathVariable String roomId,
                                                                        @RequestBody(required = false) CopyRequest request) {
        return acted(roomId, labEnvironmentService.rebuild(runnable(roomId), target(request)),
                "Copy rebuilt", "The copy was not rebuilt");
    }

    /** Takes the caller's copy out of the waiting line; those who run the lab may take any copy out with a target. */
    @PostMapping("/{roomId}/environment/leave-line")
    public ResponseEntity<ApiResponse<EnvironmentActionResult>> leaveLine(@PathVariable String roomId,
                                                                          @RequestBody(required = false) CopyRequest request) {
        Room room = currentUser.requireCanSee(roomService.findByRoomId(roomId));
        return acted(roomId, labEnvironmentService.leaveLine(room, target(request)),
                "Left the line", "Could not leave the line", environment -> true);
    }

    private Room runnable(String roomId) {
        Room room = roomService.findByRoomId(roomId);
        currentUser.requireCanRun(room);
        return room;
    }

    private static String target(CopyRequest request) {
        return request == null ? null : request.target();
    }

    private ResponseEntity<ApiResponse<EnvironmentActionResult>> acted(String roomId, LabActionResult result,
                                                                        String done, String failed) {
        return acted(roomId, result, done, failed, environment -> false);
    }

    /** {@code says}: a success whose own output tells more than {@code done}, such as a place in line. */
    private ResponseEntity<ApiResponse<EnvironmentActionResult>> acted(String roomId, LabActionResult result, String done,
                                                                        String failed, Predicate<EnvironmentView> says) {
        String output = result.getOutput() == null || result.getOutput().isBlank() ? null : result.getOutput().trim();
        // Copies may have changed on other threads; read them again rather than from this request's cache
        entityManager.clear();
        EnvironmentView environment = roomPlayService.environment(roomId, currentUser.id());
        String message = result.isSuccessful() ? (output != null && says.test(environment) ? output : done)
                : output != null ? output : failed;
        HttpStatus status = result.isSuccessful() ? HttpStatus.OK : HttpStatus.BAD_REQUEST;
        return buildSuccessResponse(message, new EnvironmentActionResult(result.isSuccessful(), message, environment), status);
    }

    @GetMapping("/{roomId}/challenges/{challengeId}/solves")
    public ResponseEntity<ApiResponse<List<RoomOverview.Solve>>> solves(@PathVariable String roomId, @PathVariable String challengeId) {
        currentUser.requireCanSee(roomService.findByRoomId(roomId));
        return buildSuccessResponse("Solves", roomPlayService.solves(roomId, challengeId), HttpStatus.OK);
    }

    @GetMapping("/{roomId}/standings")
    public ResponseEntity<ApiResponse<RoomStandings>> standings(@PathVariable String roomId) {
        currentUser.requireCanSee(roomService.findByRoomId(roomId));
        return buildSuccessResponse("Room standings", roomPlayService.standings(roomId), HttpStatus.OK);
    }

    @GetMapping("/{roomId}/live")
    public ResponseEntity<ApiResponse<RoomLive>> live(@PathVariable String roomId) {
        currentUser.requireCanRun(roomService.findByRoomId(roomId));
        return buildSuccessResponse("Live room summary", roomPlayService.live(roomId), HttpStatus.OK);
    }
}
