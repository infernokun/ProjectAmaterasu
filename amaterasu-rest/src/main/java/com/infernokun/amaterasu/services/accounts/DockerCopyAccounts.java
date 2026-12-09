package com.infernokun.amaterasu.services.accounts;

import com.infernokun.amaterasu.models.entities.lab.LabTracker;
import com.infernokun.amaterasu.models.entities.lab.RemoteServer;
import com.infernokun.amaterasu.services.alt.AgentDockerClient;
import com.infernokun.amaterasu.services.alt.DockerHosts;
import com.infernokun.amaterasu.services.entity.lab.CopyLifetimes;
import com.infernokun.amaterasu.services.entity.lab.LabTrackerService;
import com.infernokun.amaterasu.utils.PlayerLogins;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Locale;

/** Player logins in a copy's containers labelled amaterasu.accounts, through the Docker agent. */
@Component
@RequiredArgsConstructor
public class DockerCopyAccounts implements CopyAccounts {
    private final DockerHosts dockerHosts;

    @Override
    public boolean supports(LabTracker tracker) {
        return PlayerLogins.docker(tracker);
    }

    @Override
    public boolean running(LabTracker tracker) {
        return CopyLifetimes.running(tracker);
    }

    @Override
    public void apply(LabTracker tracker, Action action, String username, String password, String group) {
        RemoteServer server = LabTrackerService.dockerServerFor(tracker, null);
        if (!RemoteServer.usesAgent(server)) {
            throw new Failed("The copy's containers are not on a server with the Amaterasu agent");
        }
        String verb = action.name().toLowerCase(Locale.ROOT);
        List<AgentDockerClient.AccountResult> results;
        try {
            results = dockerHosts.agent().accounts(tracker, server, verb, username,
                    action == Action.ADD ? password : null, action == Action.ADD ? group : null);
        } catch (AgentDockerClient.AgentException e) {
            throw new Failed("not_found".equals(e.code())
                    ? "The lab's login hosts are not running. Try again once the lab is up."
                    : "The lab server could not " + verb + " the login: " + e.full());
        }
        List<String> failed = results.stream().filter(result -> !result.ok())
                .map(result -> result.service() + " (" + lastLine(result.output()) + ")").toList();
        if (!failed.isEmpty()) {
            throw new Failed("Could not " + verb + " " + username + " on " + String.join(", ", failed));
        }
    }

    private static String lastLine(String output) {
        if (output == null || output.isBlank()) {
            return "no output";
        }
        String[] lines = output.strip().split("\n");
        return lines[lines.length - 1];
    }
}
