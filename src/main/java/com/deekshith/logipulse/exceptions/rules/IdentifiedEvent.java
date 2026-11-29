package com.deekshith.logipulse.exceptions.rules;

import com.deekshith.logipulse.shipment.state.RecordedEvent;
import java.util.Objects;
import java.util.UUID;

/**
 * A stored event with its id. The id is used only to identify ANOMALY records and progress points;
 * it never influences ordering or derivation.
 */
public record IdentifiedEvent(UUID id, RecordedEvent event) {

	public IdentifiedEvent {
		Objects.requireNonNull(id, "id");
		Objects.requireNonNull(event, "event");
	}

}
