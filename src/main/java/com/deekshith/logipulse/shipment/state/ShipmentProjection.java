package com.deekshith.logipulse.shipment.state;

import java.time.Instant;
import java.util.List;

/**
 * Everything derived from a shipment's event set.
 *
 * @param state current state
 * @param stateSince occurred_at of the event that last changed the state; null only for PENDING
 * @param expectedDeliveryAt ETA, frozen at its value immediately before the first terminal transition
 * @param firstOccurredAt earliest occurred_at over all events (including ignored and unknown ones)
 * @param lastOccurredAt latest occurred_at over all events (including ignored and unknown ones)
 * @param eventCount number of distinct events
 * @param ignoredEventCount events not applied to the state (X cells and unknown types)
 * @param returnInitiated whether a RETURN_INITIATED event was applied
 * @param anomalies every anomaly, in fold order
 */
public record ShipmentProjection(ShipmentState state, Instant stateSince, Instant expectedDeliveryAt,
		Instant firstOccurredAt, Instant lastOccurredAt, int eventCount, int ignoredEventCount, boolean returnInitiated,
		List<Anomaly> anomalies) {

	public ShipmentProjection {
		anomalies = List.copyOf(anomalies);
	}

	/** One anomaly. Identifies the event by its fold key fields, never by id. */
	public record Anomaly(AnomalyKind kind, String eventType, Instant occurredAt, String location,
			ShipmentState stateBefore) {
	}

}
