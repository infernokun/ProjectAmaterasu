package com.infernokun.amaterasu.models;

import com.infernokun.amaterasu.models.enums.TeamMode;

/**
 * The team a score counted for when it was made, and the lab's team mode then. {@code teamId} is null when the
 * player had no team; {@code mode} is null on scores from before stamps existed.
 */
public record TeamStamp(String teamId, TeamMode mode) {
    public static final TeamStamp UNKNOWN = new TeamStamp(null, null);

    public static TeamStamp orUnknown(TeamStamp stamp) {
        return stamp == null ? UNKNOWN : stamp;
    }
}
