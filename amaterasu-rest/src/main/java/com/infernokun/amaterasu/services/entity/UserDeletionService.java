package com.infernokun.amaterasu.services.entity;

import com.infernokun.amaterasu.exceptions.ResourceNotFoundException;
import com.infernokun.amaterasu.models.entities.User;
import com.infernokun.amaterasu.models.entities.ctf.Room;
import com.infernokun.amaterasu.models.entities.ctf.RoomUser;
import com.infernokun.amaterasu.repositories.RefreshTokenRepository;
import com.infernokun.amaterasu.repositories.UserRepository;
import com.infernokun.amaterasu.repositories.ctf.CTFAnswerRepository;
import com.infernokun.amaterasu.repositories.ctf.CodeDraftRepository;
import com.infernokun.amaterasu.repositories.ctf.LabTeamMemberRepository;
import com.infernokun.amaterasu.repositories.ctf.RoomRepository;
import com.infernokun.amaterasu.repositories.ctf.RoomUserRepository;
import com.infernokun.amaterasu.repositories.lab.PlayerCopyWaitRepository;
import com.infernokun.amaterasu.services.accounts.PlayerAccessChangedEvent;
import com.infernokun.amaterasu.services.entity.lab.LabEnvironmentService;
import com.infernokun.amaterasu.websocket.RoomActivityEvent;
import lombok.RequiredArgsConstructor;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;

/**
 * Deletes an account and everything that is only about it: sessions, lab seats with their answers and hints, code
 * drafts, team memberships and places in copy lines. Labs it created pass to whoever deletes it. Its logins on copies
 * are removed and its own copies released once the deletion commits. The audit trail stays.
 */
@Service
@RequiredArgsConstructor
public class UserDeletionService {
    private final UserRepository userRepository;
    private final RefreshTokenRepository refreshTokenRepository;
    private final RoomUserRepository roomUserRepository;
    private final CTFAnswerRepository answerRepository;
    private final CodeDraftRepository codeDraftRepository;
    private final LabTeamMemberRepository labTeamMemberRepository;
    private final PlayerCopyWaitRepository waitRepository;
    private final RoomRepository roomRepository;
    private final AuditService auditService;
    private final ApplicationEventPublisher events;

    @Transactional
    public User delete(String id, String actorId) {
        User user = userRepository.findById(id).orElseThrow(() -> new ResourceNotFoundException("User not found"));
        if (id.equals(actorId)) {
            throw new IllegalArgumentException("You can't delete your own account");
        }
        List<Room> created = roomRepository.findByCreatorId(id);
        if (!created.isEmpty()) {
            User actor = userRepository.findById(actorId)
                    .orElseThrow(() -> new IllegalStateException(user.getUsername() + " created labs and nobody can take them over"));
            created.forEach(room -> room.setCreator(actor));
            roomRepository.saveAll(created);
        }
        List<RoomUser> seats = roomUserRepository.findAllByUserId(id);
        List<String> roomIds = seats.stream().map(seat -> seat.getRoom().getId()).distinct().toList();
        seats.forEach(seat -> answerRepository.deleteAll(answerRepository.findByRoomUserId(seat.getId())));
        roomUserRepository.deleteAll(seats);
        codeDraftRepository.deleteByUserId(id);
        waitRepository.forget(id, LabEnvironmentService.PLAYER + id);
        labTeamMemberRepository.deleteAll(labTeamMemberRepository.findByUserId(id));
        refreshTokenRepository.deleteAll(refreshTokenRepository.findAllByUserId(id));
        userRepository.delete(user);
        auditService.record("USER_DELETED", "USER", id, user.getUsername(), null,
                "Deleted with " + seats.size() + (seats.size() == 1 ? " lab seat" : " lab seats")
                        + (created.isEmpty() ? "" : "; " + created.size() + " created labs passed on"));
        events.publishEvent(PlayerAccessChangedEvent.of(id));
        roomIds.forEach(roomId -> events.publishEvent(new RoomActivityEvent(roomId)));
        return user;
    }
}
