package com.infernokun.amaterasu.models.enums;

/**
 * How a lab's environment runs: not at all, one copy for everyone, or a copy per owner. PER_TEAM and PER_PLAYER
 * now mean the same (both kept for stored labs and published definitions): a team's members share their team's
 * copy, and a player without a team gets their own.
 */
public enum EnvironmentMode {
    NONE,
    SHARED,
    PER_TEAM,
    PER_PLAYER;

    /** A copy per team, or per player without one. */
    public boolean ownsCopies() {
        return this == PER_TEAM || this == PER_PLAYER;
    }
}
