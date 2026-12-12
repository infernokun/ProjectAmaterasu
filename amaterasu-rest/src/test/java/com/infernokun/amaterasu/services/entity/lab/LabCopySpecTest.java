package com.infernokun.amaterasu.services.entity.lab;

import com.infernokun.amaterasu.models.entities.lab.Lab;
import com.infernokun.amaterasu.models.entities.lab.dto.LabRequest.CopySpec;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** What an author says one copy needs. */
class LabCopySpecTest {

    @Test
    void figuresAreSetClearedOrKept() {
        Lab lab = new Lab();
        LabService.applyCopySpec(lab, new CopySpec(1.504, 2.0));
        assertThat(lab.getMemoryGb()).isEqualTo(1.5);
        assertThat(lab.getCpuCores()).isEqualTo(2.0);
        LabService.applyCopySpec(lab, null);
        assertThat(lab.getMemoryGb()).isEqualTo(1.5);
        LabService.applyCopySpec(lab, new CopySpec(0.0, null));
        assertThat(lab.getMemoryGb()).isNull();
        assertThat(lab.getCpuCores()).isNull();
    }

    @Test
    void figuresOutOfRangeAreRefused() {
        assertThatThrownBy(() -> LabService.applyCopySpec(new Lab(), new CopySpec(-1.0, null)))
                .hasMessageStartingWith("Memory per copy goes from 0.1 to 1024 GB");
        assertThatThrownBy(() -> LabService.applyCopySpec(new Lab(), new CopySpec(null, 500.0)))
                .hasMessageStartingWith("CPU per copy goes from 0.1 to 256 cores");
    }
}
