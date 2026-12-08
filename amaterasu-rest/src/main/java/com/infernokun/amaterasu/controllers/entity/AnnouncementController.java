package com.infernokun.amaterasu.controllers.entity;

import com.infernokun.amaterasu.components.CurrentUser;
import com.infernokun.amaterasu.controllers.BaseController;
import com.infernokun.amaterasu.models.ApiResponse;
import com.infernokun.amaterasu.models.entities.Announcement;
import com.infernokun.amaterasu.models.entities.ctf.Room;
import com.infernokun.amaterasu.models.enums.AnnouncementSeverity;
import com.infernokun.amaterasu.services.announcement.AnnouncementService;
import com.infernokun.amaterasu.services.entity.ctf.RoomService;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/**
 * Staff announcements. Anyone who can see a lab reads its announcements; admins and the lab's
 * facilitators post and delete them, and only admins post to everyone. SecurityConfig limits posting
 * and deleting to admins and facilitators; the service narrows facilitators to their own labs.
 */
@RestController
@RequiredArgsConstructor
public class AnnouncementController extends BaseController {
    private final AnnouncementService announcementService;
    private final RoomService roomService;
    private final CurrentUser currentUser;

    public record AnnouncementRequest(String message, AnnouncementSeverity severity) {
    }

    /** The lab's announcements and the site-wide ones, newest first. */
    @GetMapping("/api/room/{roomId}/announcements")
    public ResponseEntity<ApiResponse<List<Announcement>>> forRoom(@PathVariable String roomId) {
        Room room = currentUser.requireCanSee(roomService.findByRoomId(roomId));
        return createSuccessResponse(announcementService.forRoom(room), "Announcements");
    }

    @GetMapping("/api/announcements")
    public ResponseEntity<ApiResponse<List<Announcement>>> siteWide() {
        return createSuccessResponse(announcementService.siteWide(), "Announcements");
    }

    @PostMapping("/api/room/{roomId}/announcements")
    public ResponseEntity<ApiResponse<Announcement>> postToRoom(@PathVariable String roomId,
                                                                @RequestBody AnnouncementRequest request) {
        Room room = roomService.findByRoomId(roomId);
        return createSuccessResponse(announcementService.postToRoom(room, request.message(), request.severity()),
                "Announcement posted");
    }

    @PostMapping("/api/announcements")
    public ResponseEntity<ApiResponse<Announcement>> postToEveryone(@RequestBody AnnouncementRequest request) {
        return createSuccessResponse(announcementService.postToEveryone(request.message(), request.severity()),
                "Announcement posted");
    }

    @DeleteMapping("/api/announcements/{id}")
    public ResponseEntity<ApiResponse<Void>> delete(@PathVariable String id) {
        announcementService.delete(id);
        return createSuccessResponse(null, "Announcement deleted");
    }
}
