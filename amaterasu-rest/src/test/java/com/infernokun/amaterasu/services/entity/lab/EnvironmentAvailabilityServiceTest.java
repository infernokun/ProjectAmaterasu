package com.infernokun.amaterasu.services.entity.lab;

import com.infernokun.amaterasu.models.entities.lab.Lab;
import com.infernokun.amaterasu.models.entities.lab.RemoteServer;
import com.infernokun.amaterasu.models.entities.lab.RemoteServerStats;
import com.infernokun.amaterasu.models.entities.lab.dto.ServerAvailability;
import com.infernokun.amaterasu.models.enums.EnvironmentFit;
import com.infernokun.amaterasu.models.enums.LabStatus;
import com.infernokun.amaterasu.models.enums.LabType;
import com.infernokun.amaterasu.models.enums.ServerType;
import com.infernokun.amaterasu.models.proxmox.ProxmoxVM;
import com.infernokun.amaterasu.services.alt.DockerHostClient;
import com.infernokun.amaterasu.services.alt.DockerHosts;
import com.infernokun.amaterasu.services.alt.ProxmoxService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** Which environments fit which servers, and where a new copy starts. */
class EnvironmentAvailabilityServiceTest {
    private final RemoteServerService servers = mock(RemoteServerService.class);
    private final LabService labs = mock(LabService.class);
    private final ProxmoxService proxmox = mock(ProxmoxService.class);
    private final DockerHosts dockerHosts = mock(DockerHosts.class);
    private final DockerHostClient dockerClient = mock(DockerHostClient.class);
    private final AtomicReference<Instant> now = new AtomicReference<>(Instant.parse("2026-12-04T10:00:00Z"));
    private EnvironmentAvailabilityService availability;

    private RemoteServer mock;
    private RemoteServer proxmox2;
    private RemoteServer docker;
    private Lab hunt;
    private Lab gitLab;
    private Lab compose;

    @BeforeEach
    void setUp() {
        Clock clock = new Clock() {
            public ZoneOffset getZone() { return ZoneOffset.UTC; }
            public Clock withZone(java.time.ZoneId zone) { return this; }
            public Instant instant() { return now.get(); }
        };
        availability = new EnvironmentAvailabilityService(servers, labs, proxmox, dockerHosts, clock, null);
        mock = server("s1", "proxmox-mock", ServerType.PROXMOX, LabStatus.ACTIVE, 8);
        proxmox2 = server("s2", "proxmox2", ServerType.PROXMOX, LabStatus.ACTIVE, 30);
        docker = server("s3", "docker-01", ServerType.DOCKER_HOST, LabStatus.ACTIVE, 16);
        hunt = lab("l1", "Linux Box Hunt", LabType.VIRTUAL_MACHINE, List.of(9003, 9004));
        gitLab = lab("l2", "Git Archaeology", LabType.VIRTUAL_MACHINE, List.of(9003, 9006));
        compose = lab("l3", "Web shop", LabType.DOCKER_COMPOSE, List.of());
        compose.setReady(true);
        when(servers.findAllServers()).thenReturn(List.of(proxmox2, mock, docker));
        when(labs.findAllLabs()).thenReturn(List.of(hunt, gitLab, compose));
        when(proxmox.getVMTemplates(mock)).thenReturn(List.of(template(9003, "tpl-bastion"), template(9004, "tpl-linux-hunt"),
                template(9006, "tpl-git-01")));
        when(proxmox.getVMTemplates(proxmox2)).thenReturn(List.of(template(9003, "tpl-bastion"), template(9004, "tpl-linux-hunt")));
        when(dockerHosts.client(any())).thenReturn(dockerClient);
    }

    private void composeUses(String... images) {
        StringBuilder yaml = new StringBuilder("services:\n");
        for (int i = 0; i < images.length; i++) {
            yaml.append("  s").append(i).append(":\n    image: ").append(images[i]).append("\n");
        }
        compose.setComposeContent(yaml.toString());
    }

