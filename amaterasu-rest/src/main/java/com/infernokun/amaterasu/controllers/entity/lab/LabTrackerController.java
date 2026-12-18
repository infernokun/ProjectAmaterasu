package com.infernokun.amaterasu.controllers.entity.lab;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.infernokun.amaterasu.components.CurrentUser;
import com.infernokun.amaterasu.exceptions.ResourceNotFoundException;
import com.infernokun.amaterasu.models.entities.Team;
import com.infernokun.amaterasu.models.entities.User;
import com.infernokun.amaterasu.repositories.ctf.RoomRepository;
import com.infernokun.amaterasu.services.entity.lab.LabSessionService;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.infernokun.amaterasu.controllers.BaseController;
import com.infernokun.amaterasu.models.ApiResponse;
import com.infernokun.amaterasu.models.DockerBastion;
import com.infernokun.amaterasu.models.LabActionResult;
import com.infernokun.amaterasu.models.RemoteCommandResponse;
import com.infernokun.amaterasu.models.entities.alt.VolumeChangeRequest;
import com.infernokun.amaterasu.models.entities.lab.LabTracker;
import com.infernokun.amaterasu.models.entities.lab.RemoteServer;
import com.infernokun.amaterasu.models.enums.LabStatus;
import com.infernokun.amaterasu.models.proxmox.ProxmoxVM;
import com.infernokun.amaterasu.services.accounts.LabAccountService;
import com.infernokun.amaterasu.services.entity.lab.CopyLifetimes;
import com.infernokun.amaterasu.services.entity.lab.LabService;
import com.infernokun.amaterasu.services.entity.lab.LabTrackerService;
import com.infernokun.amaterasu.services.entity.lab.RemoteServerService;
import com.infernokun.amaterasu.utils.AESUtil;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;

import java.util.*;

@RestController
@RequiredArgsConstructor
@RequestMapping("/api/lab-tracker")
public class LabTrackerController extends BaseController {
    private final LabTrackerService labTrackerService;
    private final RemoteServerService remoteServerService;
    private final LabService labService;
    private final CurrentUser currentUser;
    private final AESUtil aesUtil;
    private final LabAccountService labAccountService;
    private final RoomRepository roomRepository;
    private final LabSessionService labSessionService;

    @GetMapping
    public ResponseEntity<ApiResponse<List<LabTracker>>> getAllLabTrackers(@RequestParam(required = false) HashMap<String, String> params) {
        if (!currentUser.isAdmin() || params.containsKey("mine")) {
            // Everyone else only sees the copies they work in: their team's, their own, and the shared copies of labs
            // whose current session they joined
            User viewer = currentUser.user();
            List<LabTracker> mine = labTrackerService.findAllLabTrackers().stream()
                    .filter(tracker -> tracker.getLabStatus() != LabStatus.DELETED && !tracker.isTestCopy())
                    .filter(tracker -> tracker.isShared() ? joinedShared(tracker, viewer) : currentUser.canAccess(tracker))
                    .toList();
            return ResponseEntity.ok(ApiResponse.<List<LabTracker>>builder()
                    .code(HttpStatus.OK.value())
                    .message("Your lab copies retrieved successfully.")
                    .data(mine)
                    .build());
        }
        if (!params.isEmpty()) {
            if (params.containsKey("teamId")) {
                return ResponseEntity.ok(ApiResponse.<List<LabTracker>>builder()
                        .code(HttpStatus.OK.value())
                        .message("Lab trackers by team " + params.get("teamId") + " retrieved successfully.")
                        .data(labTrackerService.findLabTrackerByTeamId(params.get("teamId")))
                        .build());
            }
            else if (params.containsKey("labStatus")) {
                return ResponseEntity.ok(ApiResponse.<List<LabTracker>>builder()
                        .code(HttpStatus.OK.value())
                        .message("Lab trackers by team " + params.get("teamId") + " retrieved successfully.")
                        .data(labTrackerService.findLabTrackerByLabStatus(LabStatus.valueOf(params.get("labStatus"))))
                        .build());
            }
        }
        return ResponseEntity.ok(ApiResponse.<List<LabTracker>>builder()
                .code(HttpStatus.OK.value())
                .message("Lab trackers retrieved successfully.")
                .data(labTrackerService.findAllLabTrackers())
                .build());
    }

