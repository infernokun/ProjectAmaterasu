package com.infernokun.amaterasu.models.entities.lab.dto;

import java.util.List;

/**
 * How a build went. A failed one names the machine and server and carries the agent's log; the previous build stays
 * in place. {@code blueprint} is the environment as it is now.
 */
public record BuildOutcome(boolean built, String machine, String server, String message, List<String> log,
                           BlueprintView blueprint) {
}
