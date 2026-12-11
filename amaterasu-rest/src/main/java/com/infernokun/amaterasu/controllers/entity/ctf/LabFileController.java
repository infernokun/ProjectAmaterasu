package com.infernokun.amaterasu.controllers.entity.ctf;

import com.infernokun.amaterasu.components.CurrentUser;
import com.infernokun.amaterasu.models.ApiResponse;
import com.infernokun.amaterasu.exceptions.ResourceNotFoundException;
import com.infernokun.amaterasu.models.entities.ctf.Room;
import com.infernokun.amaterasu.models.entities.ctf.dto.play.LabFileView;
import com.infernokun.amaterasu.services.entity.AuditService;
import com.infernokun.amaterasu.services.entity.ctf.LabFileService;
import com.infernokun.amaterasu.services.entity.ctf.RoomService;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;

import jakarta.servlet.http.HttpServletResponse;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.List;

import static com.infernokun.amaterasu.utils.AmaterasuConstants.buildSuccessResponse;

/**
 * Files players download from a lab. SecurityConfig lets authors upload and delete; any signed in user
 * may list and download.
 */
@RestController
@RequiredArgsConstructor
@RequestMapping("/api/room/{roomId}/files")
public class LabFileController {
    private final LabFileService labFileService;
    private final RoomService roomService;
    private final AuditService auditService;
    private final CurrentUser currentUser;

    @GetMapping
    public ResponseEntity<ApiResponse<List<LabFileView>>> list(@PathVariable String roomId) {
        Room room = currentUser.requireCanSee(roomService.findByRoomId(roomId));
        return buildSuccessResponse("Lab files", labFileService.visible(room, currentUser.id()), HttpStatus.OK);
    }

    /** Uploads a file, or replaces the one with the same name. {@code name} defaults to the file's own. */
    @PostMapping(consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public ResponseEntity<ApiResponse<LabFileView>> upload(@PathVariable String roomId,
                                                           @RequestParam("file") MultipartFile file,
                                                           @RequestParam(value = "name", required = false) String name) {
        Room room = roomService.findByRoomId(roomId);
        LabFileView saved = labFileService.upload(room, file, name);
        auditService.record("LAB_FILE_UPLOADED", "ROOM", room.getId(), room.getName(), null,
                saved.name() + " (" + saved.size() + " bytes)");
        return buildSuccessResponse("Uploaded " + saved.name(), saved, HttpStatus.CREATED);
    }

    /** Streams a file the caller may see; a file of a question not yet open to them is not found. */
    @GetMapping("/{fileId}")
    public void download(@PathVariable String roomId, @PathVariable String fileId, HttpServletResponse response)
            throws IOException {
        Room room = currentUser.requireCanSee(roomService.findByRoomId(roomId));
        LabFileView file = labFileService.visible(room, currentUser.id()).stream()
                .filter(candidate -> candidate.id().equals(fileId))
                .findFirst()
                .orElseThrow(() -> new ResourceNotFoundException("File not found in this lab"));
        String base = file.name().substring(file.name().lastIndexOf('/') + 1);
        response.setStatus(HttpStatus.OK.value());
        response.setContentType(MediaType.APPLICATION_OCTET_STREAM_VALUE);
        response.setHeader(HttpHeaders.CONTENT_DISPOSITION, ContentDisposition.attachment()
                .filename(base, StandardCharsets.UTF_8).build().toString());
        response.setHeader("X-Content-Type-Options", "nosniff");
        response.setContentLengthLong(file.size());
        labFileService.write(file.id(), file.size(), response.getOutputStream());
    }

    @DeleteMapping("/{fileId}")
    public ResponseEntity<ApiResponse<LabFileView>> delete(@PathVariable String roomId, @PathVariable String fileId) {
        Room room = roomService.findByRoomId(roomId);
        LabFileView removed = labFileService.delete(roomId, fileId);
        auditService.record("LAB_FILE_DELETED", "ROOM", room.getId(), room.getName(), null, removed.name());
        return buildSuccessResponse("Deleted " + removed.name(), removed, HttpStatus.OK);
    }
}