    /** A shared copy the viewer works in: its lab's, whose current session they joined and were not removed from. */
    private boolean joinedShared(LabTracker tracker, User viewer) {
        if (tracker.getRoomId() == null || viewer == null) {
            return false;
        }
        return roomRepository.findById(tracker.getRoomId())
                .filter(room -> room.getEnvironment() != null && tracker.getLabStarted() != null
                        && room.getEnvironment().getId().equals(tracker.getLabStarted().getId()))
                .map(room -> !currentUser.isOut(viewer, room) && labSessionService.joined(room, viewer))
                .orElse(false);
    }

    public record MoveRequest(String remoteServerId, boolean startFresh) {
    }

    /**
     * Admins move a team's lab to another server. A deployed lab is only moved with startFresh: its
     * copy is destroyed and a fresh one started on the new server.
     */
    @PostMapping("{labTrackerId}/move")
    public ResponseEntity<ApiResponse<LabActionResult>> moveLabTracker(@PathVariable String labTrackerId,
                                                                       @RequestBody MoveRequest request) {
        if (request == null || request.remoteServerId() == null || request.remoteServerId().isBlank()) {
            throw new IllegalArgumentException("Pick a server to move the lab to");
        }
        RemoteServer target = remoteServerService.findServerById(request.remoteServerId());
        LabActionResult result = labService.moveLab(labTrackerId, target, request.startFresh());
        HttpStatus status = result.isSuccessful() ? HttpStatus.OK : HttpStatus.BAD_GATEWAY;
        return ResponseEntity.status(status).body(ApiResponse.<LabActionResult>builder()
                .code(status.value())
                .message(result.getOutput())
                .data(result)
                .build());
    }

    /** Pushes the copy's automatic pause back by its environment's extend step. */
    @PostMapping("{labTrackerId}/extend")
    public ResponseEntity<ApiResponse<LabTracker>> extend(@PathVariable String labTrackerId) {
        LabTracker extended = labService.extend(labTrackerId);
        return createSuccessResponse(extended, "Extended by "
                + CopyLifetimes.duration(extended.getLabStarted().getExtendMinutes()));
    }

    @GetMapping("{labTrackerId}")
    public ResponseEntity<ApiResponse<LabTracker>> getLabTrackerById(@PathVariable String labTrackerId) {
        Optional<LabTracker> labTracker = labTrackerService.findLabTrackerById(labTrackerId);
        labTracker.ifPresent(currentUser::requireTrackerAccess);
        return labTracker.isPresent()
                ? createSuccessResponse(labTracker.get(), "Lab tracker " + labTrackerId + " retrieved successfully.")
                : createNotFoundResponse(LabTracker.class, labTrackerId);
    }

    /**
     * How to log in to a copy: the bastion's SSH address and port, and a username and password. {@code personal} is
     * true when they are the caller's own login on the copy rather than its shared one; {@code waiting} names the
     * machines still starting that do not have it yet.
     */
    public record LabAccess(String username, String password, String address, Integer port, String labSubnet,
                            String bastion, boolean personal, String waiting) {
        LabAccess(String username, String password, String address, Integer port, String labSubnet, String bastion) {
            this(username, password, address, port, labSubnet, bastion, false, null);
        }
    }

