package com.infernokun.amaterasu.models.entities;

import com.fasterxml.jackson.annotation.JsonFormat;
import com.fasterxml.jackson.annotation.JsonIgnore;
import com.infernokun.amaterasu.models.enums.AnnouncementSeverity;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Id;
import jakarta.persistence.Index;
import jakarta.persistence.Table;
import jakarta.persistence.Transient;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;
import org.hibernate.annotations.UuidGenerator;

import java.time.Instant;

/** A short Markdown message from staff to everyone in one lab, or to everyone signed in when roomId is null. */
@Entity
@Getter
@Setter
@Builder
@NoArgsConstructor
@AllArgsConstructor
@Table(name = "announcement", indexes = {
        @Index(name = "idx_announcement_room", columnList = "roomId,createdAt")
})
public class Announcement {
    @Id
    @UuidGenerator
    private String id;

    /** Null for a site-wide announcement. */
    private String roomId;

    /** The lab's name when read back; not stored. */
    @Transient
    private String roomName;

    @Column(nullable = false, columnDefinition = "TEXT")
    private String message;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 16)
    @Builder.Default
    private AnnouncementSeverity severity = AnnouncementSeverity.INFO;

    @JsonIgnore
    private String authorId;

    private String authorUsername;

    @Column(nullable = false)
    @JsonFormat(shape = JsonFormat.Shape.STRING)
    private Instant createdAt;
}
