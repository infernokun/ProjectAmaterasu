package com.infernokun.amaterasu.security;

import com.infernokun.amaterasu.models.entities.lab.Lab;
import com.infernokun.amaterasu.models.entities.lab.LabTracker;
import com.infernokun.amaterasu.models.entities.lab.RemoteServer;
import com.infernokun.amaterasu.models.enums.LabStatus;
import com.infernokun.amaterasu.models.enums.LabType;
import com.infernokun.amaterasu.models.enums.ServerType;
import com.infernokun.amaterasu.models.proxmox.ProxmoxVM;
import com.infernokun.amaterasu.services.cron.ProxmoxLabStatsService;
import com.infernokun.amaterasu.utils.AESUtil;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;

import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;

/** The minute refresh of running labs, through the real transactional proxies. */
@SpringBootTest
@AutoConfigureMockMvc
class LabRefreshIntegrationTest extends IntegrationSupport {
    @Autowired ProxmoxLabStatsService stats;
    @Autowired AESUtil aesUtil;

    @Test
    void anUnreachableNodeDoesNotRollBackTheRefresh() {
        RemoteServer down = server(ServerType.PROXMOX, true);
        down.setApiToken(aesUtil.encrypt("amaterasu@pve!labs=secret"));
        remoteServerRepository.save(down);
        Lab lab = labRepository.save(Lab.builder().name(unique("vm")).labType(LabType.VIRTUAL_MACHINE).capacity(5)
                .ready(true).published(true).vmIds(new ArrayList<>(List.of(9003))).build());
        LabTracker stranded = tracker(lab, team(), LabStatus.ACTIVE, down);
        stranded.setVms(new ArrayList<>(List.of(ProxmoxVM.builder().vmid(150).name("bastion").status("running").build())));
        labTrackerRepository.save(stranded);

        // Reading VM 150 fails (nothing listens on 127.0.0.1:8006); that failure must stay inside its own call
        assertThatCode(stats::updateActiveProxmoxLabStats).doesNotThrowAnyException();
        LabTracker after = labTrackerRepository.findById(stranded.getId()).orElseThrow();
        assertThat(after.getLabStatus()).isEqualTo(LabStatus.ACTIVE);
        assertThat(after.getVms()).extracting(ProxmoxVM::getVmid).containsExactly(150);
    }
}
