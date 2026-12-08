package com.infernokun.amaterasu.controllers.entity.ctf;

import com.infernokun.amaterasu.components.CurrentUser;

import com.infernokun.amaterasu.exceptions.ResourceNotFoundException;
import com.infernokun.amaterasu.models.ApiResponse;
import com.infernokun.amaterasu.models.entities.ctf.dto.play.LabChallenge;
import com.infernokun.amaterasu.models.entities.lab.Lab;
import com.infernokun.amaterasu.models.enums.Role;
import com.infernokun.amaterasu.services.entity.lab.LabService;
import com.infernokun.amaterasu.models.entities.ctf.*;
import com.infernokun.amaterasu.models.entities.ctf.dto.*;
import com.infernokun.amaterasu.services.entity.AuditService;
import com.infernokun.amaterasu.services.entity.ctf.*;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.modelmapper.ModelMapper;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.time.LocalDateTime;
import java.time.format.DateTimeParseException;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

import static com.infernokun.amaterasu.utils.AmaterasuConstants.buildSuccessResponse;

@Slf4j
@RestController
@RequiredArgsConstructor
@RequestMapping("/api/ctf-entity")
public class CTFEntityController {
    private final CTFEntityService ctfEntityService;
    private final ModelMapper modelMapper;
    private final RoomService roomService;
    private final HintService hintService;
    private final CurrentUser currentUser;
    private final AuditService auditService;
    private final RoomPlayService roomPlayService;
    private final LabService labService;

    @GetMapping
    public ResponseEntity<ApiResponse<List<CTFEntityResponse>>> getAllCTFEntities() {
        log.debug("Fetching all CTF entities");

        List<CTFEntity> entities = ctfEntityService.findAllCTFEntities();

        List<CTFEntityResponse> ctfEntityResponses = entities.stream()
                .map(entity -> modelMapper.map(entity, CTFEntityResponse.class))
                .collect(Collectors.toList());

        return buildSuccessResponse(
                "All entities retrieved successfully",
                ctfEntityResponses,
                HttpStatus.OK
        );
    }

    @GetMapping("/full")
    public ResponseEntity<ApiResponse<List<CTFEntity>>> getAllCTFEntitiesFull() {

        List<CTFEntity> entities = ctfEntityService.findAllCTFEntities();

        return buildSuccessResponse(
                "All entities retrieved successfully",
                entities,
                HttpStatus.OK
        );
    }

    @GetMapping("/{id}")
    public ResponseEntity<ApiResponse<CTFEntity>> getCTFEntityById(
            @PathVariable String id) {
        log.debug("Fetching CTF entity with id: {}", id);

        CTFEntity entity = ctfEntityService.findCTFEntityById(id);

        return buildSuccessResponse(
                "CTF entity retrieved successfully",
                entity,
                HttpStatus.OK
        );
    }

    @GetMapping("/by")
    public ResponseEntity<ApiResponse<List<CTFEntityResponse>>> getCtfEntitiesBy(@RequestParam Map<String, String> params) {
        if (params.containsKey("room")) {
            List<CTFEntity> entities = ctfEntityService.findCTFEntitiesByRoomId((params.get("room")));

            List<CTFEntityResponse> ctfEntityResponses = entities.stream()
                    .map(entity -> {
                        CTFEntityResponse dto = modelMapper.map(entity, CTFEntityResponse.class);
                        dto.setHints(entity.getHints().stream().map(hint -> modelMapper.map(hint, HintResponse.class)).toList());
                        return dto;
                    })
                    .toList();

            return buildSuccessResponse(
                    "All entities retrieved successfully by room: " + params.get("room"),
                    ctfEntityResponses,
                    HttpStatus.OK
            );
        }

        List<CTFEntity> entities = ctfEntityService.findAllCTFEntities();

        List<CTFEntityResponse> ctfEntityResponses = entities.stream()
                .map(entity -> modelMapper.map(entity, CTFEntityResponse.class))
                .collect(Collectors.toList());

        return buildSuccessResponse(
                "All entities retrieved successfully",
                ctfEntityResponses,
                HttpStatus.OK
        );
    }

