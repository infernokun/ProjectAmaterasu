package com.infernokun.amaterasu.services.accounts;

import com.infernokun.amaterasu.models.entities.lab.LabTracker;

/**
 * Where players' own logins are made in a copy. The Docker agent runs amaterasu-account in the copy's labelled
 * containers; Proxmox guest agents run it in VMs cloned from templates tagged accounts. A mixed copy uses both.
 */
public interface CopyAccounts {
    enum Action { ADD, LOCK, UNLOCK, REMOVE, KILL }

    /** Whether this copy gives players their own logins through this implementation. */
    boolean supports(LabTracker tracker);

    /** Whether the copy's hosts are up, so an action can run now. */
    boolean running(LabTracker tracker);

    /** Whether an action can run now on at least one host; the others get it once they are up. */
    default boolean anyRunning(LabTracker tracker) {
        return running(tracker);
    }

    /** While the copy runs but not every host is up: which is not, in words for players ("VM win10 is starting"). */
    default String notReady(LabTracker tracker) {
        return null;
    }

    /** The longest login name every host of the copy takes (Windows: 20). */
    default int maxNameLength(LabTracker tracker) {
        return 32;
    }

    /**
     * Runs one action for one login on every host of the copy that takes accounts. {@code password} is only for
     * ADD and {@code group} is the shared team group or null. Throws {@link Failed} when any host did not do it.
     */
    void apply(LabTracker tracker, Action action, String username, String password, String group);

    /**
     * As {@link #apply}, on the hosts that are up now only. Returns false when a host was left for later because it
     * is not up yet; throws {@link Failed} when a host that is up did not do it.
     */
    default boolean applyReady(LabTracker tracker, Action action, String username, String password, String group) {
        apply(tracker, action, username, password, group);
        return true;
    }

    /** Why an account action did not happen, in words for players and staff; never holds the password. */
    class Failed extends RuntimeException {
        public Failed(String message) {
            super(message);
        }
    }
}
