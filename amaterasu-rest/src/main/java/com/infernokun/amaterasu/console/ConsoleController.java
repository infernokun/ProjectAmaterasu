package com.infernokun.amaterasu.console;

import com.infernokun.amaterasu.components.CurrentUser;
import com.infernokun.amaterasu.controllers.BaseController;
import com.infernokun.amaterasu.exceptions.ResourceNotFoundException;
import com.infernokun.amaterasu.models.ApiResponse;
import com.infernokun.amaterasu.models.entities.lab.LabTracker;
import com.infernokun.amaterasu.models.entities.lab.RemoteServer;
import com.infernokun.amaterasu.models.enums.LabType;
import com.infernokun.amaterasu.models.enums.ServerType;
import com.infernokun.amaterasu.models.proxmox.ProxmoxVM;
import com.infernokun.amaterasu.models.proxmox.ProxmoxVncTicket;
import com.infernokun.amaterasu.services.alt.ProxmoxService;
import com.infernokun.amaterasu.services.entity.lab.LabTrackerService;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.client.HttpStatusCodeException;

/**
 * Opens a browser console on one VM of a Proxmox lab. The caller's team must own the lab (admins may
 * open any). On a shared copy only staff may, unless the environment lets players. The browser then connects to {@code /socket-handler/console/{sessionId}}, which relays to
 * the node, so it never talks to Proxmox itself.
 */
@RestController
@RequiredArgsConstructor
@RequestMapping("/api/lab-tracker")
public class ConsoleController extends BaseController {
    private static final String CONSOLE_FAILED = "The console couldn't open. Try again.";
    static final String SHARED_CONSOLE_STAFF_ONLY = "Everyone shares this machine's screen, so its console is for staff."
            + " Connect with your own login instead.";

    private final LabTrackerService labTrackerService;
    private final ProxmoxService proxmoxService;
    private final ConsoleSessions consoleSessions;
    private final CurrentUser currentUser;

    /** {@code password} is the VNC password the node expects, valid for this one connection. */
    public record ConsoleSession(String sessionId, String path, String password, int vmid, String vmName) {
    }

    @PostMapping("/{labTrackerId}/vms/{vmid}/console")
    public ResponseEntity<ApiResponse<ConsoleSession>> open(@PathVariable String labTrackerId, @PathVariable int vmid) {
        LabTracker tracker = labTrackerService.findLabTrackerById(labTrackerId)
                .orElseThrow(() -> new ResourceNotFoundException("Lab not found"));
        currentUser.requireTrackerAccess(tracker);
        // A VM console is the machine's one screen: on a shared copy every player would share it
        if (tracker.isShared() && !playersMayOpen(tracker) && !currentUser.canControl(tracker)) {
            return unavailable(HttpStatus.FORBIDDEN, SHARED_CONSOLE_STAFF_ONLY);
        }

        ProxmoxVM vm = tracker.getVms() == null ? null : tracker.getVms().stream()
                .filter(candidate -> candidate.getVmid() == vmid).findFirst().orElse(null);
        if (vm == null) {
            throw new ResourceNotFoundException("VM " + vmid + " is not part of this lab");
        }
        RemoteServer server = tracker.getRemoteServer();
        if ((tracker.getLabStarted() != null && tracker.getLabStarted().getLabType() != LabType.VIRTUAL_MACHINE
                && tracker.getLabStarted().getLabType() != LabType.MIXED)
                || server == null || server.getServerType() != ServerType.PROXMOX) {
            return unavailable(HttpStatus.CONFLICT, "This lab has no console.");
        }
        if (vm.getStatus() != null && !"running".equals(vm.getStatus())) {
            return unavailable(HttpStatus.CONFLICT, vm.getName() + " is " + vm.getStatus() + ". Start or resume the lab first.");
        }

        ProxmoxVncTicket ticket;
        try {
            // PVE reuses a removed VM's id, so the id alone could open another copy's VM
            if (!proxmoxService.isOwnVm(server, tracker, vmid)) {
                return unavailable(HttpStatus.CONFLICT, vm.getName() + " is no longer part of this lab. Ask staff to rebuild it.");
            }
            ticket = proxmoxService.createVncProxy(server, vmid);
        } catch (HttpStatusCodeException e) {
            LOGGER.warn("Proxmox refused a console for VM {} on {}: {} {}", vmid, server.getName(), e.getStatusCode(),
                    e.getResponseBodyAsString());
            return unavailable(HttpStatus.BAD_GATEWAY, CONSOLE_FAILED);
        } catch (IllegalStateException e) {
            LOGGER.warn("No console for VM {} on {}: {}", vmid, server.getName(), e.getMessage());
            return unavailable(HttpStatus.BAD_GATEWAY, CONSOLE_FAILED);
        }

        String sessionId = consoleSessions.issue(currentUser.id(), server.getId(), vmid, ticket, tracker.getId());
        return createSuccessResponse(new ConsoleSession(sessionId, "/socket-handler/console/" + sessionId,
                ticket.ticket(), vmid, vm.getName()), "Console ready.");
    }

    private static boolean playersMayOpen(LabTracker tracker) {
        return tracker.getLabStarted() != null && Boolean.TRUE.equals(tracker.getLabStarted().getSharedConsolesForPlayers());
    }

    private static ResponseEntity<ApiResponse<ConsoleSession>> unavailable(HttpStatus status, String message) {
        return ResponseEntity.status(status).body(ApiResponse.<ConsoleSession>builder()
                .code(status.value()).message(message).build());
    }
}
