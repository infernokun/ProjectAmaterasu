package com.infernokun.amaterasu.services.entity.lab;

import lombok.RequiredArgsConstructor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;

/** On boot, finishes the lab-wide Pause and Stop jobs a restart cut off (after starts it cut off are marked failed). */
@Component
@Order(20)
@RequiredArgsConstructor
public class UnfinishedLabJobs implements ApplicationRunner {
    private static final Logger LOGGER = LoggerFactory.getLogger(UnfinishedLabJobs.class);

    private final LabRunService labRunService;

    @Override
    public void run(ApplicationArguments args) {
        int finished = labRunService.finishInterrupted();
        if (finished > 0) {
            LOGGER.warn("{} lab-wide pause or stop {} cut off by a restart; finishing", finished, finished == 1 ? "was" : "were");
        }
    }
}
