package com.infernokun.amaterasu.controllers.entity.ctf;

import com.infernokun.amaterasu.components.CurrentUser;
import com.infernokun.amaterasu.models.ApiResponse;
import com.infernokun.amaterasu.models.entities.ctf.dto.AdminScenario;
import com.infernokun.amaterasu.models.entities.ctf.dto.AwardPointsRequest;
import com.infernokun.amaterasu.models.entities.ctf.CTFEntityAnswer;
import com.infernokun.amaterasu.models.entities.ctf.dto.JoinRoomResponse;
import com.infernokun.amaterasu.models.entities.ctf.dto.RoomRequest;
import com.infernokun.amaterasu.models.enums.EnvironmentMode;
import com.infernokun.amaterasu.services.entity.lab.LabEnvironmentService;
import com.infernokun.amaterasu.models.entities.User;
import com.infernokun.amaterasu.exceptions.ResourceNotFoundException;
import com.infernokun.amaterasu.models.entities.ctf.Room;
import com.infernokun.amaterasu.models.entities.ctf.RoomUser;
import com.infernokun.amaterasu.models.entities.ctf.dto.RoomUserProfileResponse;
import com.infernokun.amaterasu.models.entities.ctf.dto.RoomUserResponse;
import com.infernokun.amaterasu.models.enums.RoomUserStatus;
import com.infernokun.amaterasu.services.entity.AuditService;
import com.infernokun.amaterasu.services.entity.UserService;
import com.infernokun.amaterasu.utils.AmaterasuConstants;
import com.infernokun.amaterasu.services.entity.ctf.CTFAnswerService;
import com.infernokun.amaterasu.services.entity.ctf.RoomCategories;
import com.infernokun.amaterasu.services.entity.ctf.RoomPointsService;
import com.infernokun.amaterasu.services.entity.ctf.RoomService;
import com.infernokun.amaterasu.models.enums.TeamMode;
import com.infernokun.amaterasu.services.entity.ctf.RoomUserService;
import com.infernokun.amaterasu.websocket.RoomActivityEvent;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.modelmapper.ModelMapper;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.bind.annotation.*;

import java.time.LocalDateTime;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Collectors;

import static com.infernokun.amaterasu.utils.AmaterasuConstants.buildSuccessResponse;

@Slf4j
@RestController
@RequiredArgsConstructor
@RequestMapping("/api/room")
public class RoomController {
    private final RoomService roomService;
    private final UserService userService;
    private final RoomUserService roomUserService;
    private final ModelMapper modelMapper;
    private final CTFAnswerService ctfAnswerService;
    private final CurrentUser currentUser;
    private final AuditService auditService;
    private final RoomPointsService roomPointsService;
    private final com.infernokun.amaterasu.services.entity.ctf.LabTestService labTestService;
    private final org.springframework.context.ApplicationEventPublisher events;

    @GetMapping
    public ResponseEntity<ApiResponse<List<Room>>> getAllRooms(@RequestParam(required = false)
                                                               Map<String, String> params) {
        List<Room> rooms = this.roomService.findAllRooms().stream().filter(currentUser::canSee).toList();
        return ResponseEntity.ok(
                ApiResponse.<List<Room>>builder()
                        .code(HttpStatus.OK.value())
                        .message("Rooms retrieved successfully.")
                        .data(rooms)
                        .build()
        );
    }

    /** Every category in use across the labs the caller can see, for suggestions. */
    @GetMapping("/categories")
    public ResponseEntity<ApiResponse<List<String>>> getCategories() {
        List<String> categories = RoomCategories.distinct(roomService.findAllRooms().stream().filter(currentUser::canSee).toList());
        return buildSuccessResponse("Categories retrieved", categories, HttpStatus.OK);
    }

    @GetMapping("/by")
    public ResponseEntity<ApiResponse<Room>> getRoomBy(@RequestParam Map<String, String> params) {
        Room room;
        String message;

        if (params.containsKey("name")) {
            String roomName = params.get("name");
            room = currentUser.requireCanSee(this.roomService.findByRoomName(roomName));
            message = String.format("Room with name '%s' retrieved successfully.", roomName);

        } else if (params.containsKey("id")) {
            String roomId = params.get("id");
            room = currentUser.requireCanSee(this.roomService.findByRoomId(roomId));
            message = String.format("Room with ID '%s' retrieved successfully.", roomId);
        } else {
            throw new IllegalArgumentException("At least one search parameter is required: name, id, creator, or tag");
        }

        return ResponseEntity.ok(
                ApiResponse.<Room>builder()
                        .code(HttpStatus.OK.value())
                        .message(message)
                        .data(room)
                        .build()
        );
    }

