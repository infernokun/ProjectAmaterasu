package com.infernokun.amaterasu.services.sessions;

import com.infernokun.amaterasu.models.entities.lab.LabTracker;
import com.infernokun.amaterasu.models.entities.lab.RemoteServer;
import com.infernokun.amaterasu.models.enums.LabType;
import com.infernokun.amaterasu.services.alt.DockerHosts;
import com.infernokun.amaterasu.services.entity.lab.LabTrackerService;
import lombok.RequiredArgsConstructor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.util.OptionalInt;

/** SSH sessions in a Docker copy's bastion and accounts containers, counted by the agent (API.md, Sessions). */
@Component
@RequiredArgsConstructor
public class DockerCopySessions implements CopySessions {
    private static final Logger LOGGER = LoggerFactory.getLogger(DockerCopySessions.class);
    private final DockerHosts dockerHosts;

    @Override
    public boolean supports(LabTracker tracker) {
        LabType type = tracker.getLabStarted() != null ? tracker.getLabStarted().getLabType() : null;
        return (type == LabType.DOCKER_COMPOSE || type == LabType.MIXED)
                && RemoteServer.usesAgent(LabTrackerService.dockerServerFor(tracker, null));
    }

    @Override
    public OptionalInt open(LabTracker tracker) {
        RemoteServer server = LabTrackerService.dockerServerFor(tracker, null);
        try {
            return OptionalInt.of(dockerHosts.agent().sessions(tracker, server));
        } catch (RuntimeException e) {
            // An older agent without the endpoint, or a host that did not answer: idle as before
            LOGGER.debug("Could not read SSH sessions of {}: {}", tracker.getId(), e.getMessage());
            return OptionalInt.empty();
        }
    }
}
