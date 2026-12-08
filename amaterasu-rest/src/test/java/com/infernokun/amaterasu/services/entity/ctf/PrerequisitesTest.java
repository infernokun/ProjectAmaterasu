package com.infernokun.amaterasu.services.entity.ctf;

import com.infernokun.amaterasu.models.entities.ctf.CTFEntity;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class PrerequisitesTest {

    private static CTFEntity question(String id, String... requires) {
        CTFEntity question = new CTFEntity();
        question.setId(id);
        question.setQuestion("Question " + id);
        question.setRelatedChallengeIds(new ArrayList<>(List.of(requires)));
        return question;
    }

    @Test
    void unmetListsOnlyVisibleUnsolvedPrerequisites() {
        CTFEntity c = question("c", "a", "b", "hidden");
        assertThat(Prerequisites.unmet(c, Set.of("a"), Set.of("a", "b", "c"))).containsExactly("b");
        assertThat(Prerequisites.unmet(c, Set.of("a", "b"), Set.of("a", "b", "c"))).isEmpty();
        // Already solved stays open even if a prerequisite was added later
        assertThat(Prerequisites.unmet(c, Set.of("c"), Set.of("a", "b", "c"))).isEmpty();
    }

    @Test
    void requireDropsUnknownIdsAndDuplicates() {
        List<CTFEntity> room = List.of(question("a"), question("b"));
        assertThat(Prerequisites.require("b", List.of("a", "a", "gone", " "), room)).containsExactly("a");
        assertThat(Prerequisites.require(null, null, room)).isEmpty();
    }

    @Test
    void requireRejectsSelfAndLoops() {
        List<CTFEntity> room = List.of(question("a", "c"), question("b", "a"), question("c"));
        assertThatThrownBy(() -> Prerequisites.require("c", List.of("c"), room))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("itself");
        // c -> b -> a -> c
        assertThatThrownBy(() -> Prerequisites.require("c", List.of("b"), room))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("loop");
        assertThat(Prerequisites.require("b", List.of("a", "c"), room)).containsExactly("a", "c");
    }
}
