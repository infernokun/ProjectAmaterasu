package com.infernokun.amaterasu.services.alt;

import com.infernokun.amaterasu.models.DockerServiceInfo;
import com.infernokun.amaterasu.models.LabActionResult;
import com.infernokun.amaterasu.models.RemoteCommandResponse;
import com.infernokun.amaterasu.models.ServerCheck;
import com.infernokun.amaterasu.models.entities.lab.Lab;
import com.infernokun.amaterasu.models.entities.lab.LabTracker;
import com.infernokun.amaterasu.models.entities.lab.RemoteServer;

import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * What the API does on a Docker host, over SSH (DockerService) or through the Amaterasu Docker agent
 * (AgentDockerClient). DockerHosts picks one per server. A copy is one Compose project named after its tracker.
 */
public interface DockerHostClient {

    /** docker compose config and the policy (agent), and which of its images the host lacks. */
    record ComposeCheck(boolean valid, List<String> errors, List<String> warnings, List<String> images,
                        List<String> missingImages) {
        public static ComposeCheck failed(String error) {
            return new ComposeCheck(false, List.of(error), List.of(), List.of(), List.of());
        }
    }

    /** Image references the host has, by reference with their id, and those it lacks. */
    record ImageCheck(Map<String, String> present, List<String> missing) {
    }

    /** An image loaded on a host; size in bytes, or null when the host does not say. */
    record DockerImage(String id, List<String> repoTags, Long size, String created) {
    }

    /** A file to write into a copy: an absolute path inside its volumes on the host. */
    record VolumeFile(String path, byte[] content) {
    }

    ServerCheck check(RemoteServer server);

    /** Deploys the copy from this compose file, or brings a paused copy back. */
    LabActionResult start(LabTracker labTracker, RemoteServer server, String compose);

    /** Stops the containers but keeps them. */
    LabActionResult pause(LabTracker labTracker, RemoteServer server);

    /** Removes containers, volumes and files. */
    LabActionResult teardown(LabTracker labTracker, RemoteServer server);

    /** The copy's containers; empty when it could not be read. */
    Optional<List<DockerServiceInfo>> inspect(LabTracker labTracker, RemoteServer server);

    String logs(LabTracker labTracker, RemoteServer server, String service);

    RemoteCommandResponse restart(LabTracker labTracker, RemoteServer server, Collection<String> services);

    List<RemoteCommandResponse> writeFiles(LabTracker labTracker, RemoteServer server, List<VolumeFile> files,
                                           Collection<String> restart);

    /** Whether a target path may be written for this copy; the agent checks it itself. */
    boolean inVolumes(LabTracker labTracker, String path);

    /** The copy's compose file as the host runs it: "yml" and its parsed "json". */
    Map<String, Object> copyCompose(LabTracker labTracker, RemoteServer server);

    ComposeCheck validate(Lab lab, String compose, RemoteServer server);

    ImageCheck checkImages(RemoteServer server, Collection<String> images);

    List<DockerImage> images(RemoteServer server);
}
