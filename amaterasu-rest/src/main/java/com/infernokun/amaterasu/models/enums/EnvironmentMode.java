package com.infernokun.amaterasu.models.enums;

/** How a lab's environment runs: not at all, one copy for everyone, one per team, or one per player. */
public enum EnvironmentMode {
    NONE,
    SHARED,
    PER_TEAM,
    /** Each player starts their own copy on demand, within the lab's maxPlayerCopies. */
    PER_PLAYER
}
