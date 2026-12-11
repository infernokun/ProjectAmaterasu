package com.infernokun.amaterasu.services.entity.lab;

import com.infernokun.amaterasu.models.entities.lab.LabTracker;
import com.infernokun.amaterasu.repositories.UserRepository;
import com.infernokun.amaterasu.repositories.ctf.RoomRepository;
import com.infernokun.amaterasu.repositories.lab.LabTrackerRepository;
import com.infernokun.amaterasu.services.entity.SideWrites;
import com.infernokun.amaterasu.websocket.AnswerSubmittedEvent;
import com.infernokun.amaterasu.websocket.LabTrackerChangedEvent;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * When someone last worked in a copy: answers in its lab by its players, and console or terminal traffic. Kept in
 * memory as it happens and written to the copy at most once a minute, each write in its own transaction so it
 * never fails or rolls back what caused it.
 */
@Service
public class CopyActivityService {
    private static final Logger LOGGER = LoggerFactory.getLogger(CopyActivityService.class);
    static final Duration WRITE_EVERY = Duration.ofMinutes(1);

    private final LabTrackerRepository labTrackerRepository;
    private final RoomRepository roomRepository;
    private final UserRepository userRepository;
    private final LabEnvironmentService labEnvironmentService;
    private final ApplicationEventPublisher events;
    private final TransactionTemplate ownTransaction;
    private final SideWrites sideWrites;
    private final Clock clock;
    private final Map<String, Instant> seen = new ConcurrentHashMap<>();
    private final Map<String, Instant> written = new ConcurrentHashMap<>();

    @Autowired
    public CopyActivityService(LabTrackerRepository labTrackerRepository, RoomRepository roomRepository,
                               UserRepository userRepository, LabEnvironmentService labEnvironmentService,
                               ApplicationEventPublisher events, PlatformTransactionManager transactionManager,
                               SideWrites sideWrites) {
        this(labTrackerRepository, roomRepository, userRepository, labEnvironmentService, events,
                requiresNew(transactionManager), sideWrites, Clock.systemUTC());
    }

    CopyActivityService(LabTrackerRepository labTrackerRepository, RoomRepository roomRepository,
                        UserRepository userRepository, LabEnvironmentService labEnvironmentService,
                        ApplicationEventPublisher events, TransactionTemplate ownTransaction, SideWrites sideWrites,
                        Clock clock) {
        this.labTrackerRepository = labTrackerRepository;
        this.roomRepository = roomRepository;
        this.userRepository = userRepository;
        this.labEnvironmentService = labEnvironmentService;
        this.events = events;
        this.ownTransaction = ownTransaction;
        this.sideWrites = sideWrites;
        this.clock = clock;
    }

    private static TransactionTemplate requiresNew(PlatformTransactionManager transactionManager) {
        TransactionTemplate template = new TransactionTemplate(transactionManager);
        template.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        return template;
    }

    /** Someone worked in the copy just now. Cheap enough to call on every keystroke. */
    public void touch(String trackerId) {
        if (trackerId == null) {
            return;
        }
        Instant now = clock.instant();
        seen.merge(trackerId, now, (a, b) -> a.isAfter(b) ? a : b);
        Instant last = written.get(trackerId);
        if (last != null && now.isBefore(last.plus(WRITE_EVERY))) {
            return;
        }
        boolean mine = last == null ? written.putIfAbsent(trackerId, now) == null : written.replace(trackerId, last, now);
        if (!mine) {
            return;
        }
        try {
            LabTracker touched = ownTransaction.execute(status -> labTrackerRepository.touchActivity(trackerId, now) > 0
                    ? labTrackerRepository.findById(trackerId).orElse(null) : null);
            // Viewers count down to an idle pause, so they need the new time
            if (touched != null && touched.getLabStarted() != null && CopyLifetimes.idleMinutes(touched) != null) {
                events.publishEvent(LabTrackerChangedEvent.updated(touched));
            }
        } catch (RuntimeException e) {
            LOGGER.debug("Could not record activity in lab tracker {}: {}", trackerId, e.getMessage());
        }
    }

    /** The latest of the stored activity and what this instance saw since. */
    public Instant lastActivity(LabTracker tracker) {
        Instant stored = tracker.getLastActivityAt();
        Instant recent = tracker.getId() == null ? null : seen.get(tracker.getId());
        if (stored == null || recent != null && recent.isAfter(stored)) {
            return recent;
        }
        return stored;
    }

    /**
     * An answer counts for the copy the player works in for that lab. Looked up off the request thread, so
     * answering needs one connection only.
     */
    @EventListener
    public void onAnswer(AnswerSubmittedEvent event) {
        sideWrites.submit("record activity for an answer in " + event.roomId(), () -> {
            try {
                String trackerId = ownTransaction.execute(status -> roomRepository.findById(event.roomId())
                        .flatMap(room -> userRepository.findById(event.userId())
                                .flatMap(user -> labEnvironmentService.copyFor(room, user)))
                        .map(LabTracker::getId)
                        .orElse(null));
                touch(trackerId);
            } catch (RuntimeException e) {
                LOGGER.debug("Could not find the copy for an answer in {}: {}", event.roomId(), e.getMessage());
            }
        });
    }
}
