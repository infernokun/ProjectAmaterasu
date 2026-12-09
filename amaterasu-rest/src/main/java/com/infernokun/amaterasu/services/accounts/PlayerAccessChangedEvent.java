package com.infernokun.amaterasu.services.accounts;

import java.util.Collection;
import java.util.List;

/**
 * Who may use which copy may have changed for these users (team moves, removals, bans), or for everyone after a
 * lab-wide change such as its team mode. Their logins are locked or unlocked to match, after the change commits.
 */
public record PlayerAccessChangedEvent(List<String> userIds, boolean everyone) {
    public static PlayerAccessChangedEvent of(Collection<String> userIds) {
        return new PlayerAccessChangedEvent(List.copyOf(userIds), false);
    }

    public static PlayerAccessChangedEvent of(String userId) {
        return of(List.of(userId));
    }

    public static PlayerAccessChangedEvent all() {
        return new PlayerAccessChangedEvent(List.of(), true);
    }
}
