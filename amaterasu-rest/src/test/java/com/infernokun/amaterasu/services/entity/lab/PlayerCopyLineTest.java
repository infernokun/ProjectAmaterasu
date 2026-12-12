package com.infernokun.amaterasu.services.entity.lab;

import com.infernokun.amaterasu.components.LabActionGuard;
import com.infernokun.amaterasu.models.entities.ctf.Room;
import com.infernokun.amaterasu.models.entities.lab.Lab;
import com.infernokun.amaterasu.models.entities.lab.LabTracker;
import com.infernokun.amaterasu.models.entities.lab.PlayerCopyWait;
import com.infernokun.amaterasu.models.entities.lab.RemoteServer;
import com.infernokun.amaterasu.models.entities.lab.RemoteServerStats;
import com.infernokun.amaterasu.models.enums.EnvironmentMode;
import com.infernokun.amaterasu.models.enums.LabStatus;
import com.infernokun.amaterasu.models.enums.LabType;
import com.infernokun.amaterasu.models.enums.ServerType;
import com.infernokun.amaterasu.repositories.lab.PlayerCopyWaitRepository;
import com.infernokun.amaterasu.services.entity.lab.EnvironmentAvailabilityService.Placement;
import com.infernokun.amaterasu.services.entity.lab.PlayerCopyLine.Outcome;
import com.infernokun.amaterasu.services.entity.lab.PlayerCopyLine.Owner;
import com.infernokun.amaterasu.services.entity.lab.PlayerCopyLine.Ticket;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** Slots, room and the waiting line: who starts, who waits, and what a failure gives back. */
class PlayerCopyLineTest {
    private final PlayerCopyWaitRepository waits = mock(PlayerCopyWaitRepository.class);
    private final LabTrackerService trackers = mock(LabTrackerService.class);
    private final EnvironmentAvailabilityService availability = mock(EnvironmentAvailabilityService.class);
    private final PlayerCopyLine line = new PlayerCopyLine(waits, trackers, new LabActionGuard(), availability);
    private final List<PlayerCopyWait> queue = new ArrayList<>();
    private final List<LabTracker> owned = new ArrayList<>();
    private Room room;
    private Lab box;
    private RemoteServer node;
    private int made;

    @BeforeEach
    void setUp() {
        box = Lab.builder().name("Box").labType(LabType.VIRTUAL_MACHINE).build();
        box.setId("env");
        room = Room.builder().name("Lab").environment(box).environmentMode(EnvironmentMode.PER_PLAYER).maxPlayerCopies(2).build();
        room.setId("room");
        node = RemoteServer.builder().name("pve").serverType(ServerType.PROXMOX)
                .remoteServerStats(RemoteServerStats.builder().status(LabStatus.ACTIVE).build()).build();
        node.setId("node");
        when(waits.findByRoomIdOrderByJoinedAtAscIdAsc("room")).thenAnswer(call -> List.copyOf(queue));
        when(waits.existsByRoomId("room")).thenAnswer(call -> !queue.isEmpty());
        when(waits.save(any())).thenAnswer(call -> {
            queue.add(call.getArgument(0));
            return call.getArgument(0);
        });
        when(waits.leaveTarget(eq("room"), anyString())).thenAnswer(call -> {
            String target = call.getArgument(1);
            int before = queue.size();
            queue.removeIf(wait -> target.equals(wait.getTarget()));
            return before - queue.size();
        });
        when(trackers.findOwnedCopies(box)).thenAnswer(call -> List.copyOf(owned));
        when(trackers.findPlayerCopy(eq(box), anyString())).thenAnswer(call -> owned.stream()
                .filter(tracker -> call.getArgument(1).equals(tracker.getOwnerUserId())).findFirst());
        when(trackers.createLabTracker(any())).thenAnswer(call -> {
            LabTracker tracker = call.getArgument(0);
            tracker.setId("t" + (++made));
            owned.add(tracker);
            return tracker;
        });
        when(availability.admit(box)).thenReturn(new Placement(node, null, null));
    }

