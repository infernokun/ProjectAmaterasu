package com.infernokun.amaterasu.services.entity.lab;

import com.infernokun.amaterasu.models.entities.lab.LabTracker;
import com.infernokun.amaterasu.services.alt.ProxmoxService;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

/**
 * Commits each VM id, bridge and shared network a deploy records on a copy as it happens, so a restart mid-start leaves
 * a FAILED copy (see {@link InterruptedStarts}) whose Stop knows what to remove. Only those lists are written, without
 * bumping the version, so the start's own save at the end still goes through.
 */
@Component
@RequiredArgsConstructor
public class DeployProgressRecorder implements ProxmoxService.DeployProgress {
    private final LabTrackerService labTrackerService;

    @Override
    public void recorded(LabTracker labTracker) {
        if (labTracker != null && labTracker.getId() != null) {
            labTrackerService.saveProgress(labTracker);
        }
    }
}
