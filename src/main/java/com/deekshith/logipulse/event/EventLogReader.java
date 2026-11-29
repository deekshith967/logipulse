package com.deekshith.logipulse.event;

import com.deekshith.logipulse.shipment.state.RecordedEvent;
import java.util.List;
import java.util.UUID;
import org.springframework.stereotype.Component;

/**
 * Read-only access to a shipment's immutable event log, with ids, for other features (the exception
 * worker). Payloads are re-canonicalized and verified against payload_sha256 (StoredEventIntegrityException
 * on mismatch). Runs in the caller's transaction. Unordered: callers order with RecordedEvent.FOLD_ORDER.
 */
@Component
public class EventLogReader {

	private final EventRepository events;

	EventLogReader(EventRepository events) {
		this.events = events;
	}

	public record LoggedEvent(UUID id, RecordedEvent event) {
	}

	public List<LoggedEvent> read(UUID tenantId, UUID shipmentId) {
		return events.readForShipment(tenantId, shipmentId).stream().map(e -> new LoggedEvent(e.id(), e.recorded())).toList();
	}

}
