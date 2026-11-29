package com.deekshith.logipulse.exceptions.rules;

import com.deekshith.logipulse.shipment.state.RecordedEvent;
import com.deekshith.logipulse.shipment.state.ShipmentProjection;
import com.deekshith.logipulse.shipment.state.ShipmentProjection.Anomaly;
import com.deekshith.logipulse.shipment.state.ShipmentState;
import com.deekshith.logipulse.shipment.state.ShipmentStateMachine;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/**
 * The pure exception rule engine (Step 7). No Spring, JPA, HTTP, clock or I/O: {@code now} is passed in
 * by the caller from the injected Clock. Deterministic: the result depends only on the event set (never
 * on arrival order, received_at or ids, except that ids name ANOMALY records), the active records, now and
 * the thresholds.
 * <p>
 * The shipment's state, frontier and ETA come from {@link ShipmentStateMachine#derive}, the same pure
 * function ingestion used to write the projection, so evaluation and projection always agree.
 * <h2>Rules</h2>
 * <ul>
 * <li><b>STALLED</b>: state non-terminal and {@code now - T >= threshold(state)}, where T is the frontier
 * instant (max occurred_at over all events, including ignored and unknown ones). Episode = T. Events at an
 * instant {@code <= T} (equal-timestamp or late-arriving older events) never start a new episode, even if
 * they change the derived state; any strictly newer event does.</li>
 * <li><b>LATE</b>: state non-terminal and not RETURNING, ETA set, and {@code now >= ETA + grace}. Episode = ETA.</li>
 * <li><b>ANOMALY</b>: every event the derivation reports as anomalous. Episode = the event: exactly one
 * record per stored event for its lifetime, whatever its classification becomes.</li>
 * </ul>
 * <h2>Condition ended (condition_cleared_at; historical, set once)</h2>
 * <ul>
 * <li>STALLED (T_r): the frontier advanced beyond T_r, or the state is terminal.</li>
 * <li>LATE (ETA_r): the state is terminal or RETURNING, or the ETA is no longer ETA_r.</li>
 * <li>ANOMALY (event): the event no longer has any anomaly. A changed classification alone does not end it.</li>
 * </ul>
 * Records already marked cleared are never reported again, even if their condition later holds again.
 * <h2>nextDueAt</h2>
 * The earliest of the STALLED deadline (T + threshold, if non-terminal) and the LATE deadline (ETA + grace,
 * if in scope) that is strictly after now. Overdue conditions contribute nothing: they are recorded, were
 * recorded, or are blocked, and only new events or a resolution (which both re-enqueue) can change that.
 * Empty means park.
 */
public final class ExceptionRules {

	/** Watermark version: raise whenever the rules change, so reconciliation re-evaluates every shipment. */
	public static final int RULES_VERSION = 1;

	private ExceptionRules() {
	}

	public static Evaluation evaluate(Collection<IdentifiedEvent> events, Collection<ActiveRecord> active, Instant now,
			ExceptionThresholds thresholds) {
		Objects.requireNonNull(now, "now");
		Objects.requireNonNull(thresholds, "thresholds");
		Map<RecordedEvent, UUID> ids = idsByEvent(events);
		ShipmentProjection projection = ShipmentStateMachine.derive(ids.keySet());
		ShipmentState state = projection.state();
		Instant frontier = projection.lastOccurredAt();
		Instant eta = projection.expectedDeliveryAt();

		List<Candidate> candidates = new ArrayList<>();

		// STALLED
		Instant stalledDeadline = null;
		if (frontier != null && !state.isTerminal()) {
			Duration threshold = thresholds.stalledThreshold(state);
			stalledDeadline = frontier.plus(threshold);
			if (!now.isBefore(stalledDeadline)) {
				RecordedEvent progressPoint = progressPoint(ids.keySet(), frontier);
				Map<String, String> details = new LinkedHashMap<>();
				details.put("state", state.name());
				details.put("frontier", DetectionKeys.format(frontier));
				details.put("threshold", threshold.toString());
				details.put("progressPointEventId", ids.get(progressPoint).toString());
				details.put("progressPointFingerprint", EventFingerprint.of(progressPoint));
				candidates.add(candidate(ExceptionType.STALLED, DetectionKeys.stalled(frontier), details, active));
			}
		}

		// LATE
		Instant lateDeadline = null;
		if (eta != null && lateInScope(state)) {
			lateDeadline = eta.plus(thresholds.lateGrace());
			if (!now.isBefore(lateDeadline)) {
				Map<String, String> details = new LinkedHashMap<>();
				details.put("state", state.name());
				details.put("expectedDeliveryAt", DetectionKeys.format(eta));
				details.put("grace", thresholds.lateGrace().toString());
				candidates.add(candidate(ExceptionType.LATE, DetectionKeys.late(eta), details, active));
			}
		}

		// ANOMALY: one candidate per anomalous event (the derivation reports at most one anomaly per event).
		Set<UUID> anomalousEvents = new LinkedHashSet<>();
		for (Anomaly anomaly : projection.anomalies()) {
			UUID eventId = ids.get(anomaly.event());
			if (!anomalousEvents.add(eventId)) {
				continue;
			}
			Map<String, String> details = new LinkedHashMap<>();
			details.put("kind", anomaly.kind().name());
			details.put("stateBefore", anomaly.stateBefore().name());
			details.put("eventId", eventId.toString());
			details.put("eventType", anomaly.eventType());
			details.put("occurredAt", DetectionKeys.format(anomaly.occurredAt()));
			details.put("eventFingerprint", EventFingerprint.of(anomaly.event()));
			candidates.add(candidate(ExceptionType.ANOMALY, DetectionKeys.anomaly(eventId), details, active));
		}

		List<UUID> ended = new ArrayList<>();
		for (ActiveRecord record : active) {
			if (!record.conditionCleared() && conditionEnded(record, state, frontier, eta, anomalousEvents)) {
				ended.add(record.id());
			}
		}
		ended.sort(null);

		return new Evaluation(projection, candidates, ended, nextDueAt(state, frontier, eta, now, thresholds),
				projection.eventCount(), RULES_VERSION);
	}

