package com.infernokun.amaterasu.services.entity.ctf;

import com.infernokun.amaterasu.models.entities.ctf.CTFEntity;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Unlock chains: a question's relatedChallengeIds are the questions to solve before it opens. Only questions
 * players can see count, so hiding or deleting one never locks another for good.
 */
public final class Prerequisites {
    private Prerequisites() {
    }

    /** The prerequisites of {@code challenge} among {@code available} that are not in {@code solved}, in order. */
    public static List<String> unmet(CTFEntity challenge, Set<String> solved, Set<String> available) {
        if (challenge.getRelatedChallengeIds() == null || solved.contains(challenge.getId())) {
            return List.of();
        }
        return challenge.getRelatedChallengeIds().stream()
                .filter(Objects::nonNull)
                .filter(id -> !id.equals(challenge.getId()) && available.contains(id) && !solved.contains(id))
                .distinct()
                .toList();
    }

    /**
     * The cleaned list for a question in a lab: ids of other questions in the same lab, once each. Rejects
     * anything that would make a question wait on itself, directly or through others.
     */
    public static List<String> require(String challengeId, List<String> requires, Collection<CTFEntity> inRoom) {
        if (requires == null || requires.isEmpty()) {
            return new ArrayList<>();
        }
        Map<String, CTFEntity> byId = new HashMap<>();
        inRoom.forEach(question -> byId.put(question.getId(), question));
        List<String> cleaned = requires.stream().filter(Objects::nonNull).map(String::trim).filter(id -> !id.isEmpty())
                .distinct().toList();
        if (challengeId != null && cleaned.contains(challengeId)) {
            throw new IllegalArgumentException("A question cannot require itself");
        }
        // Deleted questions, or ones from another lab, are dropped
        cleaned = cleaned.stream().filter(byId::containsKey).toList();
        if (challengeId != null) {
            Map<String, List<String>> graph = new HashMap<>();
            byId.forEach((id, question) -> graph.put(id, question.getRelatedChallengeIds() == null ? List.of()
                    : question.getRelatedChallengeIds()));
            graph.put(challengeId, cleaned);
            String loop = cycleThrough(challengeId, graph);
            if (loop != null) {
                CTFEntity other = byId.get(loop);
                throw new IllegalArgumentException("That makes a loop: " + (other != null ? other.getQuestion() : "another question")
                        + " already waits on this one");
            }
        }
        return new ArrayList<>(cleaned);
    }

    /** A question on a path that leads back to {@code start}, or null when there is no loop. */
    static String cycleThrough(String start, Map<String, List<String>> graph) {
        Set<String> seen = new HashSet<>();
        List<String[]> stack = new ArrayList<>();
        for (String next : graph.getOrDefault(start, List.of())) {
            stack.add(new String[]{next, next});
        }
        while (!stack.isEmpty()) {
            String[] entry = stack.removeLast();
            String node = entry[0];
            if (node.equals(start)) {
                return entry[1];
            }
            if (!seen.add(node)) {
                continue;
            }
            for (String next : graph.getOrDefault(node, List.of())) {
                stack.add(new String[]{next, entry[1]});
            }
        }
        return null;
    }
}