    @GetMapping("/{id}")
    public ResponseEntity<ApiResponse<Room>> getRoomById(@PathVariable String id) {
        Room room = currentUser.requireCanSee(this.roomService.findByRoomId(id));
        return ResponseEntity.ok(
                ApiResponse.<Room>builder()
                        .code(HttpStatus.OK.value())
                        .message("Room retrieved successfully.")
                        .data(room)
                        .build()
        );
    }

    /** Staff-only notes; the room itself never carries them. */
    @GetMapping("/{id}/admin-scenario")
    public ResponseEntity<ApiResponse<AdminScenario>> getAdminScenario(@PathVariable String id) {
        Room room = currentUser.requireCanSee(roomService.findByRoomId(id));
        if (!currentUser.canSeeAdminScenario(room)) {
            throw new AccessDeniedException("Only the lab's staff read its admin scenario");
        }
        return buildSuccessResponse("Admin scenario retrieved", new AdminScenario(room.getAdminScenario()), HttpStatus.OK);
    }

    @GetMapping("/scoreboard/{roomId}")
    public ResponseEntity<ApiResponse<RoomUserProfileResponse>> getScoreboardUserInfo(@PathVariable String roomId) {
        User user = userService.findUserById(SecurityContextHolder.getContext().getAuthentication().getName());

        Room room = currentUser.requireCanSee(roomService.findByRoomId(roomId));
        RoomUser roomUser = roomUserService.findByUserAndRoom(user, room)
                .orElseThrow(() -> new ResourceNotFoundException(
                        "No answers in " + room.getName() + " yet"));

        List<CTFEntityAnswer> roomUserAnswers = ctfAnswerService.findByRoomUserId(roomUser);

        AtomicInteger fails = new AtomicInteger();
        AtomicInteger correct = new AtomicInteger();
        Map<String, Integer> correctByCategory = new HashMap<>();

        List<RoomUser> allRoomUsers = roomUserService.findByRoomIdOrderByPointsDesc(roomId);

        roomUserAnswers.forEach(roomUserAnswer -> {
            if (roomUserAnswer.getCorrect()) {
                // Failed attempts, excluding the correct one
                fails.set(fails.get() + Math.max(0, roomUserAnswer.getAttempts() - 1));
                correct.set(correct.get() + 1);

                // Track correct answers by category
                String category = roomUserAnswer.getCtfEntity().getCategory();
                correctByCategory.put(category,
                        correctByCategory.getOrDefault(category, 0) + 1);
            } else {
                // Add all attempts as fails for incorrect answers
                fails.set(fails.get() + roomUserAnswer.getAttempts());
            }
        });

        RoomUserProfileResponse roomUserProfileResponse = new RoomUserProfileResponse(
                roomUser.getUser().getUsername(),
                roomUser.getPoints(),
                roomUser.getPointsHistory(),
                fails.get(),
                correct.get(),
                correctByCategory,
                calculateUserRank(allRoomUsers, roomUser)
        );

        return buildSuccessResponse(
                String.format("Retrieved %s for room %s scoreboard", roomUserProfileResponse.getUsername(), roomId),
                roomUserProfileResponse, // Return the correct object
                HttpStatus.OK
        );
    }

    @GetMapping("/scoreboard/{roomId}/users")
    public ResponseEntity<ApiResponse<List<RoomUserResponse>>> getScoreboardUsersInfo(@PathVariable String roomId) {
        Room room = currentUser.requireCanSee(roomService.findByRoomId(roomId));
        // Removed and banned players are off the public boards
        List<RoomUser> roomUsers = roomUserService.findByRoomIdOrderByPointsDesc(roomId).stream()
                .filter(roomUser -> roomUser.getRoomUserStatus() == null || !roomUser.getRoomUserStatus().isOut())
                .toList();

        if (roomUsers.isEmpty()) {
            return buildSuccessResponse("No users found in this room", Collections.emptyList(), HttpStatus.OK);
        }

        // Staff and authors see live points and every change with its reason; everyone else points as of the
        // scoreboard freeze, without the changes
        boolean staff = currentUser.canSeeAdminScenario(room);
        java.time.Instant frozenAt = staff ? null : room.frozenAt(java.time.Instant.now());
        List<RoomUserResponse> roomUserResponses = roomUsers.stream()
                .map(roomUser -> new RoomUserResponse(
                        roomUser.getUser().getUsername(),
                        frozenAt == null ? roomUser.getPoints() : pointsAt(roomUser, frozenAt),
                        staff ? roomUser.getPointsHistory() : null
                ))
                .sorted(Comparator.comparing(RoomUserResponse::getPoints, Comparator.nullsLast(Comparator.reverseOrder())))
                .collect(Collectors.toList());

        return buildSuccessResponse(
                String.format("Retrieved %d users for room %s scoreboard", roomUserResponses.size(), roomId),
                roomUserResponses,
                HttpStatus.OK
        );
    }