    /**
     * Only those who work in the copy (its team, or everyone in a shared copy's lab), facilitators and admins
     * may read the password; it is decrypted here and never logged. VM copies log in to their bastion VM,
     * Docker copies to the service the agent published. On a copy with player logins, players get their own,
     * made on first access (which can take a few seconds); facilitators and admins keep the shared one.
     */
    @GetMapping("{labTrackerId}/access")
    public ResponseEntity<ApiResponse<LabAccess>> getLabAccess(@PathVariable String labTrackerId) {
        LabTracker labTracker = labTrackerService.findLabTrackerById(labTrackerId)
                .orElseThrow(() -> new ResourceNotFoundException("This lab could not be found."));
        currentUser.requireTrackerAccess(labTracker);
        DockerBastion docker = labTracker.getDockerBastion();
        List<ProxmoxVM> vms = labTracker.getVms() != null ? labTracker.getVms() : List.of();
        ProxmoxVM bastion = docker != null ? null : vms.stream().filter(ProxmoxVM::isBastion).findFirst().orElse(null);
        String address = docker != null ? docker.accessAddress() : bastion != null ? bastion.getAccessAddress() : null;
        Integer port = docker != null ? docker.accessPort()
                : bastion != null ? (bastion.getAccessPort() != null ? bastion.getAccessPort() : 22) : null;
        String subnet = docker != null ? docker.labSubnet() : bastion != null ? bastion.getLabSubnet() : null;
        String name = docker != null ? docker.name() : bastion != null ? bastion.getName() : null;
        if (!currentUser.canControl(labTracker) && labAccountService.appliesTo(labTracker)) {
            LabAccountService.Login login = labAccountService.ensure(labTracker, currentUser.user());
            return createSuccessResponse(new LabAccess(login.username(), login.password(), address, port, subnet, name, true,
                    login.waiting()), login.waiting() != null ? login.waiting() : "Your lab login");
        }
        String password = labTracker.getAccessPassword() != null ? aesUtil.decrypt(labTracker.getAccessPassword()) : null;
        if (docker != null) {
            return createSuccessResponse(new LabAccess(docker.username(), password, address, port, subnet, name), "Lab access");
        }
        if (bastion == null && labTracker.getAccessPassword() == null) {
            throw new ResourceNotFoundException("This lab has no login");
        }
        String username = bastion != null && bastion.getCiuser() != null ? bastion.getCiuser()
                : vms.stream().map(ProxmoxVM::getCiuser).filter(Objects::nonNull).findFirst().orElse(null);
        return createSuccessResponse(new LabAccess(username, password, address, port, subnet, name), "Lab access");
    }

    @PostMapping
    public ResponseEntity<ApiResponse<LabTracker>> createLabTracker(@RequestBody LabTracker labTracker) {
        LabTracker createdLabTracker = labTrackerService.createLabTracker(labTracker);
        return ResponseEntity.status(HttpStatus.CREATED).body(ApiResponse.<LabTracker>builder()
                .code(HttpStatus.CREATED.value())
                .message("Lab tracker created successfully.")
                .data(createdLabTracker)
                .build());
    }

    @PostMapping("/many")
    public ResponseEntity<ApiResponse<List<LabTracker>>> createManyLabTrackers(@RequestBody List<LabTracker> labTrackers) {
        List<LabTracker> createdLabTrackers = labTrackerService.createManyLabTrackers(labTrackers);
        return ResponseEntity.status(HttpStatus.CREATED).body(ApiResponse.<List<LabTracker>>builder()
                .code(HttpStatus.CREATED.value())
                .message("Lab trackers created successfully.")
                .data(createdLabTrackers)
                .build());
    }

    @DeleteMapping("/{id}")
    public ResponseEntity<ApiResponse<LabTracker>> deleteLabTracker(@PathVariable String id) {
        LabTracker deletedLabTracker = labTrackerService.deleteLabTracker(id);

        return ResponseEntity.status(HttpStatus.OK).body(ApiResponse.<LabTracker>builder()
                .code(HttpStatus.OK.value())
                .message("Lab tracker deleted successfully.")
                .data(deletedLabTracker)
                .build());
    }

    @PutMapping("/{id}")
    public ResponseEntity<ApiResponse<LabTracker>> updateLabTracker(@RequestBody LabTracker labTracker) {
        // The password and generation never reach the client, so an edit keeps the stored ones
        if (labTracker.getId() != null) {
            labTrackerService.findLabTrackerById(labTracker.getId())
                    .ifPresent(existing -> {
                        labTracker.setAccessPassword(existing.getAccessPassword());
                        labTracker.setGeneration(existing.getGeneration());
                        labTracker.setContainersMark(existing.getContainersMark());
                    });
        }
        LabTracker updatedLabTracker = labTrackerService.updateLabTracker(labTracker);

        return ResponseEntity.status(HttpStatus.OK).body(ApiResponse.<LabTracker>builder()
                .code(HttpStatus.OK.value())
                .message( "Lab tracker updated successfully.")
                .data(updatedLabTracker)
                .build());
    }

