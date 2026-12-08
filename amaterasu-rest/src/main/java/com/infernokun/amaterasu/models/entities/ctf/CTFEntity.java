package com.infernokun.amaterasu.models.entities.ctf;

import com.fasterxml.jackson.annotation.JsonFormat;
import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonManagedReference;
import com.fasterxml.jackson.databind.annotation.JsonDeserialize;
import com.fasterxml.jackson.databind.annotation.JsonSerialize;
import com.fasterxml.jackson.datatype.jsr310.deser.LocalDateTimeDeserializer;
import com.fasterxml.jackson.datatype.jsr310.ser.LocalDateTimeSerializer;
import com.infernokun.amaterasu.models.entities.StoredObject;
import com.infernokun.amaterasu.models.enums.CTFType;
import com.infernokun.amaterasu.models.enums.DifficultyLevel;
import jakarta.persistence.*;
import jakarta.validation.constraints.Min;
import lombok.*;

import java.time.LocalDateTime;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;

@Entity
@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
@Table(name = "ctf_entity")
public class CTFEntity extends StoredObject {
    @Column(columnDefinition = "TEXT")
    private String question;
    @Min(1)
    private Integer maxAttempts;
    @ManyToOne
    @JoinColumn(name = "room_id")
    private Room room;
    @Column(columnDefinition = "TEXT")
    private String description;
    @OneToMany(mappedBy = "ctfEntity", cascade = CascadeType.ALL, fetch = FetchType.EAGER)
    @JsonManagedReference
    private List<Hint> hints = new ArrayList<>();
    @OneToMany(mappedBy = "ctfEntity", cascade = CascadeType.ALL, orphanRemoval = true, fetch = FetchType.EAGER)
    @JsonManagedReference
    private List<Flag> flags = new ArrayList<>();
    private String category;
    @Enumerated(EnumType.STRING)
    private DifficultyLevel difficultyLevel;
    @Enumerated(EnumType.STRING)
    private CTFType ctfType;
    /** CODE: the language players write in; only python for now. */
    private String language;
    /** CODE: what the editor starts with. */
    @Column(columnDefinition = "TEXT")
    private String starterCode;
    /** CODE and CHECK: the id the lab's runner checks with (amaterasu-check <checkId>). */
    private String checkId;
    @Min(0)
    private Integer points;
    private String author;
    private List<String> tags = new ArrayList<>();
    private Boolean visible;
    private Boolean isActive = true;
    private Integer solveCount = 0;
    private Integer attemptCount = 0;
    @JsonFormat(shape = JsonFormat.Shape.STRING, pattern = "yyyy-MM-dd HH:mm:ss")
    @JsonDeserialize(using = LocalDateTimeDeserializer.class)
    @JsonSerialize(using = LocalDateTimeSerializer.class)
    private LocalDateTime releaseDate = LocalDateTime.now();
    @JsonFormat(shape = JsonFormat.Shape.STRING, pattern = "yyyy-MM-dd HH:mm:ss")
    @JsonDeserialize(using = LocalDateTimeDeserializer.class)
    @JsonSerialize(using = LocalDateTimeSerializer.class)
    private LocalDateTime expirationDate;
    private List<String> attachments = new ArrayList<>();
    @Column(columnDefinition = "TEXT")
    private String solutionExplanation;
    private List<String> relatedChallengeIds = new ArrayList<>();
    /** The lab players use for this challenge, if any. */
    private String labId;
    /** Position in the room; rooms list their challenges in this order. */
    private Integer sortOrder;

    /** Whether the lab's runner judges answers instead of flags. */
    @JsonIgnore
    public boolean runsInLab() {
        return ctfType != null && ctfType.runsInLab();
    }

    // Stored at the API's precision; the database rounds sub-second values, which made a release
    // saved with nanoseconds compare later than the same instant in a query
    @PrePersist
    @PreUpdate
    void storeDatesToTheSecond() {
        if (releaseDate != null) {
            releaseDate = releaseDate.truncatedTo(ChronoUnit.SECONDS);
        }
        if (expirationDate != null) {
            expirationDate = expirationDate.truncatedTo(ChronoUnit.SECONDS);
        }
    }
}
