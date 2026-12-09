package com.infernokun.amaterasu.utils;

import com.infernokun.amaterasu.models.entities.lab.LabTracker;
import com.infernokun.amaterasu.models.entities.lab.RemoteServer;
import com.infernokun.amaterasu.models.enums.LabType;
import com.infernokun.amaterasu.models.proxmox.ProxmoxVM;
import com.infernokun.amaterasu.services.entity.lab.LabTrackerService;

import java.util.List;

/**
 * Which copies take managed logins: Docker labs (and the container half of a mixed lab) on a host with the agent,
 * whose bastion is labelled amaterasu.accounts, and VM or mixed labs with VMs cloned from templates tagged accounts.
 * A shared copy gives each player their own login, a team's copy one login for the whole team. Everything else keeps
 * the copy's built-in login, as does a player's own copy, which nobody else uses.
 */
public final class PlayerLogins {
    private PlayerLogins() {
    }

    /** Each player gets their own login: shared copies only. */
    public static boolean on(LabTracker tracker) {
        return tracker != null && tracker.isShared() && (docker(tracker) || vms(tracker));
    }

    /** The team's members share one managed login. */
    public static boolean team(LabTracker tracker) {
        return tracker != null && tracker.isTeamCopy() && (docker(tracker) || vms(tracker));
    }

    /** Either kind of managed login. */
    public static boolean managed(LabTracker tracker) {
        return on(tracker) || team(tracker);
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