    @GetMapping("/settings/{labTrackerId}/{remoteServerId}")
    public ResponseEntity<ApiResponse<Map<String, Object>>> getLabConfiguration(@PathVariable String labTrackerId,
                                                                       @PathVariable String remoteServerId) {
        RemoteServer remoteServer = remoteServerService.findServerById(remoteServerId);
        Optional<LabTracker> labTrackerOptional = labTrackerService.findLabTrackerById(labTrackerId);
        LabTracker labTracker = labTrackerOptional.orElseThrow(() -> new ResourceNotFoundException("This lab could not be found."));
        // Compose files and volumes can hold answers, so only those who run the copy see them
        currentUser.requireTrackerControl(labTracker);
        Map<String, Object> response = labService.getLabConfiguration(labTracker, remoteServer);

        return ResponseEntity.ok(
                ApiResponse.<Map<String, Object>>builder()
                        .code(HttpStatus.OK.value())
                        .message(String.format("LabTracker id %s settings retrieved!", labTrackerId))
                        .data(response)
                        .build()
        );
    }

    @PostMapping(value = "/settings/{labTrackerId}/{remoteServerId}")
    public ResponseEntity<ApiResponse<List<RemoteCommandResponse>>> addVolumeFiles(@PathVariable String labTrackerId,
                                                               @PathVariable String remoteServerId,
                                                               @RequestParam("volumeChanges") String volumeChangesJson,
                                                               @RequestParam("files") List<MultipartFile> files) {

        // Deserialize volumeChanges JSON
        ObjectMapper objectMapper = new ObjectMapper();

        List<VolumeChangeRequest> volumeChanges;
        try {
            volumeChanges = objectMapper.readValue(volumeChangesJson, new TypeReference<>() {
            });
        } catch (JsonProcessingException e) {
            throw new RuntimeException(e);
        }

        RemoteServer remoteServer = remoteServerService.findServerById(remoteServerId);
        Optional<LabTracker> labTrackerOptional = labTrackerService.findLabTrackerById(labTrackerId);
        LabTracker labTracker = labTrackerOptional.orElseThrow(() -> new ResourceNotFoundException("This lab could not be found."));
        currentUser.requireTrackerControl(labTracker);
        List<RemoteCommandResponse> result = labTrackerService.addVolumeFiles(labTracker, remoteServer, volumeChanges, files);

        return ResponseEntity.ok(
                ApiResponse.<List<RemoteCommandResponse>>builder()
                        .code(HttpStatus.OK.value())
                        .message(String.format("Upload for id %s success!", labTrackerId))
                        .data(result)
                        .build()
        );
    }


    @GetMapping("/logs/{labTrackerId}/{remoteServerId}/{service}")
    public ResponseEntity<ApiResponse<String>> getLabLogs(@PathVariable String labTrackerId,
                                                                       @PathVariable String remoteServerId,
                                                          @PathVariable String service) {

        RemoteServer remoteServer = remoteServerService.findServerById(remoteServerId);
        Optional<LabTracker> labTrackerOptional = labTrackerService.findLabTrackerById(labTrackerId);
        LabTracker labTracker = labTrackerOptional.orElseThrow(() -> new ResourceNotFoundException("This lab could not be found."));
        // Service logs can print answers too
        currentUser.requireTrackerControl(labTracker);
        String response = labTrackerService.getLabLogs(labTracker, remoteServer, service);

        return ResponseEntity.ok(
                ApiResponse.<String>builder()
                        .code(HttpStatus.OK.value())
                        .message(String.format("LabTracker id %s logs retrieved!", labTrackerId))
                        .data(response)
                        .build()
        );
    }

    @GetMapping("/refresh/{labTrackerId}")
    public ResponseEntity<ApiResponse<LabTracker>> refreshLabTracker(@PathVariable String labTrackerId) {
        Optional<LabTracker> labTrackerOptional = labTrackerService.findLabTrackerById(labTrackerId);
        LabTracker labTracker = labTrackerOptional.orElseThrow(() -> new ResourceNotFoundException("This lab could not be found."));
        currentUser.requireTrackerAccess(labTracker);

        LabTracker refreshedLabTracker = labTrackerService.refreshLabTracker(labTracker);
        return ResponseEntity.ok(
                ApiResponse.<LabTracker>builder()
                        .code(HttpStatus.OK.value())
                        .message(labTracker.equals(refreshedLabTracker) ?
                                String.format("No updates to the lab tracker: %s", labTrackerId) : String.format("LabTracker id %s updated!", labTrackerId) )
                        .data(refreshedLabTracker)
                        .build()
        );
    }
}
