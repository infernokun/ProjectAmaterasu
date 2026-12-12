package com.infernokun.amaterasu.services.entity.lab;

import com.infernokun.amaterasu.components.CurrentUser;
import com.infernokun.amaterasu.components.TeamResolver;
import com.infernokun.amaterasu.models.LabActionResult;
import com.infernokun.amaterasu.models.entities.ctf.Room;
import com.infernokun.amaterasu.models.entities.lab.Lab;
import com.infernokun.amaterasu.models.entities.lab.LabTracker;
import com.infernokun.amaterasu.models.enums.EnvironmentMode;
import com.infernokun.amaterasu.models.enums.LabRunState;
import com.infernokun.amaterasu.models.enums.LabType;
import com.infernokun.amaterasu.repositories.TeamRepository;
import com.infernokun.amaterasu.repositories.UserRepository;
import com.infernokun.amaterasu.repositories.ctf.RoomRepository;
import com.infernokun.amaterasu.services.entity.lab.PlayerCopyLine.Owner;
import com.infernokun.amaterasu.services.entity.lab.PlayerCopyLine.Outcome;
import com.infernokun.amaterasu.services.entity.lab.PlayerCopyLine.Ticket;
import com.infernokun.amaterasu.services.notification.NotificationService;
import com.infernokun.amaterasu.websocket.RoomActivityEvent;
import org.junit.jupiter.api.Test;
import org.springframework.context.ApplicationEventPublisher;

import java.util.List;
import java.util.Optional;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class PlayerCopyStarterTest {
    @Test
    void aCopyAdmittedFromTheLineTellsTheLabsPagesAtOnce() {
        Lab box = Lab.builder().name("Box").labType(LabType.VIRTUAL_MACHINE).published(true).build();
        box.setId("env");
        Room room = Room.builder().name("Lab").environment(box).environmentMode(EnvironmentMode.PER_PLAYER)
                .labState(LabRunState.RUNNING).build();
        room.setId("room");
        RoomRepository rooms = mock(RoomRepository.class);
        when(rooms.findAll()).thenReturn(List.of(room));
        when(rooms.findById("room")).thenReturn(Optional.of(room));
        PlayerCopyLine line = mock(PlayerCopyLine.class);
        LabTracker tracker = LabTracker.builder().labStarted(box).build();
        tracker.setId("t1");
        when(line.waiting(room)).thenReturn(true, false);
        when(line.admitNext(eq(room), any(), any())).thenReturn(new PlayerCopyLine.Admitted(
                new Ticket(Outcome.ADMITTED, tracker, 0, 2, 1), Owner.player("ana"), "ana"));
        LabEnvironmentService environments = mock(LabEnvironmentService.class);
        when(environments.startFromLine(eq(room), any(), any())).thenReturn(new LabActionResult(true, tracker, "up"));
        ApplicationEventPublisher events = mock(ApplicationEventPublisher.class);
        PlayerCopyStarter starter = new PlayerCopyStarter(rooms, mock(UserRepository.class), mock(TeamRepository.class),
                mock(TeamResolver.class), mock(CurrentUser.class), line, environments,
                mock(EnvironmentAvailabilityService.class), mock(NotificationService.class), new CopyLaunches(false),
                events, false);

        starter.drain("env");

        verify(events).publishEvent(new RoomActivityEvent("room"));
        verify(environments).startFromLine(eq(room), any(), any());
    }
}
