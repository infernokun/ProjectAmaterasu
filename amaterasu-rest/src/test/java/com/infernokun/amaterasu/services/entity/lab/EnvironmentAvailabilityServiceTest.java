package com.infernokun.amaterasu.services.entity.lab;

import com.infernokun.amaterasu.models.entities.lab.Lab;
import com.infernokun.amaterasu.models.entities.lab.LabTracker;
import com.infernokun.amaterasu.models.entities.lab.RemoteServer;
import com.infernokun.amaterasu.models.entities.lab.RemoteServerStats;
import com.infernokun.amaterasu.models.entities.lab.dto.ServerAvailability;
import com.infernokun.amaterasu.models.enums.EnvironmentFit;
import com.infernokun.amaterasu.models.enums.LabStatus;
import com.infernokun.amaterasu.models.enums.LabType;
import com.infernokun.amaterasu.models.enums.ServerType;
import com.infernokun.amaterasu.models.proxmox.ProxmoxVM;
import com.infernokun.amaterasu.services.alt.ProxmoxService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** Which environments fit which servers, and where a new copy starts. */
class EnvironmentAvailabilityServiceTest {
    private final RemoteServerService servers = mock(RemoteServerService.class);
    private final LabService labs = mock(LabService.class);
    private final LabTrackerService trackers = mock(LabTrackerService.class);
    private final ProxmoxService proxmox = mock(ProxmoxService.class);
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
        availability = new EnvironmentAvailabilityService(servers, labs, trackers, proxmox, clock, null, 1, true);
        mock = server("s1", "proxmox-mock", ServerType.PROXMOX, LabStatus.ACTIVE, 8);
        proxmox2 = server("s2", "proxmox2", ServerType.PROXMOX, LabStatus.ACTIVE, 30);
        docker = server("s3", "docker-01", ServerType.DOCKER_HOST, LabStatus.ACTIVE, 16);
        hunt = lab("l1", "Linux Box Hunt", LabType.VIRTUAL_MACHINE, List.of(9003, 9004));
        gitLab = lab("l2", "Git Archaeology", LabType.VIRTUAL_MACHINE, List.of(9003, 9006));
        compose = lab("l3", "Web shop", LabType.DOCKER_COMPOSE, List.of());
        compose.setReady(true);
        when(servers.findAllServers()).thenReturn(List.of(proxmox2, mock, docker));
        when(labs.findAllLabs()).thenReturn(List.of(hunt, gitLab, compose));
        when(proxmox.getVMs(mock)).thenReturn(List.of(template(9003, "tpl-bastion"), template(9004, "tpl-linux-hunt"),
                template(9006, "tpl-git-01")));
        when(proxmox.getVMs(proxmox2)).thenReturn(List.of(template(9003, "tpl-bastion"), template(9004, "tpl-linux-hunt")));
    }

    private RemoteServer server(String id, String name, ServerType type, LabStatus status, float freeGb) {
        RemoteServerStats stats = RemoteServerStats.builder().status(status).availableRam(freeGb).build();
        stats.setUpdatedAt(local(now.get()));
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

        when(proxmox.getVMs(mock)).thenThrow(new IllegalStateException("401 authentication failure"));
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
        when(proxmox.getVMs(mock)).thenThrow(new IllegalStateException("timeout"));
        // proxmox2 is known to lack 9006; mock could not be checked
        assertThat(availability.placement(gitLab)).contains(mock);
    }

    @Test
    void templateListsAreReadOncePerMinute() {
        availability.all();
        availability.all();
        verify(proxmox, times(1)).getVMs(mock);
        now.set(now.get().plus(Duration.ofSeconds(61)));
        availability.all();
        verify(proxmox, times(2)).getVMs(mock);
        availability.forget("s1");
        availability.fit(hunt, mock);
        verify(proxmox, times(3)).getVMs(mock);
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
        verify(proxmox, times(0)).getVMs(docker);
    }

    private static final long GIB = 1024L * 1024 * 1024;

    private static LocalDateTime local(Instant instant) {
        return LocalDateTime.ofInstant(instant, ZoneId.systemDefault());
    }

    private static ProxmoxVM template(int vmid, String name, double gib) {
        return ProxmoxVM.builder().vmid(vmid).name(name).template(true).maxmem((long) (gib * GIB)).build();
    }

    private static ProxmoxVM running(int vmid, double maxGib, double usedGib) {
        return ProxmoxVM.builder().vmid(vmid).name("clone" + vmid).status("running")
                .maxmem((long) (maxGib * GIB)).mem((long) (usedGib * GIB)).build();
    }

    /** Linux Box Hunt needs 3 GB on both nodes: a 1 GB bastion and a 2 GB target. */
    private void sizedTemplates(ProxmoxVM... alsoOnMock) {
        List<ProxmoxVM> onMock = new ArrayList<>(List.of(template(9003, "tpl-bastion", 1), template(9004, "tpl-linux-hunt", 2)));
        onMock.addAll(List.of(alsoOnMock));
        when(proxmox.getVMs(mock)).thenReturn(onMock);
        when(proxmox.getVMs(proxmox2)).thenReturn(List.of(template(9003, "tpl-bastion", 1), template(9004, "tpl-linux-hunt", 2)));
    }

    private void free(RemoteServer server, float gb) {
        server.getRemoteServerStats().setAvailableRam(gb);
    }

    @Test
    void copiesStartedBackToBackSpreadAcrossNodesBeforeTheStatsChange() {
        sizedTemplates();
        free(mock, 10);
        free(proxmox2, 8);
        List<String> placed = new ArrayList<>();
        for (int i = 0; i < 4; i++) {
            placed.add(availability.reserve(hunt, null).server().getName());
        }
        // 10 and 8 free; each copy holds 3 GB: 7/8, 7/5, 4/5, 4/2
        assertThat(placed).containsExactly("proxmox-mock", "proxmox2", "proxmox-mock", "proxmox2");
    }

    @Test
    void whenNoNodeHasRoomTheStartIsRefusedWithWhy() {
        sizedTemplates();
        free(mock, 3.9f);
        free(proxmox2, 3.4f);
        String why = "No Proxmox node has room for Linux Box Hunt: it needs 3 GB, the most free is 2.9 GB on proxmox-mock"
                + " (keeping 1 GB free on each).";
        assertThat(availability.placement(hunt)).isEmpty();
        assertThat(availability.whyNoServer(hunt)).isEqualTo(why);
        EnvironmentAvailabilityService.Placement refused = availability.reserve(hunt, null);
        assertThat(refused.server()).isNull();
        assertThat(refused.problem()).isEqualTo(why);

        free(mock, 4);
        assertThat(availability.placement(hunt)).contains(mock);
        assertThat(availability.reserve(hunt, null).server()).isEqualTo(mock);
        assertThat(availability.whyNoServer(hunt)).isEqualTo("No Proxmox node has room for Linux Box Hunt: it needs 3 GB,"
                + " the most free is 2.4 GB on proxmox2 (keeping 1 GB free on each). 1 start in progress or just finished"
                + " still holds memory; try again in a minute.");
    }

    @Test
    void aFailedStartGivesItsMemoryBackAtOnce() {
        sizedTemplates();
        free(mock, 5);
        proxmox2.setNoNewLabs(true);
        EnvironmentAvailabilityService.Placement first = availability.reserve(hunt, null);
        assertThat(first.server()).isEqualTo(mock);
        assertThat(availability.reserve(hunt, null).server()).isNull();

        availability.release(first, false, List.of());
        assertThat(availability.reserve(hunt, null).server()).isEqualTo(mock);
    }

    @Test
    void aStartedCopyIsHeldUntilTheNodeIsReadAgain() {
        sizedTemplates();
        free(mock, 5);
        proxmox2.setNoNewLabs(true);
        EnvironmentAvailabilityService.Placement first = availability.reserve(hunt, null);
        availability.release(first, true, List.of(200, 201));
        assertThat(availability.whyNoServer(hunt)).contains("the most free is 1 GB on proxmox-mock").contains("still holds memory");

        // The node lists the copy's VMs, booted but using little yet: what they may still claim counts in full
        now.set(now.get().plusSeconds(10));
        availability.forget("s1");
        sizedTemplates(running(200, 1, 0.25), running(201, 2, 0.5));
        LabTracker copy = LabTracker.builder().remoteServer(mock).labStatus(LabStatus.ACTIVE)
                .vms(List.of(running(200, 1, 0.25), running(201, 2, 0.5))).build();
        when(trackers.findAllLabTrackers()).thenReturn(List.of(copy));
        assertThat(availability.whyNoServer(hunt)).contains("the most free is 1 GB on proxmox-mock").contains("still holds memory");

        // Fresh stats show what they use; the hold ends and the count stays right
        free(mock, 4.25f);
        mock.getRemoteServerStats().setUpdatedAt(local(now.get().plusSeconds(1)));
        assertThat(availability.whyNoServer(hunt)).contains("the most free is 1 GB on proxmox-mock").doesNotContain("holds memory");

        // Running VMs that are not lab copies are left to the node's own numbers
        when(trackers.findAllLabTrackers()).thenReturn(List.of());
        assertThat(availability.whyNoServer(hunt)).isNull();
    }

    @Test
    void aStartThatNeverReportsBackLetsGoAfterItsTimeout() {
        sizedTemplates();
        free(mock, 5);
        proxmox2.setNoNewLabs(true);
        availability.reserve(hunt, null);
        assertThat(availability.placement(hunt)).isEmpty();
        now.set(now.get().plus(EnvironmentAvailabilityService.START_TIMEOUT).plusSeconds(1));
        assertThat(availability.placement(hunt)).contains(mock);
    }

    @Test
    void aRequestedNodeIsUsedWhenItHasRoomAndRefusedWhenItDoesNot() {
        sizedTemplates();
        free(mock, 10);
        free(proxmox2, 5);
        assertThat(availability.reserve(hunt, proxmox2).server()).isEqualTo(proxmox2);
        EnvironmentAvailabilityService.Placement refused = availability.reserve(hunt, proxmox2);
        assertThat(refused.server()).isNull();
        assertThat(refused.problem()).startsWith("proxmox2 does not have room for Linux Box Hunt: it needs 3 GB and"
                + " proxmox2 has 1 GB free (keeping 1 GB free).");
    }

    @Test
    void withTheCheckOffCopiesStillSpreadButNothingIsRefused() {
        Clock clock = Clock.fixed(now.get(), ZoneOffset.UTC);
        EnvironmentAvailabilityService unchecked = new EnvironmentAvailabilityService(servers, labs, trackers, proxmox,
                clock, null, 1, false);
        sizedTemplates();
        free(mock, 2);
        free(proxmox2, 3);
        assertThat(unchecked.reserve(hunt, null).server()).isEqualTo(proxmox2);
        assertThat(unchecked.reserve(hunt, null).server()).isEqualTo(mock);
        assertThat(unchecked.whyNoServer(hunt)).isNull();
    }

    @Test
    void composeCopiesWithNoKnownSizeSpreadByStartsInProgress() {
        RemoteServer docker2 = server("s4", "docker-02", ServerType.DOCKER_HOST, LabStatus.ACTIVE, 4);
        when(servers.findAllServers()).thenReturn(List.of(docker, docker2));
        assertThat(availability.reserve(compose, null).server()).isEqualTo(docker);
        assertThat(availability.reserve(compose, null).server()).isEqualTo(docker2);
        assertThat(availability.reserve(compose, null).server()).isEqualTo(docker);
    }

    @Test
    void memoryIsShownInGb() {
        assertThat(EnvironmentAvailabilityService.gb(3)).isEqualTo("3 GB");
        assertThat(EnvironmentAvailabilityService.gb(1.44)).isEqualTo("1.4 GB");
        assertThat(EnvironmentAvailabilityService.gb(0.25)).isEqualTo("0.3 GB");
    }
}
