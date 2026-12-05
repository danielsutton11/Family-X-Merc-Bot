package com.familyx.mercbot.config;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;

/**
 * Turns the background jobs on. The end-to-end tests switch them off
 * ({@code mercbot.scheduling.enabled=false}) and run each job themselves, so nothing fires mid-test.
 */
@Configuration
@EnableScheduling
@ConditionalOnProperty(name = "mercbot.scheduling.enabled", havingValue = "true", matchIfMissing = true)
public class SchedulingConfig {
}