    /**
     * Challenges that use a lab, without flags. Authors and admins see all of them; everyone else sees
     * released challenges in rooms they joined, and nothing for a lab that is still a draft.
     */
    @GetMapping("/by-lab/{labId}")
    public ResponseEntity<ApiResponse<List<LabChallenge>>> getByLab(@PathVariable String labId) {
        boolean author = currentUser.isAdmin() || currentUser.hasRole(Role.CREATOR);
        Lab lab = labService.findLabById(labId);
        if (!author && !Boolean.TRUE.equals(lab.getPublished())) {
            throw new ResourceNotFoundException("Lab " + labId + " not found");
        }
        return buildSuccessResponse("Challenges that use " + lab.getName(),
                roomPlayService.forLab(labId, currentUser.id(), author), HttpStatus.OK);
    }

    @GetMapping("/room/{roomId}")
    public ResponseEntity<ApiResponse<List<CTFEntity>>> getCTFEntitiesByRoomId(
            @PathVariable String roomId) {
        log.debug("Fetching CTF entities for room: {}", roomId);

        List<CTFEntity> entities = ctfEntityService.findCTFEntitiesByRoomId(roomId);

        return buildSuccessResponse(
                "CTF entities retrieved successfully for room: " + roomId,
                entities,
                HttpStatus.OK
        );
    }

    @PostMapping
    public ResponseEntity<ApiResponse<CTFEntity>> createCTFEntity(
            @RequestBody CTFEntityRequest dto) {
        CTFEntity ctfEntity = convertDtoToEntity(dto);
        CTFEntity savedEntity = ctfEntityService.createCTFEntity(ctfEntity);
        auditService.record("CHALLENGE_CREATED", "CHALLENGE", savedEntity.getId(), savedEntity.getQuestion(), null,
                savedEntity.getRoom() != null ? "In " + savedEntity.getRoom().getName() : null);

        return buildSuccessResponse(
                "CTF entity created successfully: " + ctfEntity.getQuestion(),
                savedEntity,
                HttpStatus.CREATED
        );
    }

    @PostMapping("/batch")
    public ResponseEntity<ApiResponse<List<CTFEntity>>> createCTFEntities(
            @RequestBody List<CTFEntity> ctfEntities) {
        log.debug("Creating {} CTF entities", ctfEntities.size());

        for (CTFEntity entity : ctfEntities) {
            if (entity != null && entity.getRoom() != null && entity.getRoom().getId() != null) {
                entity.setRoom(roomService.findByRoomId(entity.getRoom().getId()));
            } else if (entity != null) {
                throw new IllegalArgumentException("Every challenge needs a room");
            }
        }
        List<CTFEntity> savedEntities = ctfEntityService.createCTFEntities(ctfEntities);
        Room room = savedEntities.isEmpty() ? null : savedEntities.get(0).getRoom();
        auditService.record("CHALLENGE_IMPORTED", "ROOM", room != null ? room.getId() : null,
                room != null ? room.getName() : null, null, savedEntities.size() + " challenges imported");

        return buildSuccessResponse(
                "CTF entities created successfully",
                savedEntities,
                HttpStatus.CREATED
        );
    }

    /** Flags as the question editor holds them, and an answer to try against them. */
    public record TestAnswerRequest(String roomId, String answer, List<FlagRequest> flags) {
    }

    /** {@code flagIndex} is the first flag that accepts the answer. */
    public record TestAnswerResult(boolean matches, Integer flagIndex) {
    }

