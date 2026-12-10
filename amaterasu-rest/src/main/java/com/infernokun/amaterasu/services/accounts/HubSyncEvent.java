package com.infernokun.amaterasu.services.accounts;

import java.util.Collection;
import java.util.List;

/**
 * These users' entries in the event directory may be out of date (role, team, profile). The password is set when the
 * user just proved or chose it, and is only held until the queued sync runs.
 */
public record HubSyncEvent(List<String> userIds, String password) {
    public static HubSyncEvent of(Collection<String> userIds) {
        return new HubSyncEvent(List.copyOf(userIds), null);
    }

    public static HubSyncEvent of(String userId) {
        return of(List.of(userId));
    }

    public static HubSyncEvent withPassword(String userId, String password) {
        return new HubSyncEvent(List.of(userId), password);
    }

    @Override
    public String toString() {
        return "HubSyncEvent[userIds=" + userIds + ", password=" + (password == null ? "none" : "***") + "]";
    }
}