    /** The player's total as of {@code cutoff}, from their points history. */
    static int pointsAt(RoomUser roomUser, java.time.Instant cutoff) {
        int total = 0;
        for (com.infernokun.amaterasu.models.PointsHistoryEntry entry : Optional.ofNullable(roomUser.getPointsHistory()).orElse(List.of())) {
            if (entry == null || entry.getTimestamp() == null
                    || entry.getTimestamp().atZone(java.time.ZoneId.systemDefault()).toInstant().isAfter(cutoff)) {
                continue;
            }
            total = entry.getTotalPoints() == null ? 0 : entry.getTotalPoints();
        }
        return total;
    }

    /** Creates a lab. It needs a name and a scenario; the environment is optional. */
    @PostMapping
    public ResponseEntity<ApiResponse<Room>> createRoom(@RequestBody RoomRequest request) {
        if (request == null) {
            throw new IllegalArgumentException("Send the lab's name and scenario");
        }
        Room room = new Room();
        room.setName(roomService.requireUniqueName(request.name(), null));
        room.setSurroundTag(request.surroundTag() == null || request.surroundTag().isBlank()
                ? AmaterasuConstants.DEFAULT_SURROUND_TAG : request.surroundTag().trim());
        room.setScenario(roomService.requireScenario(request.scenario()));
        room.setAdminScenario(roomService.adminScenario(request.adminScenario()));
        roomService.applyEnvironment(room, request.environmentMode() == null ? EnvironmentMode.NONE : request.environmentMode(),
                request.environmentId());
        roomService.applyTeamCredit(room, request.teamCredit());
        roomService.applyRules(room, request.rules());
        room.setTeamMode(request.teamMode() == null ? TeamMode.SITE : request.teamMode());
        room.setPublished(!Boolean.FALSE.equals(request.published()));
        room.setCategories(RoomCategories.normalize(request.categories()));
        roomService.applyPlayerCopyLimit(room, request.maxPlayerCopies());
        roomService.applyRunSettings(room, request.autoRun(), request.pauseStopsAnswers());
        room.setCreator(currentUser.user());
        Room savedRoom = this.roomService.saveRoom(room);
        auditService.record("ROOM_CREATED", "ROOM", savedRoom.getId(), savedRoom.getName(), null, null);
        return ResponseEntity.status(HttpStatus.CREATED)
                .body(ApiResponse.<Room>builder()
                        .code(HttpStatus.CREATED.value())
                        .message("Lab created successfully.")
                        .data(savedRoom)
                        .build());
    }

    @PostMapping("/many")
    public ResponseEntity<ApiResponse<List<Room>>> createRooms(@RequestBody List<Room> rooms) {
        List<Room> savedRooms = this.roomService.saveRooms(rooms);
        return ResponseEntity.status(HttpStatus.CREATED)
                .body(ApiResponse.<List<Room>>builder()
                        .code(HttpStatus.CREATED.value())
                        .message("Rooms created successfully.")
                        .data(savedRooms)
                        .build());
    }

    /** Admins and the room's facilitators add or take away points, with a reason the player sees. */
    @PostMapping("/add-points/{roomId}/{userId}")
    public ResponseEntity<ApiResponse<JoinRoomResponse>> addPoints(@PathVariable String userId,
                                                                   @PathVariable String roomId,
                                                                   @RequestBody AwardPointsRequest request) {
        Room room = roomService.findByRoomId(roomId);
        currentUser.requireCanRun(room);
        int points = RoomPointsService.requireAward(request == null ? null : request.points());
        String reason = RoomPointsService.requireReason(request == null ? null : request.reason());

        User user = userService.findUserById(userId);
        RoomUser roomUser = roomPointsService.award(room, user, points, reason);

        return buildSuccessResponse(String.format("User %s has %d points in room %s",
                roomUser.getUser().getUsername(), roomUser.getPoints(), roomUser.getRoom().getName()),
                JoinRoomResponse.builder()
                        .points(roomUser.getPoints())
                        .roomId(roomUser.getRoom().getId())
                        .userId(roomUser.getUser().getId())
                        .roomUserStatus(roomUser.getRoomUserStatus())
                        .build(), HttpStatus.OK);
    }

