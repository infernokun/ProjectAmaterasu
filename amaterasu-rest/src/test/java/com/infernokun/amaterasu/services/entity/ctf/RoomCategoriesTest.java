package com.infernokun.amaterasu.services.entity.ctf;

import com.infernokun.amaterasu.models.entities.ctf.Room;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class RoomCategoriesTest {

    private static Room room(String... categories) {
        return Room.builder().categories(new ArrayList<>(Arrays.asList(categories))).build();
    }

    @Test
    void normalizeTrimsDropsBlanksAndCaseInsensitiveRepeatsKeepingOrder() {
        assertThat(RoomCategories.normalize(Arrays.asList("  Web ", "", null, "Forensics", "web", "  Blue   team  ", "FORENSICS")))
                .containsExactly("Web", "Forensics", "Blue team");
    }

    @Test
    void normalizeOfNothingIsEmpty() {
        assertThat(RoomCategories.normalize(null)).isEmpty();
        assertThat(RoomCategories.normalize(List.of(" ", "\t"))).isEmpty();
    }

    @Test
    void normalizeRefusesLongCategoriesAndTooMany() {
        String longest = "x".repeat(RoomCategories.MAX_LENGTH);
        assertThat(RoomCategories.normalize(List.of(longest))).containsExactly(longest);
        assertThatThrownBy(() -> RoomCategories.normalize(List.of(longest + "y")))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("40 characters");

        List<String> eight = List.of("a", "b", "c", "d", "e", "f", "g", "h");
        assertThat(RoomCategories.normalize(eight)).hasSize(8);
        List<String> nine = new ArrayList<>(eight);
        nine.add("i");
        assertThatThrownBy(() -> RoomCategories.normalize(nine))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("up to 8");
        // Repeats do not count towards the limit
        nine.set(8, "A");
        assertThat(RoomCategories.normalize(nine)).hasSize(8);
    }

    @Test
    void distinctListsEachCategoryOnceSortedIgnoringCase() {
        assertThat(RoomCategories.distinct(List.of(room("web", "Crypto"), room("Web", "blue team"), room(), new Room())))
                .containsExactly("blue team", "Crypto", "web");
    }
}
