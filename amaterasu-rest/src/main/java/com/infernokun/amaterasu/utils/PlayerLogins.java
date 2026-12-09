package com.infernokun.amaterasu.utils;

import com.infernokun.amaterasu.models.entities.lab.LabTracker;
import com.infernokun.amaterasu.models.entities.lab.RemoteServer;
import com.infernokun.amaterasu.models.enums.LabType;
import com.infernokun.amaterasu.models.proxmox.ProxmoxVM;
import com.infernokun.amaterasu.services.entity.lab.LabTrackerService;

import java.util.List;

/**
 * Which copies give each player their own login: Docker labs (and the container half of a mixed lab) on a host
 * with the agent, whose bastion is labelled amaterasu.accounts, and VM or mixed labs with VMs cloned from templates
 * tagged accounts. Everything else keeps the copy's shared login, as does a player's own copy, which nobody else uses.
 */
public final class PlayerLogins {
    private PlayerLogins() {
    }

    public static boolean on(LabTracker tracker) {
        if (tracker == null || tracker.isPlayerCopy()) {
            return false;
        }
        return docker(tracker) || vms(tracker);
    }

    /** The copy's containers take player logins. */
    public static boolean docker(LabTracker tracker) {
        LabType type = type(tracker);
        if (type != LabType.DOCKER_COMPOSE && type != LabType.MIXED) {
            return false;
        }
        RemoteServer server = LabTrackerService.dockerServerFor(tracker, null);
        return RemoteServer.usesAgent(server) && ComposeFacts.bastionHasAccounts(tracker.getLabStarted().getComposeContent());
    }

    /** At least one of the copy's VMs takes player logins. */
    public static boolean vms(LabTracker tracker) {
        LabType type = type(tracker);
        return (type == LabType.VIRTUAL_MACHINE || type == LabType.MIXED) && !accountVms(tracker).isEmpty();
    }

    /** The copy's VMs that take player logins. */
    public static List<ProxmoxVM> accountVms(LabTracker tracker) {
        return tracker == null || tracker.getVms() == null ? List.of()
                : tracker.getVms().stream().filter(vm -> vm.isAccounts() && vm.isGuestAgent()).toList();
    }

    private static LabType type(LabTracker tracker) {
        return tracker == null || tracker.getLabStarted() == null ? null : tracker.getLabStarted().getLabType();
    }
}
