package com.infernokun.amaterasu.services.alt;

import com.infernokun.amaterasu.utils.AESUtil;
import org.junit.jupiter.api.Test;
import org.springframework.web.client.RestTemplate;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

/** How a finished Proxmox task's exit status is read. */
class ProxmoxServiceTasksTest {
    private final ProxmoxService proxmox = new ProxmoxService(mock(AESUtil.class), new RestTemplate());

    @Test
    void okAndWarningsAreSuccess() {
        assertThat(proxmox.taskSucceeded("UPID:1", "OK")).isTrue();
        // e.g. "WARN: no efidisk configured! Using temporary efivars disk." on a start
        assertThat(proxmox.taskSucceeded("UPID:1", "WARNINGS: 1")).isTrue();
        assertThat(proxmox.taskSucceeded("UPID:1", "WARNINGS: 12")).isTrue();
    }

    @Test
    void anythingElseIsTheError() {
        assertThat(proxmox.taskSucceeded("UPID:1", "clone failed: no space left on device")).isFalse();
        assertThat(proxmox.taskSucceeded("UPID:1", "VM is locked (clone)")).isFalse();
        assertThat(proxmox.taskSucceeded("UPID:1", null)).isFalse();
        assertThat(proxmox.taskSucceeded("UPID:1", "")).isFalse();
    }
}