    private void hostHas(RemoteServer host, String... images) {
        Map<String, String> present = new java.util.LinkedHashMap<>();
        for (String image : images) {
            present.put(image, "sha256:" + image.hashCode());
        }
        when(dockerClient.checkImages(eq(host), anyCollection())).thenAnswer(call -> {
            java.util.Collection<String> asked = call.getArgument(1);
            return new DockerHostClient.ImageCheck(present, asked.stream().filter(i -> !present.containsKey(i)).toList());
        });
    }

    @Test
    void aComposeEnvironmentNeedsEveryImageOnTheHost() {
        composeUses("nginx:1.27", "postgres:17");
        hostHas(docker, "nginx:1.27");

        ServerAvailability.Fit fit = availability.fit(compose, docker);

        assertThat(fit.fit()).isEqualTo(EnvironmentFit.MISSING_IMAGES);
        assertThat(fit.images()).containsExactly("nginx:1.27");
        assertThat(fit.missingImages()).containsExactly("postgres:17");
        assertThat(availability.placement(compose)).isEmpty();
        assertThat(availability.whyNoServer(compose)).contains("docker-01 is missing postgres:17");
    }

    @Test
    void aHostWithEveryImageIsReadyAndChosen() {
        composeUses("nginx:1.27", "postgres:17");
        hostHas(docker, "nginx:1.27", "postgres:17", "redis:8");

        assertThat(availability.fit(compose, docker).fit()).isEqualTo(EnvironmentFit.READY);
        assertThat(availability.placement(compose)).contains(docker);
        assertThat(availability.whyNoServer(compose)).isNull();
    }

    @Test
    void imagesAreReadOncePerMinuteAndAfterACheck() {
        composeUses("nginx:1.27");
        hostHas(docker, "nginx:1.27");

        availability.fit(compose, docker);
        availability.fit(compose, docker);
        verify(dockerClient, times(1)).checkImages(eq(docker), anyCollection());

        now.set(now.get().plus(Duration.ofSeconds(61)));
        availability.fit(compose, docker);
        availability.forget(docker.getId());
        availability.fit(compose, docker);
        verify(dockerClient, times(3)).checkImages(eq(docker), anyCollection());
    }

    @Test
    void aHostWhoseImagesCannotBeReadIsStillTried() {
        composeUses("nginx:1.27");
        when(dockerClient.checkImages(eq(docker), anyCollection())).thenThrow(new IllegalStateException("agent down"));

        ServerAvailability.Fit fit = availability.fit(compose, docker);

        assertThat(fit.fit()).isEqualTo(EnvironmentFit.UNKNOWN);
        assertThat(fit.note()).contains("agent down");
        assertThat(availability.placement(compose)).contains(docker);
    }

    @Test
    void aComposeEnvironmentThatIsNotReadyIsNotCheckedForImages() {
        composeUses("nginx:1.27");
        compose.setReady(false);

        assertThat(availability.fit(compose, docker).fit()).isEqualTo(EnvironmentFit.NOT_READY);
        verify(dockerClient, times(0)).checkImages(any(), anyCollection());
    }

    private static RemoteServer server(String id, String name, ServerType type, LabStatus status, float freeGb) {
        RemoteServerStats stats = RemoteServerStats.builder().status(status).availableRam(freeGb).build();
        RemoteServer server = RemoteServer.builder().name(name).serverType(type).remoteServerStats(stats).build();
        server.setId(id);
        return server;
    }

    private static Lab lab(String id, String name, LabType type, List<Integer> vmIds) {
        Lab lab = Lab.builder().name(name).labType(type).vmIds(new ArrayList<>(vmIds)).published(true).build();
        lab.setId(id);
        return lab;
    }

    private static ProxmoxVM template(int vmid, String name) {
        return ProxmoxVM.builder().vmid(vmid).name(name).template(true).build();
    }

