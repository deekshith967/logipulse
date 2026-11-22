package com.deekshith.logipulse.shipment.state;

import com.deekshith.logipulse.shipment.state.ShipmentProjection.Anomaly;
import com.deekshith.logipulse.shipment.state.TransitionTable.Transition;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Optional;

/**
 * Derives a shipment's projection purely from its set of events. Pure Java: no Spring, JPA, HTTP,
 * clock or I/O. The result depends only on the set of events, never on their arrival order,
 * received_at, ids or duplicates.
 * <ol>
 * <li>Sort by {@link RecordedEvent#FOLD_ORDER}; collapse events with an identical key (same fact).</li>
 * <li>Fold from PENDING with {@link TransitionTable#step}. Unknown types and X cells are not applied
 * and are reported as anomalies; the event stays in the immutable log.</li>
 * <li>state_since moves only when the state actually changes; a "stays" never moves it.</li>
 * <li>returnInitiated becomes true when a RETURN_INITIATED is applied, and never resets.</li>
 * <li>ETA: an event may set or clear it only if it is applied and the state both before and after it
 * is non-terminal. So the ETA is frozen at its value immediately before the first terminal
 * transition: neither the event entering the terminal state nor any later event (including a
 * same-terminal "stays") changes it. Absent field: no change; explicit null: clear; invalid stored
 * value: no change plus an INVALID_ESTIMATED_DELIVERY anomaly (the event still applies).</li>
 * <li>first/last occurred_at cover every event, including ignored and unknown ones.</li>
 * </ol>
 */
public final class ShipmentStateMachine {

	private ShipmentStateMachine() {
	}

	public static ShipmentProjection derive(Collection<RecordedEvent> events) {
		List<RecordedEvent> ordered = sortedDistinct(events);

		ShipmentState state = ShipmentState.PENDING;
		Instant stateSince = null;
		boolean returnInitiated = false;
		Instant eta = null;
		int ignored = 0;
		List<Anomaly> anomalies = new ArrayList<>();

		for (RecordedEvent event : ordered) {
			Optional<EventType> type = EventType.of(event.eventType());
			if (type.isEmpty()) {
				anomalies.add(anomaly(AnomalyKind.UNKNOWN_EVENT_TYPE, event, state));
				ignored++;
				continue;
			}
			Transition transition = TransitionTable.step(state, returnInitiated, type.get());
			if (!transition.applied()) {
				anomalies.add(anomaly(transition.rejection(), event, state));
				ignored++;
				continue;
			}
			ShipmentState before = state;
			ShipmentState after = transition.target();

			if (!before.isTerminal() && !after.isTerminal()) {
				EstimatedDelivery estimate = EstimatedDelivery.read(event.canonicalPayload());
				switch (estimate.kind()) {
					case SET -> eta = estimate.value();
					case CLEAR -> eta = null;
					case INVALID -> anomalies.add(anomaly(AnomalyKind.INVALID_ESTIMATED_DELIVERY, event, before));
					case ABSENT -> {
					}
				}
			}
			if (after != before) {
				stateSince = event.occurredAt();
			}
			if (type.get() == EventType.RETURN_INITIATED) {
				returnInitiated = true;
			}
			state = after;
		}

		Instant first = ordered.isEmpty() ? null : ordered.get(0).occurredAt();
		Instant last = ordered.isEmpty() ? null : ordered.get(ordered.size() - 1).occurredAt();
		return new ShipmentProjection(state, stateSince, eta, first, last, ordered.size(), ignored, returnInitiated,
				anomalies);
	}

	/**
	 * Historical replay: the projection derived from exactly the events whose {@code occurred_at <= asOf}
	 * (inclusive; event time, not receipt time, so late-arriving events that occurred by {@code asOf} are
	 * included). Same fold order, transition table and ETA rules as {@link #derive}: it is {@code derive}
	 * applied to the filtered set. Before the first event the result is PENDING with no events.
	 */
	public static ShipmentProjection deriveAsOf(Collection<RecordedEvent> events, Instant asOf) {
		java.util.Objects.requireNonNull(asOf, "asOf");
		return derive(events.stream().filter(e -> !e.occurredAt().isAfter(asOf)).toList());
	}

	static List<RecordedEvent> sortedDistinct(Collection<RecordedEvent> events) {
		List<RecordedEvent> sorted = new ArrayList<>(events);
		sorted.sort(RecordedEvent.FOLD_ORDER);
		List<RecordedEvent> distinct = new ArrayList<>(sorted.size());
		for (RecordedEvent event : sorted) {
			if (distinct.isEmpty() || RecordedEvent.FOLD_ORDER.compare(distinct.get(distinct.size() - 1), event) != 0) {
				distinct.add(event);
			}
		}
		return distinct;
	}

	private static Anomaly anomaly(AnomalyKind kind, RecordedEvent event, ShipmentState before) {
		return new Anomaly(kind, event, before);
	}

}
