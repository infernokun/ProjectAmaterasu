package com.infernokun.amaterasu.models.enums;

/** Whether an environment can start on a server, as the servers page and the start button see it. */
public enum EnvironmentFit {
    /** Everything it needs is there. */
    READY,
    /** A Proxmox node without one or more of its VM templates. */
    MISSING_TEMPLATES,
    /** A Docker host without one or more of its images; hosts never pull them. */
    MISSING_IMAGES,
    /** The environment itself is not ready: no templates picked, or a compose file not yet validated. */
    NOT_READY,
    /** The server did not answer its last check. */
    OFFLINE,
    /** The server answered, but its templates or images could not be read. */
    UNKNOWN,
    /** A Docker host for a VM environment, or the other way round. */
    WRONG_TYPE
}