    /** Tries an answer against unsaved flags, as answering would check it. Invalid regex flags are a 400. */
    @PostMapping("/test-answer")
    public ResponseEntity<ApiResponse<TestAnswerResult>> testAnswer(@RequestBody TestAnswerRequest request) {
        if (request == null || request.flags() == null) {
            throw new IllegalArgumentException("Send the flags and an answer to try");
        }
        String surroundTag = request.roomId() != null && !request.roomId().isBlank()
                ? roomService.findByRoomId(request.roomId()).getSurroundTag() : null;
        for (int i = 0; i < request.flags().size(); i++) {
            FlagRequest source = request.flags().get(i);
            if (source == null) {
                continue;
            }
            Flag flag = new Flag();
            flag.setFlag(source.getFlag());
            flag.setType(source.getType());
            flag.setCaseSensitive(source.getCaseSensitive());
            flag.setSurroundWithTag(source.getSurroundWithTag());
            FlagMatcher.requireValid(flag);
            if (FlagMatcher.accepts(flag, request.answer(), surroundTag)) {
                return buildSuccessResponse("Accepted", new TestAnswerResult(true, i), HttpStatus.OK);
            }
        }
        return buildSuccessResponse("Not accepted", new TestAnswerResult(false, null), HttpStatus.OK);
    }

    @PostMapping("/use-hint")
    public ResponseEntity<ApiResponse<CTFEntityHintResponse>> useHint(
            @RequestParam String hintId,
            @RequestParam String roomId,
            @RequestParam String userId,
            @RequestParam String ctfEntityId) {

        currentUser.requireSelfOrAdmin(userId);
        CTFEntityHintResponse response = hintService.useHint(hintId, roomId, userId, ctfEntityId);
        return buildSuccessResponse("Hint used successfully", response, HttpStatus.OK);
    }

    @PutMapping("/{id}")
    public ResponseEntity<ApiResponse<CTFEntity>> updateCTFEntity(
            @PathVariable  String id,
            @RequestBody CTFEntity ctfEntity) {
        log.debug("Updating CTF entity with id: {}", id);

        CTFEntity updatedEntity = ctfEntityService.updateCTFEntity(id, ctfEntity);
        auditService.record("CHALLENGE_UPDATED", "CHALLENGE", id, updatedEntity.getQuestion(), null,
                updatedEntity.getRoom() != null ? "In " + updatedEntity.getRoom().getName() : null);

        return buildSuccessResponse(
                "CTF entity updated successfully",
                updatedEntity,
                HttpStatus.OK
        );
    }

    @DeleteMapping("/{id}")
    public ResponseEntity<ApiResponse<Void>> deleteCTFEntity(
            @PathVariable String id) {
        log.debug("Deleting CTF entity with id: {}", id);

        CTFEntity deleted = ctfEntityService.findCTFEntityById(id);
        ctfEntityService.deleteCTFEntity(id);
        auditService.record("CHALLENGE_DELETED", "CHALLENGE", id, deleted.getQuestion(), null,
                deleted.getRoom() != null ? "From " + deleted.getRoom().getName() : null);

        return buildSuccessResponse(
                "CTF entity deleted successfully",
                null,
                HttpStatus.NO_CONTENT
        );
    }

    private CTFEntity convertDtoToEntity(CTFEntityRequest dto) {
        CTFEntity entity = modelMapper.map(dto, CTFEntity.class);

        if (dto.getFlags() != null && !dto.getFlags().isEmpty()) {
            List<Flag> flags = dto.getFlags().stream()
                    .map(flagDto -> modelMapper.map(flagDto, Flag.class))
                    .collect(Collectors.toList());

            flags.forEach(flag -> flag.setCtfEntity(entity));
            entity.setFlags(flags);
        }

        if (dto.getRoomId() != null) {
            Room room = roomService.findByRoomId(dto.getRoomId());
            entity.setRoom(room);
        }
        LocalDateTime release = parseDate(dto.getReleaseDate());
        entity.setReleaseDate(release != null ? release : LocalDateTime.now());
        entity.setExpirationDate(parseDate(dto.getExpirationDate()));

        return entity;
    }

    /** Accepts "2026-11-04 09:00:00" as well as the ISO forms "2026-11-04T09:00" and "2026-11-04T09:00:00". */
    static LocalDateTime parseDate(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        try {
            return LocalDateTime.parse(value.trim().replace(' ', 'T'));
        } catch (DateTimeParseException e) {
            throw new IllegalArgumentException("Dates look like 2026-11-04 09:00:00, not " + value);
        }
    }
}