    private LabTracker copy(String userId, LabStatus status) {
        LabTracker tracker = LabTracker.builder().labStarted(box).ownerUserId(userId).labStatus(status).remoteServer(node).build();
        tracker.setId("copy-" + userId);
        owned.add(tracker);
        return tracker;
    }

    @Test
    void anArrivalWithNoRoomWaitsInLineAndSaysWhy() {
        Placement full = Placement.refused("No Proxmox node has room for Box");
        when(availability.admit(box)).thenReturn(full);

        Ticket ticket = line.admit(room, Owner.player("ana"), "ana", true);

        assertThat(ticket.outcome()).isEqualTo(Outcome.WAITING);
        assertThat(ticket.noRoom()).isTrue();
        assertThat(ticket.placement().problem()).contains("has room");
        assertThat(ticket.position()).isEqualTo(1);
        assertThat(queue).extracting(PlayerCopyWait::getTarget).containsExactly("player:ana");
        assertThat(line.running(box)).isZero();
    }

    @Test
    void anArrivalWithRoomHoldsItsMemoryAndTakesTheSlot() {
        Ticket ticket = line.admit(room, Owner.player("ana"), "ana", true);

        assertThat(ticket.outcome()).isEqualTo(Outcome.ADMITTED);
        assertThat(ticket.placement().server()).isSameAs(node);
        assertThat(line.running(box)).isEqualTo(1);
        assertThat(line.starting(ticket.tracker().getId())).isTrue();
    }

    @Test
    void aPausedCopyResumesOnlyWithRoomOnItsOwnServer() {
        LabTracker paused = copy("ana", LabStatus.PAUSED);
        when(availability.admitOn(box, node, paused)).thenReturn(Placement.refused("pve does not have room"));

        Ticket ticket = line.admit(room, Owner.player("ana"), "ana", true);

        assertThat(ticket.outcome()).isEqualTo(Outcome.WAITING);
        assertThat(ticket.noRoom()).isTrue();
        verify(availability, never()).reserve(eq(box), any());
    }

    @Test
    void aPlaceInLineStaysUntilTheStartBegins() {
        queue.add(PlayerCopyWait.builder().roomId("room").userId("ana").target("player:ana").joinedAt(Instant.now()).build());

        PlayerCopyLine.Admitted admitted = line.admitNext(room, wait -> true, wait -> Owner.player(wait.getUserId()));

        assertThat(admitted).isNotNull();
        assertThat(queue).hasSize(1);
        // Shown as starting, not as waiting
        assertThat(line.line(room)).isEmpty();
        assertThat(line.admitNext(room, wait -> true, wait -> Owner.player(wait.getUserId()))).isNull();

        line.startBegins(room, "player:ana", null);
        assertThat(queue).isEmpty();
    }

    @Test
    void theLineWaitsWhileNoServerHasRoom() {
        when(availability.admit(box)).thenReturn(Placement.refused("no room"));
        queue.add(PlayerCopyWait.builder().roomId("room").userId("ana").target("player:ana").joinedAt(Instant.now()).build());
        queue.add(PlayerCopyWait.builder().roomId("room").userId("bo").target("player:bo").joinedAt(Instant.now()).build());

        assertThat(line.admitNext(room, wait -> true, wait -> Owner.player(wait.getUserId()))).isNull();
        assertThat(queue).hasSize(2);
        assertThat(line.running(box)).isZero();
    }

    @Test
    void aFailureRightAfterTheSlotWasTakenGivesItAndTheMemoryBack() {
        when(waits.leaveTarget(eq("room"), anyString())).thenThrow(new IllegalStateException("no connection"));

        assertThatThrownBy(() -> line.admit(room, Owner.player("ana"), "ana", true)).hasMessage("no connection");

        assertThat(line.running(box)).isZero();
        assertThat(line.starting("t1")).isFalse();
        verify(availability).release(any(), eq(false), any());
    }

