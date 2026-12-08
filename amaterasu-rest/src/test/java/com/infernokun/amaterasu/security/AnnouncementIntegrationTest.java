package com.infernokun.amaterasu.security;

import com.fasterxml.jackson.databind.JsonNode;
import com.infernokun.amaterasu.models.entities.Notification;
import com.infernokun.amaterasu.models.entities.User;
import com.infernokun.amaterasu.models.entities.ctf.Room;
import com.infernokun.amaterasu.models.enums.Role;
import com.infernokun.amaterasu.repositories.NotificationRepository;
import com.infernokun.amaterasu.services.announcement.AnnouncementService;
import com.infernokun.amaterasu.websocket.AnnouncementEvent;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.event.ApplicationEvents;
import org.springframework.test.context.event.RecordApplicationEvents;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** Staff announcements: who posts and deletes them, who reads them, and what goes out when they do. */
@SpringBootTest
@AutoConfigureMockMvc
@RecordApplicationEvents
class AnnouncementIntegrationTest extends IntegrationSupport {
    @Autowired ApplicationEvents applicationEvents;
    @Autowired NotificationRepository notificationRepository;

    private static Map<String, Object> message(String text) {
        return Map.of("message", text, "severity", "INFO");
    }

    private String posted(String path, Object body, String token) throws Exception {
        return data(send(post(path), body, token).andExpect(status().isOk()).andReturn()).get("id").asText();
    }

    private List<String> ids(String path, String token) throws Exception {
        JsonNode list = data(call(get(path), token).andExpect(status().isOk()).andReturn());
        List<String> ids = new ArrayList<>();
        list.forEach(item -> ids.add(item.get("id").asText()));
        return ids;
    }

    private List<AnnouncementEvent> announced() {
        return applicationEvents.stream(AnnouncementEvent.class).toList();
    }

    @Test
    void membersCannotPostOrDelete() throws Exception {
        User member = user(Role.MEMBER, team());
        Room room = room();
        join(member, room);
        String token = token(member);
        String posted = posted("/api/room/" + room.getId() + "/announcements", message("Break at noon"), admin());

        send(post("/api/room/" + room.getId() + "/announcements"), message("hi"), token).andExpect(status().isForbidden());
        send(post("/api/announcements"), message("hi"), token).andExpect(status().isForbidden());
        call(delete("/api/announcements/" + posted), token).andExpect(status().isForbidden());
        assertThat(ids("/api/room/" + room.getId() + "/announcements", token)).contains(posted);
    }

    @Test
    void facilitatorsPostAndDeleteOnlyInTheirOwnLabs() throws Exception {
        User facilitator = user(Role.FACILITATOR, null);
        Room theirs = room(facilitator.getId());
        Room other = room();
        String token = token(facilitator);

        String mine = posted("/api/room/" + theirs.getId() + "/announcements",
                Map.of("message", "**Flag format** changed", "severity", "IMPORTANT"), token);
        send(post("/api/room/" + other.getId() + "/announcements"), message("hi"), token).andExpect(status().isForbidden());
        send(post("/api/announcements"), message("hi"), token).andExpect(status().isForbidden());

        String elsewhere = posted("/api/room/" + other.getId() + "/announcements", message("Other lab"), admin());
        String everyone = posted("/api/announcements", message("Site maintenance"), admin());
        call(delete("/api/announcements/" + elsewhere), token).andExpect(status().isForbidden());
        call(delete("/api/announcements/" + everyone), token).andExpect(status().isForbidden());
        call(delete("/api/announcements/" + mine), token).andExpect(status().isOk());

        assertThat(ids("/api/room/" + theirs.getId() + "/announcements", token)).doesNotContain(mine).contains(everyone);
        assertThat(events("ANNOUNCEMENT_POSTED", theirs.getId())).singleElement()
                .satisfies(event -> assertThat(event.getDetail()).isEqualTo("Important: Flag format changed"));
        assertThat(events("ANNOUNCEMENT_DELETED", theirs.getId())).hasSize(1);
    }

    @Test
    void adminsPostToAnyLabAndToEveryone() throws Exception {
        Room room = room();
        String admin = admin();
        posted("/api/room/" + room.getId() + "/announcements", message("Hello lab"), admin);
        String everyone = posted("/api/announcements", message("Hello everyone"), admin);

        assertThat(ids("/api/announcements", admin)).contains(everyone);
        assertThat(events("ANNOUNCEMENT_POSTED", everyone)).hasSize(1);
        call(delete("/api/announcements/" + everyone), admin).andExpect(status().isOk());
        assertThat(ids("/api/announcements", admin)).doesNotContain(everyone);
        call(delete("/api/announcements/" + everyone), admin).andExpect(status().isNotFound());
    }

