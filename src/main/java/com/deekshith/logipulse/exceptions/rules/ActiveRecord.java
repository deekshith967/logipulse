package com.deekshith.logipulse.exceptions.rules;

import java.util.Objects;
import java.util.UUID;

/**
 * An existing OPEN or ACKNOWLEDGED exception record of the shipment, as input to evaluation.
 * {@code conditionCleared} is true if condition_cleared_at is already set (it is set once and never again).
 */
public record ActiveRecord(UUID id, ExceptionType type, String detectionKey, boolean conditionCleared) {

	public ActiveRecord {
		Objects.requireNonNull(id, "id");
		Objects.requireNonNull(type, "type");
		Objects.requireNonNull(detectionKey, "detectionKey");
	}

}