    @Test
    void copiesTheLabPausedKeepTheirSlotsForAWhileAfterResume() {
        LabTracker ana = copy("ana", LabStatus.PAUSED);
        LabTracker bo = copy("bo", LabStatus.PAUSED);
        when(availability.admitOn(eq(box), eq(node), any())).thenReturn(new Placement(node, null, null));
        line.claim(room, List.of(ana, bo));
        line.resumed(room, Instant.now().plusSeconds(600));

        // Both slots are kept: a newcomer waits, a returning player gets straight back in
        assertThat(line.running(box)).isEqualTo(2);
        assertThat(line.admit(room, Owner.player("cy"), "cy", true).outcome()).isEqualTo(Outcome.WAITING);
        assertThat(line.admit(room, Owner.player("ana"), "ana", true).outcome()).isEqualTo(Outcome.ADMITTED);

        line.dropClaims(room);
        line.release(ana.getId());
        assertThat(line.running(box)).isZero();
    }

    @Test
    void aReturningPlayersClaimedCopyComesOutOfLineEvenAtTheLimit() {
        LabTracker ana = copy("ana", LabStatus.PAUSED);
        copy("bo", LabStatus.ACTIVE);
        line.claim(room, List.of(ana));
        line.resumed(room, Instant.now().plusSeconds(600));
        // Its own server had no room when ana came back, so ana waits in line
        when(availability.admitOn(eq(box), eq(node), any())).thenReturn(Placement.refused("pve does not have room"));
        assertThat(line.admit(room, Owner.player("ana"), "ana", true).outcome()).isEqualTo(Outcome.WAITING);
        assertThat(line.running(box)).isEqualTo(2);

        // Room frees up: the lab is at its limit, but the slot counted is ana's own
        when(availability.admitOn(eq(box), eq(node), any())).thenReturn(new Placement(node, null, null));
        PlayerCopyLine.Admitted next = line.admitNext(room, wait -> true, wait -> Owner.player(wait.getUserId()));
        assertThat(next).isNotNull();
        assertThat(next.ticket().tracker()).isSameAs(ana);
    }

    @Test
    void claimsBelongToTheLabThatPausedThem() {
        LabTracker ana = copy("ana", LabStatus.PAUSED);
        Room other = Room.builder().name("Other").environment(box).environmentMode(EnvironmentMode.PER_PLAYER).build();
        other.setId("other");
        line.claim(room, List.of(ana));
        line.resumed(other, Instant.now().minusSeconds(1));
        line.dropClaims(other);
        assertThat(line.running(box)).isEqualTo(1);

        // A second pause keeps the claim of a copy still paused from the first
        line.resumed(room, Instant.now().plusMillis(200));
        line.claim(room, List.of());
        line.resumed(room, Instant.now().plusSeconds(600));
        try {
            Thread.sleep(300);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        assertThat(line.running(box)).isEqualTo(1);
    }

    @Test
    void aReservationGoesBackWhenTheCopyCannotBeMade() {
        Placement held = new Placement(node, null, null);
        when(availability.admit(box)).thenReturn(held);
        org.mockito.Mockito.doThrow(new IllegalStateException("database down")).when(trackers).createLabTracker(any());

        org.assertj.core.api.Assertions.assertThatThrownBy(() -> line.admit(room, Owner.player("ana"), "ana", true))
                .hasMessageContaining("database down");
        verify(availability).release(held, false, null);
    }

    @Test
    void claimsEndWhenTheGraceRunsOut() {
        LabTracker ana = copy("ana", LabStatus.PAUSED);
        line.claim(room, List.of(ana));
        line.resumed(room, Instant.now().minusSeconds(1));

        assertThat(line.running(box)).isZero();
        assertThat(Optional.of(line.admit(room, Owner.player("cy"), "cy", true).outcome())).contains(Outcome.ADMITTED);
    }
}