	/**
	 * The scheduling rule on its own (see {@code nextDueAt} above): the earliest of the STALLED deadline
	 * ({@code frontier + threshold(state)}, non-terminal only) and the LATE deadline ({@code eta + grace}, if in
	 * scope) that is strictly after {@code asOf}. {@link #evaluate} uses it with the derived projection; the
	 * reconciliation sweep uses it with the persisted projection to detect a queue row scheduled with
	 * thresholds that are no longer configured. One formula for both.
	 */
	public static Optional<Instant> nextDueAt(ShipmentState state, Instant frontier, Instant eta, Instant asOf,
			ExceptionThresholds thresholds) {
		Objects.requireNonNull(state, "state");
		Objects.requireNonNull(asOf, "asOf");
		Instant stalledDeadline = frontier != null && !state.isTerminal() ? frontier.plus(thresholds.stalledThreshold(state)) : null;
		Instant lateDeadline = eta != null && lateInScope(state) ? eta.plus(thresholds.lateGrace()) : null;
		Instant next = null;
		for (Instant deadline : new Instant[] { stalledDeadline, lateDeadline }) {
			if (deadline != null && deadline.isAfter(asOf) && (next == null || deadline.isBefore(next))) {
				next = deadline;
			}
		}
		return Optional.ofNullable(next);
	}

	static boolean lateInScope(ShipmentState state) {
		return !state.isTerminal() && state != ShipmentState.RETURNING;
	}

	static boolean conditionEnded(ActiveRecord record, ShipmentState state, Instant frontier, Instant eta,
			Set<UUID> anomalousEvents) {
		return switch (record.type()) {
			case STALLED -> state.isTerminal() || frontier.isAfter(DetectionKeys.parseStalled(record.detectionKey()));
			case LATE -> !lateInScope(state) || eta == null || !eta.equals(DetectionKeys.parseLate(record.detectionKey()));
			case ANOMALY -> !anomalousEvents.contains(DetectionKeys.parseAnomaly(record.detectionKey()));
		};
	}

	private static Candidate candidate(ExceptionType type, String key, Map<String, String> details,
			Collection<ActiveRecord> active) {
		Candidate.Disposition disposition = Candidate.Disposition.INSERT;
		for (ActiveRecord record : active) {
			if (record.type() != type) {
				continue;
			}
			if (record.detectionKey().equals(key)) {
				disposition = Candidate.Disposition.ALREADY_ACTIVE;
				break;
			}
			if (type.singleActivePerShipment()) {
				disposition = Candidate.Disposition.BLOCKED;
			}
		}
		return new Candidate(type, key, details, disposition);
	}

	/** The last event in fold order at the frontier instant (traceability only; T is the identity). */
	static RecordedEvent progressPoint(Collection<RecordedEvent> events, Instant frontier) {
		return events.stream()
			.filter(e -> e.occurredAt().equals(frontier))
			.max(RecordedEvent.FOLD_ORDER)
			.orElseThrow();
	}

	private static Map<RecordedEvent, UUID> idsByEvent(Collection<IdentifiedEvent> events) {
		Map<RecordedEvent, UUID> ids = new HashMap<>();
		for (IdentifiedEvent e : events) {
			UUID previous = ids.putIfAbsent(e.event(), e.id());
			if (previous != null && !previous.equals(e.id())) {
				throw new IllegalArgumentException("Two stored events " + previous + " and " + e.id()
						+ " have the same natural key; the event log violates uq_events_natural");
			}
		}
		return ids;
	}

}
