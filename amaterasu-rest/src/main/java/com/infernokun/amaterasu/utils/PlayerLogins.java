package com.infernokun.amaterasu.utils;

import com.infernokun.amaterasu.models.entities.lab.LabTracker;
import com.infernokun.amaterasu.models.entities.lab.RemoteServer;
import com.infernokun.amaterasu.models.enums.LabType;
import com.infernokun.amaterasu.services.entity.lab.LabTrackerService;

/**
 * Which copies give each player their own login: Docker labs (and the container half of a mixed lab) on a host
 * with the agent, whose bastion is labelled amaterasu.accounts. Everything else keeps the copy's shared login, as does
 * a player's own copy, which nobody else uses.
 */
public final class PlayerLogins {
    private PlayerLogins() {
    }

    public static boolean on(LabTracker tracker) {
        if (tracker == null || tracker.getLabStarted() == null || tracker.isPlayerCopy()) {
            return false;
        }
        LabType type = tracker.getLabStarted().getLabType();
        if (type != LabType.DOCKER_COMPOSE && type != LabType.MIXED) {
            return false;
        }
        RemoteServer server = LabTrackerService.dockerServerFor(tracker, null);
        return RemoteServer.usesAgent(server) && ComposeFacts.bastionHasAccounts(tracker.getLabStarted().getComposeContent());
    }
}
