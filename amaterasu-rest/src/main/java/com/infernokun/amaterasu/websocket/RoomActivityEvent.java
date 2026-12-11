package com.infernokun.amaterasu.websocket;

/**
 * Published when points change in a room (a solve, a hint, an award) or a flag is tried. {@code userId} is the
 * player it was about, when there is one; {@code everyone} false means only staff views and that player's own
 * change (a wrong attempt).
 */
public record RoomActivityEvent(String roomId, String userId, boolean everyone) {
    public RoomActivityEvent(String roomId) {
        this(roomId, null, true);
    }

    /** Points changed for a player: every open view of the lab may change. */
    public static RoomActivityEvent scored(String roomId, String userId) {
        return new RoomActivityEvent(roomId, userId, true);
    }

    /** An attempt that changed no points: only staff views and the player's own count it. */
    public static RoomActivityEvent attempt(String roomId, String userId) {
        return new RoomActivityEvent(roomId, userId, false);
    }
}
