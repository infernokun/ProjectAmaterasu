package com.infernokun.amaterasu.websocket;

import com.infernokun.amaterasu.models.entities.Announcement;
import com.infernokun.amaterasu.models.entities.User;

import java.util.function.Predicate;

/** An announcement was posted or deleted; {@code audience} is who can see its lab (everyone for site-wide ones). */
public record AnnouncementEvent(Announcement announcement, boolean removed, Predicate<User> audience) {
}
