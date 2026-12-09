package com.infernokun.amaterasu.services.sessions;

import com.infernokun.amaterasu.models.entities.lab.LabTracker;

import java.util.OptionalInt;

/**
 * Open SSH sessions in a copy, read from the copy itself, so a player working over their own SSH client counts as
 * active. One implementation per kind of host: Docker copies through the agent; VM copies can add one (a guest-agent
 * read of the same connection table on Linux).
 */
public interface CopySessions {
    boolean supports(LabTracker tracker);

    /** Sessions open now; empty when they could not be read. */
    OptionalInt open(LabTracker tracker);
}
