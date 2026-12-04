package com.infernokun.amaterasu.models.entities.ctf.dto.play;

import com.infernokun.amaterasu.models.entities.lab.LabTracker;
import com.infernokun.amaterasu.models.entities.lab.dto.ServerAvailability;
import com.infernokun.amaterasu.models.enums.EnvironmentMode;
import com.infernokun.amaterasu.models.enums.EnvironmentStatus;
import com.infernokun.amaterasu.models.enums.LabType;

import java.util.List;

/**
 * A lab's environment as one viewer sees it: the copy they work in (the shared one, their team's,
 * or the solo copy when they have no team) and its status. {@code tracker} is null until that copy
 * exists. Only those who run the lab may control it, and only they get {@code copies}: every copy
 * with its status. {@code note} says why the viewer cannot act, when they cannot. For them,
 * {@code startsOn} names the server a new copy would start on, or {@code cannotStart} says why none can,
 * and {@code servers} gives every server of its kind with whether it can start there.
 */
public record EnvironmentView(
        String labId,
        String labName,
        LabType labType,
        EnvironmentMode mode,
        EnvironmentStatus status,
        String trackerId,
        LabTracker tracker,
        String copyLabel,
        boolean canControl,
        String note,
        int copiesRunning,
        List<EnvironmentCopy> copies,
        String startsOn,
        String cannotStart,
        List<ServerAvailability> servers) {

    /**
     * One copy for those who run the lab. {@code target} names it in start, pause and stop:
     * "shared", "solo" or "team:" and the team's id. {@code server} is where it is deployed; Start goes
     * there, or to {@code startsOn} when it is not deployed. When its server is offline, {@code freshOn}
     * names where a fresh copy can start instead.
     */
    public record EnvironmentCopy(String target, String label, String teamId, boolean solo, int members,
                                  EnvironmentStatus status, String trackerId, LabTracker tracker,
                                  String server, boolean serverOnline, String startsOn, String freshOn) {
    }
}