    @Test
    void aLabListsItsOwnAndSiteWideAnnouncementsOnly() throws Exception {
        User member = user(Role.MEMBER, team());
        Room room = room();
        Room other = room();
        String admin = admin();
        String here = posted("/api/room/" + room.getId() + "/announcements", message("Here"), admin);
        String there = posted("/api/room/" + other.getId() + "/announcements", message("There"), admin);
        String everyone = posted("/api/announcements", message("Everyone"), admin);

        JsonNode list = data(call(get("/api/room/" + room.getId() + "/announcements"), token(member))
                .andExpect(status().isOk()).andReturn());
        List<String> ids = new ArrayList<>();
        list.forEach(item -> ids.add(item.get("id").asText()));
        assertThat(ids).contains(here, everyone).doesNotContain(there);
        // Newest first, with author and lab
        assertThat(ids.indexOf(everyone)).isLessThan(ids.indexOf(here));
        JsonNode first = list.get(ids.indexOf(here));
        assertThat(first.get("authorUsername").asText()).isEqualTo("test_admin");
        assertThat(first.get("roomName").asText()).isEqualTo(room.getName());
        assertThat(first.has("authorId")).isFalse();
    }

    @Test
    void draftLabsKeepTheirAnnouncementsFromPlayers() throws Exception {
        User member = user(Role.MEMBER, team());
        User facilitator = user(Role.FACILITATOR, null);
        Room draft = room(facilitator.getId());
        draft.setPublished(false);
        roomRepository.save(draft);
        posted("/api/room/" + draft.getId() + "/announcements", message("Staff only"), token(facilitator));

        call(get("/api/room/" + draft.getId() + "/announcements"), token(member)).andExpect(status().isNotFound());

        AnnouncementEvent event = announced().getLast();
        assertThat(event.announcement().getRoomId()).isEqualTo(draft.getId());
        assertThat(event.audience().test(member)).isFalse();
        assertThat(event.audience().test(facilitator)).isTrue();
        assertThat(event.audience().test(user(Role.FACILITATOR, null))).isFalse();
    }

    @Test
    void postsAndDeletesGoOutOverTheSocket() throws Exception {
        User member = user(Role.MEMBER, team());
        Room room = room();
        String admin = admin();
        String id = posted("/api/room/" + room.getId() + "/announcements", message("Now live"), admin);

        AnnouncementEvent posted = announced().getLast();
        assertThat(posted.removed()).isFalse();
        assertThat(posted.announcement().getId()).isEqualTo(id);
        assertThat(posted.announcement().getRoomName()).isEqualTo(room.getName());
        assertThat(posted.audience().test(member)).isTrue();

        call(delete("/api/announcements/" + id), admin).andExpect(status().isOk());
        AnnouncementEvent removed = announced().getLast();
        assertThat(removed.removed()).isTrue();
        assertThat(removed.announcement().getId()).isEqualTo(id);
    }

    @Test
    void siteWideAnnouncementsReachEveryonesNotificationsUntilDeleted() throws Exception {
        User member = user(Role.MEMBER, team());
        String admin = admin();
        String id = posted("/api/announcements", Map.of("message", "Lunch in **10 minutes**", "severity", "IMPORTANT"), admin);
        String link = AnnouncementService.notificationLink(id);

        List<Notification> sent = notificationRepository.findAll().stream().filter(n -> link.equals(n.getLink())).toList();
        assertThat(sent).anySatisfy(n -> {
            assertThat(n.getRecipientId()).isEqualTo(member.getId());
            assertThat(n.getTitle()).isEqualTo("Important announcement");
            assertThat(n.getBody()).isEqualTo("Lunch in 10 minutes · from test_admin");
        });
        assertThat(sent).noneSatisfy(n -> assertThat(n.getRecipientId())
                .isEqualTo(userRepository.findByUsername("test_admin").orElseThrow().getId()));

        call(delete("/api/announcements/" + id), admin).andExpect(status().isOk());
        assertThat(notificationRepository.findAll().stream().filter(n -> link.equals(n.getLink()))).isEmpty();
    }

    @Test
    void refusesEmptyAndOverlongMessages() throws Exception {
        Room room = room();
        String admin = admin();
        send(post("/api/room/" + room.getId() + "/announcements"), message("   "), admin).andExpect(status().isBadRequest());
        send(post("/api/announcements"), message("x".repeat(AnnouncementService.MAX_MESSAGE + 1)), admin)
                .andExpect(status().isBadRequest());
        send(post("/api/room/missing/announcements"), message("hi"), admin).andExpect(status().isNotFound());
    }
}
