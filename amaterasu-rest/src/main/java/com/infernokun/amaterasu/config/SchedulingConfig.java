package com.infernokun.amaterasu.config;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;

/**
 * Runs the @Scheduled jobs. Tests turn this off: several test contexts share one database, and their
 * jobs would race the tests and each other. A test that needs a job calls its method.
 */
@Configuration
@EnableScheduling
@ConditionalOnProperty(name = "amaterasu.scheduling.enabled", havingValue = "true", matchIfMissing = true)
public class SchedulingConfig {
}
