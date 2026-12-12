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
import com.infernokun.amaterasu.services.alt.DockerHostClient;
import com.infernokun.amaterasu.services.alt.DockerHosts;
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
import java.util.Collection;
import java.util.LinkedHashMap;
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
    private final LabTrackerService trackers = mock(LabTrackerService.class);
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
        availability = new EnvironmentAvailabilityService(servers, labs, trackers, proxmox, dockerHosts, clock, null, 1, true);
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
        when(dockerHosts.client(any())).thenReturn(dockerClient);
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

    private static ProxmoxVM onHost(ProxmoxVM vm, double gib) {
        vm.setMemhost((long) (gib * GIB));
        return vm;
    }

    /**
     * A Linux Box Hunt copy on proxmox-mock, its VMs using 2.25 of their 3 GB on the host as in the guest, and stats
     * that count it: 0.75 GB of them is unclaimed and comes off the stats' free memory too.
     */
    private LabTracker runningCopy(float statsFreeGb) {
        proxmox2.setNoNewLabs(true);
        sizedTemplates(onHost(running(200, 1, 0.75), 0.75), onHost(running(201, 2, 1.5), 1.5));
        free(mock, statsFreeGb);
        mock.getRemoteServerStats().setUpdatedAt(local(now.get().minusSeconds(30)));
        LabTracker copy = LabTracker.builder().remoteServer(mock).labStatus(LabStatus.ACTIVE)
                .vms(List.of(running(200, 1, 0.75), running(201, 2, 1.5))).build();
        when(trackers.findAllLabTrackers()).thenReturn(List.of(copy));
        return copy;
    }

    /** The node read again after the teardown: the copy's VMs are gone. */
    private void vmListReadAgain() {
        availability.forget("s1");
        sizedTemplates();
    }

    private static final String NO_ROOM = "proxmox-mock does not have room for Linux Box Hunt: it needs 3 GB and proxmox-mock has ";

    @Test
    void aRebuiltCopyStartsAgainWhereTheStatsStillCountItself() {
        LabTracker copy = runningCopy(2);
        // 2 - 0.75 unclaimed - 1 kept
        assertThat(availability.reserve(hunt, mock).problem()).startsWith(NO_ROOM + "0.3 GB free");

        EnvironmentAvailabilityService.Credit credit = availability.credit(hunt, mock, copy);
        assertThat(availability.whyNoRoom(hunt, mock, credit)).isNull();
        availability.tornDown(credit);
        copy.setLabStatus(LabStatus.STOPPED);
        now.set(now.get().plusSeconds(5));

        assertThat(availability.reserve(hunt, mock, credit).server()).isEqualTo(mock);
    }

    @Test
    void aBallooningGuestIsCreditedWhatItHoldsOnTheHostNotWhatItReports() {
        // The guests say 2.25 GB; the node lost 3 GB to them (memhost), or reports no memhost at all
        proxmox2.setNoNewLabs(true);
        free(mock, 2);
        mock.getRemoteServerStats().setUpdatedAt(local(now.get().minusSeconds(600)));
        LabTracker copy = LabTracker.builder().remoteServer(mock).labStatus(LabStatus.ACTIVE)
                .vms(List.of(running(200, 1, 0.75), running(201, 2, 1.5))).build();
        when(trackers.findAllLabTrackers()).thenReturn(List.of(copy));
        for (boolean reported : List.of(true, false)) {
            availability.forget("s1");
            sizedTemplates(reported ? onHost(running(200, 1, 0.75), 1) : running(200, 1, 0.75),
                    reported ? onHost(running(201, 2, 1.5), 2) : running(201, 2, 1.5));
            // 2 - 0.75 unclaimed + 3 on the host + 0.75 - 1 kept = 4
            EnvironmentAvailabilityService.Credit credit = availability.credit(hunt, mock, copy);
            assertThat(availability.whyNoRoom(hunt, mock, credit)).isNull();
            free(mock, 0.9f);
            assertThat(availability.whyNoRoom(hunt, mock, credit)).isEqualTo(NO_ROOM + "2.9 GB free (keeping 1 GB free).");
            free(mock, 2);
        }
    }

    @Test
    void theCreditIsForThatRestartAlone() {
        LabTracker copy = runningCopy(2);
        EnvironmentAvailabilityService.Credit credit = availability.credit(hunt, mock, copy);
        availability.tornDown(credit);

        assertThat(availability.reserve(hunt, mock).server()).isNull();
        assertThat(availability.reserve(hunt, null).server()).isNull();
        assertThat(availability.reserve(hunt, mock, credit).server()).isEqualTo(mock);
    }

    @Test
    void aNodeThatTrulyLacksRoomIsStillRefused() {
        LabTracker copy = runningCopy(0.5f);
        EnvironmentAvailabilityService.Credit credit = availability.credit(hunt, mock, copy);
        // 0.5 - 0.75 + 2.25 used + 0.75 unclaimed - 1 kept
        assertThat(availability.whyNoRoom(hunt, mock, credit)).isEqualTo(NO_ROOM + "1.8 GB free (keeping 1 GB free).");
        availability.tornDown(credit);
        assertThat(availability.reserve(hunt, mock, credit).server()).isNull();
    }

    @Test
    void theUnclaimedMemoryIsGivenBackOnceWhetherOrNotTheNodeStillListsTheVms() {
        // 1.6 - 0.75 + 2.25 + 0.75 - 1 = 2.85: short of 3. Crediting the whole 3 GB need on a fresh VM list would fit
        LabTracker copy = runningCopy(1.6f);
        EnvironmentAvailabilityService.Credit credit = availability.credit(hunt, mock, copy);
        availability.tornDown(credit);
        assertThat(availability.reserve(hunt, mock, credit).problem()).startsWith(NO_ROOM + "2.9 GB free");

        vmListReadAgain();
        assertThat(availability.reserve(hunt, mock, credit).problem()).startsWith(NO_ROOM + "2.9 GB free");
    }

    @Test
    void theCreditEndsWhenTheStatsAreReadAfterTheTeardown() {
        LabTracker copy = runningCopy(2);
        EnvironmentAvailabilityService.Credit credit = availability.credit(hunt, mock, copy);
        availability.tornDown(credit);
        vmListReadAgain();
        now.set(now.get().plusSeconds(10));
        // 2 + 2.25 still counted by the stats - 1
        assertThat(availability.whyNoRoom(hunt, mock, credit)).isNull();

        // Read again: whatever they show now is the truth
        mock.getRemoteServerStats().setUpdatedAt(local(now.get()));
        assertThat(availability.whyNoRoom(hunt, mock, credit)).isEqualTo(NO_ROOM + "1 GB free (keeping 1 GB free).");
        free(mock, 4.25f);
        assertThat(availability.whyNoRoom(hunt, mock, credit)).isNull();
    }

    @Test
    void theCreditEndsAfterTheRefreshTimeoutWithoutARead() {
        LabTracker copy = runningCopy(2);
        EnvironmentAvailabilityService.Credit credit = availability.credit(hunt, mock, copy);
        availability.tornDown(credit);
        vmListReadAgain();
        now.set(now.get().plus(EnvironmentAvailabilityService.REFRESH_TIMEOUT).plusSeconds(1));
        assertThat(availability.whyNoRoom(hunt, mock, credit)).isEqualTo(NO_ROOM + "1 GB free (keeping 1 GB free).");
    }

    @Test
    void aCopyRebuiltRightAfterItStartedGivesBackItsOwnStartHold() {
        proxmox2.setNoNewLabs(true);
        sizedTemplates();
        // Stats read before the copy started: they do not count it
        free(mock, 4.5f);
        mock.getRemoteServerStats().setUpdatedAt(local(now.get().minusSeconds(30)));
        availability.release(availability.reserve(hunt, mock), true, List.of(200, 201));
        now.set(now.get().plusSeconds(10));
        LabTracker copy = runningCopy(4.5f);
        availability.forget("s1");

        EnvironmentAvailabilityService.Credit credit = availability.credit(hunt, mock, copy);
        availability.tornDown(credit);
        // Its hold would count the full 3 GB once the VMs are gone from the list; the stats never counted it
        vmListReadAgain();
        assertThat(availability.reserve(hunt, mock).problem()).startsWith(NO_ROOM + "0.5 GB free");
        assertThat(availability.reserve(hunt, mock, credit).server()).isEqualTo(mock);
    }

    @Test
    void aRebuiltComposeCopyGetsBackItsNeedUnlessItWasPaused() {
        RemoteServer docker2 = server("s4", "docker-02", ServerType.DOCKER_HOST, LabStatus.ACTIVE, 2);
        when(servers.findAllServers()).thenReturn(List.of(docker2));
        compose.setComposeContent("services:\n  web:\n    image: nginx:1.27\n    mem_limit: 2g\n"
                + "  bastion:\n    image: amaterasu-labs/bastion:1.0\n");
        hostHas(docker2, "nginx:1.27", "amaterasu-labs/bastion:1.0");
        LabTracker copy = LabTracker.builder().remoteServer(docker2).labStatus(LabStatus.ACTIVE).build();
        assertThat(availability.reserve(compose, docker2).problem())
                .startsWith("docker-02 does not have room for Web shop: it needs 2.3 GB and docker-02 has 1 GB free");

        EnvironmentAvailabilityService.Credit credit = availability.credit(compose, docker2, copy);
        availability.tornDown(credit);
        assertThat(availability.reserve(compose, docker2, credit).server()).isEqualTo(docker2);

        // A paused copy's containers are stopped: the stats already show their memory free
        copy.setLabStatus(LabStatus.PAUSED);
        EnvironmentAvailabilityService.Credit paused = availability.credit(compose, docker2, copy);
        assertThat(availability.whyNoRoom(compose, docker2, paused)).startsWith("docker-02 does not have room");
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
                dockerHosts, clock, null, 1, false);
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
    void composeCopiesAreSizedByTheirMemoryLimitsAndRefusedWithoutRoom() {
        RemoteServer docker2 = server("s4", "docker-02", ServerType.DOCKER_HOST, LabStatus.ACTIVE, 6);
        when(servers.findAllServers()).thenReturn(List.of(docker2));
        compose.setComposeContent("services:\n  web:\n    image: nginx:1.27\n    mem_limit: 2g\n"
                + "  bastion:\n    image: amaterasu-labs/bastion:1.0\n");
        hostHas(docker2, "nginx:1.27", "amaterasu-labs/bastion:1.0");

        assertThat(availability.composeNeed(compose)).isEqualTo(2.25);
        // 6 free, 1 kept: two copies of 2.25 fit, the third does not
        assertThat(availability.reserve(compose, null).server()).isEqualTo(docker2);
        assertThat(availability.reserve(compose, null).server()).isEqualTo(docker2);
        EnvironmentAvailabilityService.Placement third = availability.reserve(compose, null);
        assertThat(third.server()).isNull();
        assertThat(third.problem()).startsWith("No Docker host has room for Web shop: it needs 2.3 GB, the most free is 0.5 GB"
                + " on docker-02 (keeping 1 GB free on each).");
    }

    @Test
    void sizedComposeCopiesGoWhereMostMemoryIsFree() {
        RemoteServer docker2 = server("s4", "docker-02", ServerType.DOCKER_HOST, LabStatus.ACTIVE, 10);
        when(servers.findAllServers()).thenReturn(List.of(docker, docker2));
        compose.setComposeContent("services:\n  web:\n    image: nginx:1.27\n    deploy: {resources: {limits: {memory: 4g}}}\n");
        hostHas(docker, "nginx:1.27");
        hostHas(docker2, "nginx:1.27");
        List<String> placed = new ArrayList<>();
        for (int i = 0; i < 3; i++) {
            placed.add(availability.reserve(compose, null).server().getName());
        }
        // 16 and 10 free; each copy holds 4 GB: 12/10, 8/10, 8/6
        assertThat(placed).containsExactly("docker-01", "docker-01", "docker-02");
    }

    @Test
    void servicesWithoutALimitCountTheConfiguredDefault() {
        compose.setComposeContent("services:\n  a:\n    image: x\n  b:\n    image: y\n    scale: 2\n");
        assertThat(availability.composeNeed(compose)).isEqualTo(0.75);
        availability.dockerServiceDefault(1024);
        assertThat(availability.composeNeed(compose)).isEqualTo(3.0);
        compose.setComposeContent(null);
        assertThat(availability.composeNeed(compose)).isNull();
    }

    @Test
    void memoryIsShownInGb() {
        assertThat(EnvironmentAvailabilityService.gb(3)).isEqualTo("3 GB");
        assertThat(EnvironmentAvailabilityService.gb(1.44)).isEqualTo("1.4 GB");
        assertThat(EnvironmentAvailabilityService.gb(0.25)).isEqualTo("0.3 GB");
    }

    private void composeUses(String... images) {
        StringBuilder yaml = new StringBuilder("services:\n");
        for (int i = 0; i < images.length; i++) {
            yaml.append("  s").append(i).append(":\n    image: ").append(images[i]).append("\n");
        }
        compose.setComposeContent(yaml.toString());
    }

    private void hostHas(RemoteServer host, String... images) {
        Map<String, String> present = new LinkedHashMap<>();
        for (String image : images) {
            present.put(image, "sha256:" + image.hashCode());
        }
        when(dockerClient.checkImages(eq(host), anyCollection())).thenAnswer(call -> {
            Collection<String> asked = call.getArgument(1);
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
        assertThat(availability.whyNoServer(compose)).isEqualTo("No online Docker host has every image Web shop needs: "
                + "docker-01 is missing postgres:17. Load them on a host; hosts never pull.");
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
    void placementAndHoldsSkipAHostMissingAnImageWhateverItsFreeMemory() {
        RemoteServer roomy = server("s4", "docker-02", ServerType.DOCKER_HOST, LabStatus.ACTIVE, 64);
        when(servers.findAllServers()).thenReturn(List.of(roomy, docker));
        composeUses("nginx:1.27", "postgres:17");
        hostHas(docker, "nginx:1.27", "postgres:17");
        hostHas(roomy, "nginx:1.27");

        assertThat(availability.placement(compose)).contains(docker);
        for (int i = 0; i < 3; i++) {
            EnvironmentAvailabilityService.Placement placement = availability.reserve(compose, null);
            assertThat(placement.server()).isEqualTo(docker);
            assertThat(placement.reservation()).isNotNull();
        }

        EnvironmentAvailabilityService.Placement asked = availability.reserve(compose, roomy);
        assertThat(asked.server()).isNull();
        assertThat(asked.reservation()).isNull();
        assertThat(asked.problem()).isEqualTo("docker-02 does not have postgres:17, which Web shop needs. "
                + "Load it on the host; hosts never pull.");
        assertThat(availability.reserve(compose, docker).server()).isEqualTo(docker);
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

    private LabTracker runningCopy(String id, Lab lab, RemoteServer host, LabStatus status) {
        LabTracker tracker = LabTracker.builder().labStarted(lab).remoteServer(host).labStatus(status).build();
        tracker.setId(id);
        return tracker;
    }

    @Test
    void aDockerHostCountsTheLimitsOfTheCopiesRunningThereNotJustWhatTheyUseNow() {
        RemoteServer docker2 = server("s4", "docker-02", ServerType.DOCKER_HOST, LabStatus.ACTIVE, 10);
        docker2.getRemoteServerStats().setTotalRam(12);
        when(servers.findAllServers()).thenReturn(List.of(docker2));
        compose.setComposeContent("services:\n  web:\n    image: nginx:1.27\n    mem_limit: 4g\n");
        hostHas(docker2, "nginx:1.27");
        // Two copies run there using little so far: 10 GB is available, but their limits promise 8 of 12
        when(trackers.findAllLabTrackers()).thenReturn(List.of(runningCopy("a", compose, docker2, LabStatus.ACTIVE),
                runningCopy("b", compose, docker2, LabStatus.ACTIVE), runningCopy("c", compose, docker2, LabStatus.PAUSED)));

        EnvironmentAvailabilityService.Placement third = availability.reserve(compose, null);

        assertThat(third.server()).isNull();
        assertThat(third.problem()).contains("the most free is 3 GB on docker-02");
    }

    @Test
    void aHostAlreadyRunningACopyThatFixesTheSameSubnetIsNeverPicked() {
        RemoteServer docker2 = server("s4", "docker-02", ServerType.DOCKER_HOST, LabStatus.ACTIVE, 4);
        when(servers.findAllServers()).thenReturn(List.of(docker, docker2));
        compose.setComposeContent("services:\n  web:\n    image: nginx:1.27\nnetworks:\n  lab:\n    ipam:\n"
                + "      config:\n        - subnet: 10.210.5.0/24\n");
        hostHas(docker, "nginx:1.27");
        hostHas(docker2, "nginx:1.27");
        LabTracker first = runningCopy("a", compose, docker, LabStatus.PAUSED);
        when(trackers.findAllLabTrackers()).thenReturn(List.of(first));

        // docker-01 has more room but already holds the subnet, paused or not
        assertThat(availability.reserve(compose, null).server()).isEqualTo(docker2);
        assertThat(availability.reserve(compose, docker).problem()).contains("already runs a copy using subnet 10.210.5.0/24");
        // The copy itself resumes where it is
        assertThat(availability.reserveOn(compose, docker, first).server()).isEqualTo(docker);

        when(trackers.findAllLabTrackers()).thenReturn(List.of(first, runningCopy("b", compose, docker2, LabStatus.ACTIVE)));
        assertThat(availability.reserve(compose, null).problem()).startsWith("Every Docker host taking new labs already runs");
    }

    @Test
    void copiesStillStartingHoldTheirSubnetsAndAFailedEmptyCopyDoesNot() {
        RemoteServer docker2 = server("s4", "docker-02", ServerType.DOCKER_HOST, LabStatus.ACTIVE, 4);
        when(servers.findAllServers()).thenReturn(List.of(docker, docker2));
        compose.setComposeContent("services:\n  web:\n    image: nginx:1.27\nnetworks:\n  lab:\n    ipam:\n"
                + "      config:\n        - subnet: 10.210.5.0/24\n");
        hostHas(docker, "nginx:1.27");
        hostHas(docker2, "nginx:1.27");
        when(trackers.findAllLabTrackers()).thenReturn(List.of());
        availability.warm(compose);

        // A join rush: each admission holds its host, and the next goes elsewhere or waits
        EnvironmentAvailabilityService.Placement first = availability.admit(compose);
        EnvironmentAvailabilityService.Placement second = availability.admit(compose);
        assertThat(List.of(first.server(), second.server())).containsExactlyInAnyOrder(docker, docker2);
        assertThat(availability.admit(compose).problem()).contains("is starting a copy using a subnet");

        // A failed start gives its host back
        availability.release(first, false, null);
        assertThat(availability.admit(compose).server()).isEqualTo(first.server());

        // A copy whose start is under way, stored but not yet up, holds its host too
        LabTracker starting = runningCopy("c", compose, docker, LabStatus.NONE);
        starting.setStartingSince(java.time.Instant.now());
        LabTracker failedEmpty = runningCopy("d", compose, docker2, LabStatus.FAILED);
        failedEmpty.setServices(new java.util.ArrayList<>());
        when(trackers.findAllLabTrackers()).thenReturn(List.of(starting, failedEmpty));
        EnvironmentAvailabilityService fresh = new EnvironmentAvailabilityService(servers, labs, trackers, proxmox,
                dockerHosts, java.time.Clock.systemUTC(), null, 1, true);
        assertThat(fresh.reserve(compose, null).server()).isEqualTo(docker2);
    }

    // --- CPU and the per-copy spec --------------------------------------------------------------------------------

    private static void cores(RemoteServer server, int cpus) {
        server.getRemoteServerStats().setCpu(cpus);
    }

    private static ProxmoxVM template(int vmid, String name, double gib, int cpus) {
        ProxmoxVM template = template(vmid, name, gib);
        template.setCpus(cpus);
        return template;
    }

    private static final String THREE_CORES = "services:\n  web:\n    image: nginx:1.27\n    mem_limit: 2g\n    cpus: 3\n";

    /** docker-01: 16 GB free and 2 cores (8 counted); docker-02: 8 GB free and 8 cores (32 counted). */
    private RemoteServer twoHosts() {
        RemoteServer docker2 = server("s4", "docker-02", ServerType.DOCKER_HOST, LabStatus.ACTIVE, 8);
        cores(docker, 2);
        cores(docker2, 8);
        when(servers.findAllServers()).thenReturn(List.of(docker, docker2));
        compose.setComposeContent(THREE_CORES);
        hostHas(docker, "nginx:1.27");
        hostHas(docker2, "nginx:1.27");
        return docker2;
    }

    @Test
    void aCopyGoesWhereBothMemoryAndCpuFitAndAFailedStartGivesItsCoresBack() {
        RemoteServer docker2 = twoHosts();
        List<EnvironmentAvailabilityService.Placement> placed = new ArrayList<>();
        for (int i = 0; i < 3; i++) {
            placed.add(availability.reserve(compose, null));
        }
        // docker-01 has the most memory, but after two copies only 2 of its 8 counted cores are left
        assertThat(placed).extracting(placement -> placement.server().getName())
                .containsExactly("docker-01", "docker-01", "docker-02");

        availability.release(placed.getFirst(), false, null);
        assertThat(availability.reserve(compose, null).server()).isEqualTo(docker);
        assertThat(availability.reserve(compose, null).server()).isEqualTo(docker2);
    }

    @Test
    void memoryWithoutTheCpuIsRefusedWithWhyUnlessTheCpuCheckIsOff() {
        RemoteServer docker2 = server("s4", "docker-02", ServerType.DOCKER_HOST, LabStatus.ACTIVE, 30);
        cores(docker2, 1);
        when(servers.findAllServers()).thenReturn(List.of(docker2));
        compose.setComposeContent(THREE_CORES);
        hostHas(docker2, "nginx:1.27");

        assertThat(availability.reserve(compose, null).server()).isEqualTo(docker2);
        assertThat(availability.reserve(compose, null).problem()).isEqualTo("No Docker host has the CPU for Web shop: it needs"
                + " 3 cores, the most free is 1 core on docker-02 (each core counts 4 times; lab machines are mostly idle)."
                + " 1 start in progress or just finished still holds memory; try again in a minute.");
        assertThat(availability.reserve(compose, docker2).problem()).startsWith("docker-02 does not have the CPU for Web shop:"
                + " it needs 3 cores and docker-02 has 1 core free");

        availability.cpu(4, false, 0.5);
        assertThat(availability.reserve(compose, null).server()).isEqualTo(docker2);
    }

    @Test
    void aStartedCopyCountsItsCoresOnceAsUpNotAlsoAsAHold() {
        RemoteServer docker2 = server("s4", "docker-02", ServerType.DOCKER_HOST, LabStatus.ACTIVE, 30);
        cores(docker2, 2);
        when(servers.findAllServers()).thenReturn(List.of(docker2));
        compose.setComposeContent(THREE_CORES);
        hostHas(docker2, "nginx:1.27");

        EnvironmentAvailabilityService.Placement first = availability.reserve(compose, null);
        availability.release(first, true, List.of());
        now.set(now.get().plusSeconds(10));
        LabTracker up = runningCopy("a", compose, docker2, LabStatus.ACTIVE);
        when(trackers.findAllLabTrackers()).thenReturn(List.of(up));
        // 8 counted, 3 for the copy that is up: one more fits, not none
        assertThat(availability.reserve(compose, null).server()).isEqualTo(docker2);
        assertThat(availability.whyNoServer(compose)).contains("the most free is 2 cores on docker-02");

        // A paused copy's containers are stopped and count nothing
        up.setLabStatus(LabStatus.PAUSED);
        assertThat(availability.whyNoServer(compose)).isNull();
    }

    @Test
    void theSpecReplacesWhatTheMachinesAreConfiguredFor() {
        compose.setComposeContent("services:\n  web:\n    image: nginx:1.27\n    mem_limit: 2g\n  bastion:\n    image: b\n");
        assertThat(availability.memoryNeed(compose, null)).isEqualTo(2.25);
        assertThat(availability.cpuNeed(compose, null)).isEqualTo(1.0);
        compose.setMemoryGb(1.5);
        compose.setCpuCores(2.0);
        assertThat(availability.memoryNeed(compose, null)).isEqualTo(1.5);
        assertThat(availability.cpuNeed(compose, null)).isEqualTo(2.0);
        assertThat(availability.containerGb(compose)).isEqualTo(1.5);

        when(proxmox.getVMs(mock)).thenReturn(List.of(template(9003, "tpl-bastion", 1, 1), template(9004, "tpl-linux-hunt", 2, 2)));
        EnvironmentAvailabilityService.Templates found = availability.templates(mock);
        assertThat(availability.memoryNeed(hunt, found)).isEqualTo(3.0);
        assertThat(availability.cpuNeed(hunt, found)).isEqualTo(3.0);
        hunt.setCpuCores(1.0);
        assertThat(availability.memoryNeed(hunt, found)).isEqualTo(3.0);
        assertThat(availability.cpuNeed(hunt, found)).isEqualTo(1.0);
    }

    @Test
    void aSpecLargerThanTheMachinesIsWhatPlacementReserves() {
        proxmox2.setNoNewLabs(true);
        when(proxmox.getVMs(mock)).thenReturn(List.of(template(9003, "tpl-bastion", 1, 1), template(9004, "tpl-linux-hunt", 2, 2)));
        free(mock, 6);
        hunt.setMemoryGb(4.0);
        assertThat(availability.reserve(hunt, null).server()).isEqualTo(mock);
        assertThat(availability.whyNoServer(hunt)).startsWith("No Proxmox node has room for Linux Box Hunt: it needs 4 GB, the most"
                + " free is 1 GB on proxmox-mock");
    }

    @Test
    void theEstimateAddsUpTheFewestCopiesEachServerHasMemoryAndCpuFor() {
        RemoteServer docker2 = twoHosts();
        availability.warm(compose);
        // docker-01: 15 GB usable fits 7, 8 cores fit 2; docker-02: 7 GB fits 3, 32 cores fit 10
        EnvironmentAvailabilityService.Estimate estimate = availability.estimate(compose);
        assertThat(estimate.memoryGb()).isEqualTo(2.0);
        assertThat(estimate.cpuCores()).isEqualTo(3.0);
        assertThat(estimate.declared()).isFalse();
        assertThat(estimate.moreCopies()).isEqualTo(5);

        EnvironmentAvailabilityService.Placement held = availability.reserve(compose, docker);
        assertThat(availability.estimate(compose).moreCopies()).isEqualTo(4);
        availability.release(held, false, null);
        // The start's end drops the host's images until they are read again
        assertThat(availability.estimate(compose).moreCopies()).isNull();
        availability.warm(compose);

        // A host that takes no new labs adds nothing
        docker2.setNoNewLabs(true);
        assertThat(availability.estimate(compose).moreCopies()).isEqualTo(2);
        docker2.setNoNewLabs(false);

        // Without the CPU check only memory counts
        availability.cpu(4, false, 0.5);
        assertThat(availability.estimate(compose).moreCopies()).isEqualTo(10);

        compose.setMemoryGb(1.5);
        compose.setCpuCores(1.0);
        assertThat(availability.estimate(compose)).isEqualTo(new EnvironmentAvailabilityService.Estimate(1.5, 1.0, true, 14));
    }

    @Test
    void theEstimateIsUnknownUntilTheImagesAreKnownAndOnePerHostWithAFixedSubnet() {
        twoHosts();
        assertThat(availability.estimate(compose).moreCopies()).isNull();
        assertThat(availability.estimate(compose).memoryGb()).isEqualTo(2.0);

        compose.setComposeContent(THREE_CORES + "networks:\n  lab:\n    ipam:\n      config:\n        - subnet: 10.210.5.0/24\n");
        availability.warm(compose);
        assertThat(availability.estimate(compose).moreCopies()).isEqualTo(2);
        when(trackers.findAllLabTrackers()).thenReturn(List.of(runningCopy("a", compose, docker, LabStatus.ACTIVE)));
        assertThat(availability.estimate(compose).moreCopies()).isEqualTo(1);
    }

    @Test
    void theEstimateForVmCopiesCountsTheirTemplatesVcpus() {
        when(proxmox.getVMs(mock)).thenReturn(List.of(template(9003, "tpl-bastion", 1, 1), template(9004, "tpl-linux-hunt", 2, 2)));
        when(proxmox.getVMs(proxmox2)).thenReturn(List.of(template(9003, "tpl-bastion", 1, 1), template(9004, "tpl-linux-hunt", 2, 2)));
        cores(mock, 4);
        cores(proxmox2, 2);
        availability.warm(hunt);
        // proxmox-mock: 7 GB usable fits 2, 16 cores fit 5; proxmox2: 29 GB fits 9, 8 cores fit 2
        assertThat(availability.estimate(hunt)).isEqualTo(new EnvironmentAvailabilityService.Estimate(3.0, 3.0, false, 4));

        // A copy up on proxmox2 counts its templates' vCPUs there
        when(trackers.findAllLabTrackers()).thenReturn(List.of(runningCopy("a", hunt, proxmox2, LabStatus.ACTIVE)));
        assertThat(availability.estimate(hunt).moreCopies()).isEqualTo(3);
    }
}
