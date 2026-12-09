package com.infernokun.amaterasu.services.entity.ctf;

import com.infernokun.amaterasu.models.entities.ctf.Room;

import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/** A lab's free-text categories, which players filter the Labs list by. */
public final class RoomCategories {
    public static final int MAX_LENGTH = 40;
    public static final int MAX_COUNT = 8;

    private RoomCategories() {
    }

    /**
     * Trimmed with inner spaces collapsed, blanks and case-insensitive repeats dropped, in the order given.
     * Refuses one over {@link #MAX_LENGTH} characters or more than {@link #MAX_COUNT}.
     */
    public static List<String> normalize(Collection<String> categories) {
        Map<String, String> kept = new LinkedHashMap<>();
        if (categories != null) {
            for (String category : categories) {
                String clean = category == null ? "" : category.strip().replaceAll("\\s+", " ");
                if (clean.isEmpty()) {
                    continue;
                }
                if (clean.length() > MAX_LENGTH) {
                    throw new IllegalArgumentException("Keep each category to " + MAX_LENGTH + " characters: " + clean);
                }
                kept.putIfAbsent(clean.toLowerCase(Locale.ROOT), clean);
            }
        }
        if (kept.size() > MAX_COUNT) {
            throw new IllegalArgumentException("A lab can have up to " + MAX_COUNT + " categories");
        }
        return new ArrayList<>(kept.values());
    }

    /** Every category these labs use once, the first spelling seen, sorted ignoring case. */
    public static List<String> distinct(Collection<Room> rooms) {
        Map<String, String> seen = new LinkedHashMap<>();
        for (Room room : rooms) {
            if (room.getCategories() == null) {
                continue;
            }
            for (String category : room.getCategories()) {
                if (category != null && !category.isBlank()) {
                    seen.putIfAbsent(category.strip().toLowerCase(Locale.ROOT), category.strip());
                }
            }
        }
        return seen.values().stream().sorted(String.CASE_INSENSITIVE_ORDER.thenComparing(String::compareTo)).toList();
    }
}
