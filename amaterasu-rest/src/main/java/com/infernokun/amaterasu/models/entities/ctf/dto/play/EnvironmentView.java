package com.infernokun.amaterasu.models.entities.ctf.dto.play;

import com.infernokun.amaterasu.models.entities.lab.LabTracker;
import com.infernokun.amaterasu.models.entities.lab.dto.ServerAvailability;
import com.infernokun.amaterasu.models.enums.EnvironmentMode;
import com.infernokun.amaterasu.models.enums.EnvironmentStatus;
import com.infernokun.amaterasu.models.enums.LabRunState;
import com.infernokun.amaterasu.models.enums.LabType;
import com.infernokun.amaterasu.services.entity.lab.EnvironmentAvailabilityService;

import java.time.Instant;
import java.util.List;

/**
 * A lab's environment as one viewer sees it: the copy they work in (the shared one, their team's, or their own when
 * they have no team) and its status. {@code tracker} is null until that copy exists. Only those who run the lab may
 * control it, and only they get {@code copies}: every copy with its status. {@code note} says why the viewer cannot
 * act or what they wait for. For them, {@code startsOn} names the server a new copy would start on, or
 * {@code cannotStart} says why none can, and {@code servers} gives every server of its kind with whether it can start
 * there.
 * <p>
 * {@code ownedCopies}: a copy per team or player. {@code copyLimit} is how many may run at once (null for no lab
 * limit; a team's copy counts once), of which {@code copiesRunning} are. {@code linePosition} is the viewer's copy's
 * place in the waiting line from 1 (null when not waiting) and {@code lineLength} how many wait; those who run the lab
 * also get {@code line}, in order. {@code labState} and {@code labStartedAt} say whether staff started the lab and
 * when; {@code labRun} has the rest for those who run it. {@code joined}: the viewer joined the lab's current
 * session; until they do, a player sees no copy. {@code capacity}, for those who run it: what one copy needs and
 * about how many more fit on the servers now. {@code testCopies}, for them too: authors' deployed test copies, labelled
 * "Test copy · " and the author's name, which no count above includes.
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
        List<ServerAvailability> servers,
        boolean ownedCopies,
        Integer copyLimit,
        Integer linePosition,
        int lineLength,
        List<WaitingCopy> line,
        LabRunState labState,
        Instant labStartedAt,
        LabRunView labRun,
        boolean joined,
        EnvironmentAvailabilityService.Estimate capacity,
        List<EnvironmentCopy> testCopies) {

    /** One copy in the waiting line: a team's (named for it) or a player's. */
    public record WaitingCopy(String target, String label, String userId, String teamId, Instant since) {
    }

    /**
     * One copy for those who run the lab. {@code target} names it in start, pause and stop:
     * "shared", "team:" and the team's id, or the old "solo". {@code server} is where it is deployed; Start goes
     * there, or to {@code startsOn} when it is not deployed. When its server is offline, {@code freshOn}
     * names where a fresh copy can start instead. A player's own copy ("player:" and the user's id) has
     * {@code userId} and the player's name as its label.
     */
    public record EnvironmentCopy(String target, String label, String teamId, boolean solo, int members,
                                  EnvironmentStatus status, String trackerId, LabTracker tracker,
                                  String server, boolean serverOnline, String startsOn, String freshOn, String userId) {
    }
}
