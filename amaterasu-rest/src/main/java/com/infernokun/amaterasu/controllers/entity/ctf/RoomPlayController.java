package com.infernokun.amaterasu.controllers.entity.ctf;

import com.infernokun.amaterasu.components.CurrentUser;
import com.infernokun.amaterasu.models.ApiResponse;
import com.infernokun.amaterasu.models.LabActionResult;
import com.infernokun.amaterasu.models.entities.ctf.Room;
import com.infernokun.amaterasu.models.entities.ctf.dto.play.EnvironmentView;
import com.infernokun.amaterasu.models.entities.ctf.dto.play.LabCard;
import com.infernokun.amaterasu.models.entities.ctf.dto.play.RoomLive;
import com.infernokun.amaterasu.models.entities.ctf.dto.play.RoomOverview;
import com.infernokun.amaterasu.models.entities.ctf.dto.play.RoomStandings;
import com.infernokun.amaterasu.models.enums.EnvironmentMode;
import com.infernokun.amaterasu.services.entity.ctf.RoomPlayService;
import com.infernokun.amaterasu.services.entity.ctf.RoomService;
import com.infernokun.amaterasu.services.entity.lab.LabEnvironmentService;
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
 * Lab views for players, the scoreboard and facilitators, and running a lab's environment. Only admins
 * and the lab's facilitators run it or see /live; SecurityConfig also limits /live to staff. In a per-player
 * lab, players also start, pause, stop and rebuild their own copy, and wait in line for a free slot.
 */
@RestController
@RequiredArgsConstructor
@RequestMapping("/api/room")
public class RoomPlayController {
    private final RoomPlayService roomPlayService;
    private final CurrentUser currentUser;
    private final RoomService roomService;
    private final LabEnvironmentService labEnvironmentService;

    /** How an environment action went, with the environment as it is now. */
    public record EnvironmentActionResult(boolean successful, String message, EnvironmentView environment) {
    }

    /**
     * Which copy: "shared", "solo", "team:" and a team's id, or "player:" and a user's id. A shared environment
     * needs none, nor does a player's own copy in a per-player lab. fresh starts a new copy elsewhere when the
     * copy's server is offline.
     */
    public record CopyRequest(String target, String remoteServerId, boolean fresh) {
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
     * Starts or resumes one copy of the lab's environment: admins and the lab's facilitators, or a player their own
     * copy in a per-player lab. With every slot taken, a player's start puts them in line instead (still 200; the
     * environment shows their place).
     */
    @PostMapping("/{roomId}/environment/start")
    public ResponseEntity<ApiResponse<EnvironmentActionResult>> start(@PathVariable String roomId,
                                                                      @RequestBody(required = false) CopyRequest request) {
        Room room = runnable(roomId);
        return acted(roomId, labEnvironmentService.start(room, target(request), request == null ? null : request.remoteServerId(),
                        request != null && request.fresh()),
                "Environment started", "The environment did not start",
                environment -> environment != null && environment.linePosition() != null);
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

    /** Leaves a per-player lab's waiting line; those who run the lab may take anyone out with a target. */
    @PostMapping("/{roomId}/environment/leave-line")
    public ResponseEntity<ApiResponse<EnvironmentActionResult>> leaveLine(@PathVariable String roomId,
                                                                          @RequestBody(required = false) CopyRequest request) {
        return acted(roomId, labEnvironmentService.leaveLine(runnable(roomId), target(request)),
                "Left the line", "Could not leave the line", environment -> true);
    }

    /** Staff run every lab; in a per-player lab anyone who sees it, and the service checks whose copy it is. */
    private Room runnable(String roomId) {
        Room room = roomService.findByRoomId(roomId);
        if (room.effectiveMode() == EnvironmentMode.PER_PLAYER) {
            currentUser.requireCanSee(room);
        } else {
            currentUser.requireCanRun(room);
        }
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
