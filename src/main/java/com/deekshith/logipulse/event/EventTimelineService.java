package com.deekshith.logipulse.event;

import com.deekshith.logipulse.shipment.ShipmentReadService;
import com.deekshith.logipulse.shipment.ShipmentView;
import com.deekshith.logipulse.shipment.state.RecordedEvent;
import com.fasterxml.jackson.annotation.JsonRawValue;
import java.time.Instant;
import java.util.Comparator;
import java.util.List;
import java.util.UUID;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * The immutable event timeline of one shipment of the authenticated tenant, in the agreed fold order
 * ({@link RecordedEvent#FOLD_ORDER}: occurred_at, rank, tie-break, location nulls first, canonical
 * payload). received_at and the event id are returned but never used for ordering. This is a pure
 * read: it does not derive or annotate state.
 */
@Service
public class EventTimelineService {

	private final ShipmentReadService shipments;

	private final EventRepository events;

	EventTimelineService(ShipmentReadService shipments, EventRepository events) {
		this.shipments = shipments;
		this.events = events;
	}

	/** {@code payload} is the stored canonical JSON, emitted verbatim (it matches {@code payloadSha256}). */
	public record TimelineEvent(UUID eventId, String eventType, Instant occurredAt, String location,
			@JsonRawValue String payload, String payloadSha256, Instant receivedAt) {
	}

	public record Timeline(UUID shipmentId, String shipmentRef, int eventCount, List<TimelineEvent> events) {
	}

	@Transactional(readOnly = true)
	public Timeline timeline(UUID tenantId, String shipmentRef) {
		ShipmentView shipment = shipments.get(tenantId, shipmentRef);
		List<TimelineEvent> ordered = events.readForShipment(tenantId, shipment.shipmentId())
			.stream()
			.sorted(Comparator.comparing(EventRepository.StoredEvent::recorded, RecordedEvent.FOLD_ORDER))
			.map(e -> new TimelineEvent(e.id(), e.recorded().eventType(), e.recorded().occurredAt(), e.recorded().location(),
					e.recorded().canonicalPayload(), e.payloadSha256Hex(), e.receivedAt()))
			.toList();
		return new Timeline(shipment.shipmentId(), shipment.shipmentRef(), ordered.size(), ordered);
	}

}
