package com.infernokun.amaterasu.controllers.entity.lab;

import com.infernokun.amaterasu.components.CurrentUser;
import com.infernokun.amaterasu.controllers.BaseController;
import com.infernokun.amaterasu.models.ApiResponse;
import com.infernokun.amaterasu.models.LabBlueprint.Machine;
import com.infernokun.amaterasu.models.entities.lab.dto.BlueprintView;
import com.infernokun.amaterasu.models.entities.lab.dto.BuildOutcome;
import com.infernokun.amaterasu.models.entities.lab.dto.MachineFileView;
import com.infernokun.amaterasu.models.enums.Role;
import com.infernokun.amaterasu.services.alt.AgentDockerClient.BuilderBase;
import com.infernokun.amaterasu.services.entity.lab.LabMachineService;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;

import java.util.List;

/** Environments built from base machines: bases, the machines, their files and builds. Authors only. */
@RestController
@RequiredArgsConstructor
@RequestMapping("/api/labs")
public class LabMachineController extends BaseController {
    private final LabMachineService labMachineService;
    private final CurrentUser currentUser;

    /** The machines as the builder sends them. */
    public record MachinesRequest(List<Machine> machines) {
    }

    private void requireAuthor() {
        if (!currentUser.isAdmin() && !currentUser.hasRole(Role.CREATOR)) {
            throw new AccessDeniedException("Only authors build environments");
        }
    }

    @GetMapping("/builder/bases")
    public ResponseEntity<ApiResponse<List<BuilderBase>>> bases(@RequestParam String remoteServerId) {
        requireAuthor();
        return createSuccessResponse(labMachineService.bases(remoteServerId), "Bases");
    }

    @GetMapping("/{labId}/blueprint")
    public ResponseEntity<ApiResponse<BlueprintView>> blueprint(@PathVariable String labId) {
        requireAuthor();
        return createSuccessResponse(labMachineService.blueprint(labId), "Machines");
    }

    @PutMapping("/{labId}/blueprint")
    public ResponseEntity<ApiResponse<BlueprintView>> saveBlueprint(@PathVariable String labId,
                                                                    @RequestBody MachinesRequest request) {
        requireAuthor();
        return createSuccessResponse(labMachineService.save(labId, request == null ? null : request.machines()),
                "Machines saved");
    }

    @PostMapping(value = "/{labId}/machine-files", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public ResponseEntity<ApiResponse<MachineFileView>> upload(@PathVariable String labId,
                                                               @RequestParam("file") MultipartFile file) {
        requireAuthor();
        MachineFileView saved = labMachineService.upload(labId, file);
        return ResponseEntity.status(HttpStatus.CREATED).body(ApiResponse.<MachineFileView>builder()
                .code(HttpStatus.CREATED.value()).message("Uploaded " + saved.name()).data(saved).build());
    }

    @DeleteMapping("/{labId}/machine-files/{fileId}")
    public ResponseEntity<ApiResponse<BlueprintView>> deleteFile(@PathVariable String labId, @PathVariable String fileId) {
        requireAuthor();
        return createSuccessResponse(labMachineService.deleteFile(labId, fileId), "File removed");
    }

    /** Builds every machine on the Docker hosts; a failure is answered 200 with the machine and its log. */
    @PostMapping("/{labId}/build")
    public ResponseEntity<ApiResponse<BuildOutcome>> build(@PathVariable String labId) {
        requireAuthor();
        BuildOutcome outcome = labMachineService.build(labId);
        return createSuccessResponse(outcome, outcome.message());
    }
}