    /** Edits a lab. Fields left out stay as they are. */
    @PutMapping("/{id}")
    public ResponseEntity<ApiResponse<Room>> updateRoom(@PathVariable String id, @RequestBody RoomRequest request) {
        Room existingRoom = this.roomService.findByRoomId(id);
        if (request.name() != null) {
            existingRoom.setName(roomService.requireUniqueName(request.name(), id));
        }
        if (request.surroundTag() != null && !request.surroundTag().isBlank()) {
            existingRoom.setSurroundTag(request.surroundTag().trim());
        }
        if (request.scenario() != null) {
            existingRoom.setScenario(roomService.requireScenario(request.scenario()));
        }
        if (request.adminScenario() != null) {
            existingRoom.setAdminScenario(roomService.adminScenario(request.adminScenario()));
        }
        if (request.environmentMode() != null || request.environmentId() != null) {
            roomService.changeEnvironment(existingRoom,
                    request.environmentMode() != null ? request.environmentMode() : existingRoom.effectiveMode(),
                    request.environmentId() != null ? request.environmentId() : existingRoom.getEnvironmentId());
        }
        roomService.applyTeamCredit(existingRoom, request.teamCredit());
        roomService.applyRules(existingRoom, request.rules());
        if (request.teamMode() != null) {
            roomService.changeTeamMode(existingRoom, request.teamMode());
        }
        if (request.published() != null) {
            roomService.changePublished(existingRoom, request.published());
        }
        if (request.categories() != null) {
            existingRoom.setCategories(RoomCategories.normalize(request.categories()));
        }
        roomService.applyPlayerCopyLimit(existingRoom, request.maxPlayerCopies());
        roomService.applyRunSettings(existingRoom, request.autoRun(), request.pauseStopsAnswers());
        existingRoom.setUpdatedAt(LocalDateTime.now());
        Room updatedRoom = this.roomService.saveRoom(existingRoom);
        auditService.record("ROOM_UPDATED", "ROOM", id, updatedRoom.getName(), null, null);
        if (request.rules() != null || request.maxPlayerCopies() != null || request.autoRun() != null
                || request.pauseStopsAnswers() != null) {
            // Boards reload, so a new clock or freeze shows without a refresh
            events.publishEvent(new RoomActivityEvent(id));
        }
        if (request.maxPlayerCopies() != null && updatedRoom.effectiveMode().ownsCopies()) {
            // A higher limit lets the line move
            events.publishEvent(new LabEnvironmentService.PlayerSlotFreedEvent(updatedRoom.getEnvironmentId()));
        }
        return ResponseEntity.ok(
                ApiResponse.<Room>builder()
                        .code(HttpStatus.OK.value())
                        .message("Lab updated successfully.")
                        .data(updatedRoom)
                        .build()
        );
    }

    @DeleteMapping("/{id}")
    public ResponseEntity<ApiResponse<Void>> deleteRoom(@PathVariable String id) {
        Room deleted = this.roomService.deleteRoom(id);
        labTestService.roomDeleted(id);
        auditService.record("ROOM_DELETED", "ROOM", id, deleted.getName(), null, null);
        return ResponseEntity.ok(
                ApiResponse.<Void>builder()
                        .code(HttpStatus.OK.value())
                        .message("Room deleted successfully.")
                        .data(null)
                        .build()
        );
    }

    private String calculateUserRank(List<RoomUser> allRoomUsers, RoomUser currentUser) {
        // Find the user's position in the sorted list (1-based ranking)
        int rank = 1;
        int currentUserPoints = currentUser.getPoints();

        for (RoomUser user : allRoomUsers) {
            if (user.getId().equals(currentUser.getId())) {
                break; // Found our user, rank is current position
            }

            // Only increment rank if the user has more points
            if (user.getPoints() > currentUserPoints) {
                rank++;
            }
        }

        return formatRank(rank);
    }

    private String formatRank(int rank) {
        if (rank >= 11 && rank <= 13) {
            return rank + "th";
        }

        switch (rank % 10) {
            case 1:
                return rank + "st";
            case 2:
                return rank + "nd";
            case 3:
                return rank + "rd";
            default:
                return rank + "th";
        }
    }
}
