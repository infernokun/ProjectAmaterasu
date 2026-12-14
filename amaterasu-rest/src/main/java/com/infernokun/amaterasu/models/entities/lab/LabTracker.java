package com.infernokun.amaterasu.models.entities.lab;

import com.fasterxml.jackson.annotation.JsonFormat;
import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.infernokun.amaterasu.models.DockerBastion;
import com.infernokun.amaterasu.models.DockerServiceInfo;
import com.infernokun.amaterasu.models.LabSegment;
import com.infernokun.amaterasu.models.entities.StoredObject;
import com.infernokun.amaterasu.models.entities.Team;
import com.infernokun.amaterasu.models.proxmox.ProxmoxVM;
import com.infernokun.amaterasu.models.enums.LabStatus;
import com.infernokun.amaterasu.models.helper.DockerBastionConverter;
import com.infernokun.amaterasu.models.helper.DockerServiceInfoConverter;
import com.infernokun.amaterasu.models.helper.LabSegmentListConverter;
import com.infernokun.amaterasu.models.helper.ProxmoxVMListConverter;
import com.infernokun.amaterasu.models.helper.StringListConverter;
import com.infernokun.amaterasu.utils.PlayerLogins;
import jakarta.persistence.*;
import lombok.*;
import java.time.Instant;
import java.util.List;
import java.util.ArrayList;

@Entity
@Getter
@Setter
@Builder
@NoArgsConstructor
@AllArgsConstructor
@Table(name = "lab_tracker")
public class LabTracker extends StoredObject {
    @ManyToOne
    @JoinColumn(name = "lab_id")
    private Lab labStarted;
    @Enumerated(EnumType.STRING)
    private LabStatus labStatus;
    @ManyToOne
    @JoinColumn(name = "team_id")
    private Team labOwner;
    @Convert(converter = DockerServiceInfoConverter.class)
    @Column(columnDefinition = "TEXT")
    @Builder.Default
    private List<DockerServiceInfo> services = new ArrayList<>();
    /** A Docker copy's bastion as the agent published it; null without one. */
    @Convert(converter = DockerBastionConverter.class)
    @Column(columnDefinition = "TEXT")
    private DockerBastion dockerBastion;
    @Column(columnDefinition = "TEXT")
    @Convert(converter = ProxmoxVMListConverter.class)
    @Builder.Default
    private List<ProxmoxVM> vms = new ArrayList<>();
    @Column(columnDefinition = "TEXT")
    @Convert(converter = StringListConverter.class)
    @Builder.Default
    private List<String> bridges = new ArrayList<>();
    @ManyToOne
    @JoinColumn(name = "remote_server_id")
    private RemoteServer remoteServer;
    /** A mixed copy's Docker host; remoteServer is its Proxmox node. */
    @ManyToOne
    @JoinColumn(name = "peer_server_id")
    private RemoteServer peerServer;
    /** A mixed copy's networks shared between its VMs and containers. */
    @Column(columnDefinition = "TEXT")
    @Convert(converter = LabSegmentListConverter.class)
    @Builder.Default
    private List<LabSegment> segments = new ArrayList<>();
    /** The copy's login password (VMs, or a Docker bastion), AES encrypted. Only GET /api/lab-tracker/{id}/access reveals it. */
    @JsonIgnore
    @Column(columnDefinition = "TEXT")
    private String accessPassword;
    /** The lab (room) a shared copy runs for; null for a team's or the solo copy. */
    private String roomId;
    /** The one copy of a per-team environment that players without a team share. */
    private Boolean solo;
    /** The player who owns a per-player copy; null for every other copy. */
    private String ownerUserId;
    /** A test copy: the lab (room) an author tries it for. Players never see or count it. */
    private String testRoomId;
    /** A test copy: the author it belongs to. */
    private String testerUserId;
    /** When a running copy pauses on its own, from its lab's copyLifetimeMinutes; null without a limit. */
    @JsonFormat(shape = JsonFormat.Shape.STRING)
    private Instant expiresAt;
    /** The last start, answer or console traffic in this copy, written at most once a minute. */
    @JsonFormat(shape = JsonFormat.Shape.STRING)
    private Instant lastActivityAt;
    /** Extends used since the copy last started fresh. */
    private Integer extensionsUsed;
    /** Why the copy was paused automatically, such as "Paused after 1 h"; cleared on the next start. */
    private String autoPauseReason;
    /**
     * Counts fresh deployments of the copy's containers and VMs: it goes up when they are created anew (first start,
     * a start after a stop, a rebuild, a move), not when a paused copy resumes. Player logins made on an older
     * generation are gone and are made again.
     */
    @JsonIgnore
    private Integer generation;
    /** The account services' container ids when last seen, which tells a fresh deployment from a resume. */
    @JsonIgnore
    private String containersMark;
    /** Set while a start or resume is under way on remoteServer; one left set at boot was cut off by a restart. */
    @JsonIgnore
    private Instant startingSince;
    /** A start, pause or stop in progress, from LabActionGuard. Never stored. */
    @Transient
    private String pendingAction;

    @JsonIgnore
    public int currentGeneration() {
        return generation != null ? generation : 0;
    }

    /** Records the account services' containers; new ones start a new generation. */
    public void noteContainers(String mark) {
        if (mark != null && !mark.equals(containersMark)) {
            containersMark = mark;
            generation = currentGeneration() + 1;
        }
    }

    /** The copy's VMs were cloned anew (Proxmox reuses VMIDs, so they are no mark). */
    public void newDeployment() {
        generation = currentGeneration() + 1;
    }

    /** Minutes idle before the copy pauses itself: its lab's, the per-player default, or null for never. */
    @JsonProperty(value = "idlePauseMinutes", access = JsonProperty.Access.READ_ONLY)
    public Integer idlePauseMinutes() {
        return com.infernokun.amaterasu.services.entity.lab.CopyLifetimes.idleMinutes(this);
    }

    /** Whether players log in with their own account on this copy (staff keep the shared login). */
    @JsonProperty(value = "playerLogins", access = JsonProperty.Access.READ_ONLY)
    public boolean playerLogins() {
        return PlayerLogins.on(this);
    }

    /** Whether a team's members share one managed login on this copy (staff keep the shared login). */
    @JsonProperty(value = "teamLogin", access = JsonProperty.Access.READ_ONLY)
    public boolean teamLogin() {
        return PlayerLogins.team(this);
    }

    /** An author's private copy for trying a lab, set apart from every player's. */
    @JsonIgnore
    public boolean isTestCopy() {
        return testerUserId != null;
    }

    @JsonIgnore
    public boolean isShared() {
        return roomId != null;
    }

    @JsonIgnore
    public boolean isPlayerCopy() {
        return !isShared() && ownerUserId != null;
    }

    /** A team's own copy, shared by its members. */
    @JsonIgnore
    public boolean isTeamCopy() {
        return !isShared() && !isSolo() && ownerUserId == null && labOwner != null;
    }

    @JsonIgnore
    public boolean isSolo() {
        return !isShared() && Boolean.TRUE.equals(solo);
    }
}
