package com.deekshith.logipulse.event;

import com.deekshith.logipulse.shipment.ShipmentReadService;
import com.deekshith.logipulse.shipment.ShipmentView;
import com.deekshith.logipulse.shipment.state.RecordedEvent;
import com.deekshith.logipulse.shipment.state.ShipmentProjection;
import com.deekshith.logipulse.shipment.state.ShipmentState;
import com.deekshith.logipulse.shipment.state.ShipmentStateMachine;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Historical shipment state: the projection re-derived from the immutable event log as of an instant.
 * <p>
 * Read-only (read-only transaction, no writes anywhere). The shipment is looked up tenant-scoped (another
 * tenant's ref is indistinguishable from an unknown one); payloads are re-canonicalized and verified
 * against payload_sha256 exactly as for the timeline and ingestion; the state is
 * {@link ShipmentStateMachine#deriveAsOf}, i.e. the Step 5 state machine on the events with
 * {@code occurred_at <= asOf}. Event-time semantics: an event received later but occurring by asOf is
 * included, so replay answers "what was the state at asOf, given everything known now".
 */
@Service
public class ShipmentReplayService {

	private final ShipmentReadService shipments;

	private final EventRepository events;

	ShipmentReplayService(ShipmentReadService shipments, EventRepository events) {
		this.shipments = shipments;
		this.events = events;
	}

	/**
	 * @param eventCount distinct events with occurred_at <= asOf (the ones replayed)
	 * @param ignoredEventCount of those, events not applied (invalid transitions, unknown types)
	 * @param totalEventCount all stored events of the shipment
	 * @param eventsAfterAsOf stored events with occurred_at > asOf (excluded)
	 */
	public record HistoricalState(UUID shipmentId, String shipmentRef, Instant asOf, ShipmentState state, Instant stateSince,
			Instant expectedDeliveryAt, Instant firstOccurredAt, Instant lastOccurredAt, int eventCount, int ignoredEventCount,
			int totalEventCount, int eventsAfterAsOf) {
	}

	@Transactional(readOnly = true)
	public HistoricalState stateAsOf(UUID tenantId, String shipmentRef, Instant asOf) {
		ShipmentView shipment = shipments.get(tenantId, shipmentRef);
		List<RecordedEvent> stored = events.readForShipment(tenantId, shipment.shipmentId())
			.stream()
			.map(EventRepository.StoredEvent::recorded)
			.toList();
		ShipmentProjection p = ShipmentStateMachine.deriveAsOf(stored, asOf);
		return new HistoricalState(shipment.shipmentId(), shipment.shipmentRef(), asOf, p.state(), p.stateSince(),
				p.expectedDeliveryAt(), p.firstOccurredAt(), p.lastOccurredAt(), p.eventCount(), p.ignoredEventCount(),
				stored.size(), stored.size() - p.eventCount());
	}

}