    @Test
    void aVmEnvironmentFitsANodeWithEveryTemplate() {
        ServerAvailability.Fit fit = availability.fit(hunt, proxmox2);
        assertThat(fit.fit()).isEqualTo(EnvironmentFit.READY);
        assertThat(fit.templates()).extracting(ServerAvailability.Template::name).containsExactly("tpl-bastion", "tpl-linux-hunt");

        ServerAvailability.Fit missing = availability.fit(gitLab, proxmox2);
        assertThat(missing.fit()).isEqualTo(EnvironmentFit.MISSING_TEMPLATES);
        assertThat(missing.missing()).containsExactly(9006);
        assertThat(missing.note()).isEqualTo("Missing template 9006");
    }

    @Test
    void offlineWrongTypeAndUnreadableNodesSayWhy() {
        proxmox2.getRemoteServerStats().setStatus(LabStatus.OFFLINE);
        assertThat(availability.fit(hunt, proxmox2).fit()).isEqualTo(EnvironmentFit.OFFLINE);
        assertThat(availability.fit(hunt, docker).fit()).isEqualTo(EnvironmentFit.WRONG_TYPE);
        assertThat(availability.fit(compose, mock).fit()).isEqualTo(EnvironmentFit.WRONG_TYPE);
        assertThat(availability.fit(compose, docker).fit()).isEqualTo(EnvironmentFit.READY);

        when(proxmox.getVMTemplates(mock)).thenThrow(new IllegalStateException("401 authentication failure"));
        ServerAvailability.Fit unknown = availability.fit(hunt, mock);
        assertThat(unknown.fit()).isEqualTo(EnvironmentFit.UNKNOWN);
        assertThat(unknown.note()).contains("401 authentication failure");
    }

    @Test
    void aNewCopyGoesToANodeThatHasItsTemplatesEvenWithLessMemory() {
        // proxmox2 has more free memory but no 9006
        assertThat(availability.placement(gitLab)).contains(mock);
        assertThat(availability.placement(hunt)).contains(proxmox2);
        assertThat(availability.whyNoServer(gitLab)).isNull();
    }

    @Test
    void noNodeWithTheTemplatesMeansNoStartAndAReason() {
        mock.setNoNewLabs(true);
        assertThat(availability.placement(gitLab)).isEmpty();
        assertThat(availability.whyNoServer(gitLab))
                .isEqualTo("No online Proxmox node has every template Git Archaeology needs: proxmox2 is missing template 9006.");

        proxmox2.getRemoteServerStats().setStatus(LabStatus.OFFLINE);
        assertThat(availability.whyNoServer(gitLab)).startsWith("No Proxmox node is online and taking new labs");
    }

    @Test
    void aNodeWhoseTemplatesCannotBeReadIsStillTriedWhenNothingBetterFits() {
        when(proxmox.getVMTemplates(mock)).thenThrow(new IllegalStateException("timeout"));
        // proxmox2 is known to lack 9006; mock could not be checked
        assertThat(availability.placement(gitLab)).contains(mock);
    }

    @Test
    void templateListsAreReadOncePerMinute() {
        availability.all();
        availability.all();
        verify(proxmox, times(1)).getVMTemplates(mock);
        now.set(now.get().plus(Duration.ofSeconds(61)));
        availability.all();
        verify(proxmox, times(2)).getVMTemplates(mock);
        availability.forget("s1");
        availability.fit(hunt, mock);
        verify(proxmox, times(3)).getVMTemplates(mock);
    }

    @Test
    void allListsServersByNameWithEveryEnvironment() {
        List<ServerAvailability> all = availability.all();
        assertThat(all).extracting(ServerAvailability::serverName).containsExactly("docker-01", "proxmox-mock", "proxmox2");
        ServerAvailability onMock = all.get(1);
        assertThat(onMock.environments()).extracting(ServerAvailability.Fit::labName)
                .containsExactly("Git Archaeology", "Linux Box Hunt", "Web shop");
        assertThat(onMock.environments()).extracting(ServerAvailability.Fit::fit)
                .containsExactly(EnvironmentFit.READY, EnvironmentFit.READY, EnvironmentFit.WRONG_TYPE);
        verify(proxmox, times(0)).getVMTemplates(docker);
    }
}
