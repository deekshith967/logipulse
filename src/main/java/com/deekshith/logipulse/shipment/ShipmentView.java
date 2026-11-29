package com.deekshith.logipulse.shipment;

import com.deekshith.logipulse.shipment.state.ShipmentState;
import java.time.Instant;
import java.util.UUID;

/**
 * Read model of one shipment: exactly the persisted projection columns written by ingestion
 * (ShipmentStateMachine). Never re-derived on read. Contains no tenant id.
 */
public record ShipmentView(UUID shipmentId, String shipmentRef, ShipmentState state, Instant stateSince,
		Instant expectedDeliveryAt, Instant firstOccurredAt, Instant lastOccurredAt, int eventCount, int ignoredEventCount,
		Instant createdAt, Instant updatedAt) {
}
