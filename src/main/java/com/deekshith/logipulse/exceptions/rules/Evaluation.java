package com.deekshith.logipulse.exceptions.rules;

import com.deekshith.logipulse.shipment.state.ShipmentProjection;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * The result of evaluating one shipment at one instant.
 *
 * @param projection the derivation the rules were evaluated on (equals the persisted projection)
 * @param candidates exceptions whose condition currently holds, ordered STALLED, LATE, then ANOMALY by event fold order
 * @param conditionEnded ids of active records (not yet cleared) whose condition no longer holds, sorted;
 *        the caller sets condition_cleared_at once; status and details never change
 * @param nextDueAt the earliest future instant a rule could newly fire; empty means park the queue row
 * @param evaluatedEventCount watermark: distinct events evaluated
 * @param rulesVersion watermark: {@link ExceptionRules#RULES_VERSION}
 */
public record Evaluation(ShipmentProjection projection, List<Candidate> candidates, List<UUID> conditionEnded,
		Optional<Instant> nextDueAt, int evaluatedEventCount, int rulesVersion) {

	public Evaluation {
		candidates = List.copyOf(candidates);
		conditionEnded = List.copyOf(conditionEnded);
	}

}
