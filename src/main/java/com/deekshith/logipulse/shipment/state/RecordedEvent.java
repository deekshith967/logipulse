package com.deekshith.logipulse.shipment.state;

import java.time.Instant;
import java.util.Comparator;
import java.util.Objects;

/**
 * A stored event as seen by the state machine. {@code eventType} is the raw stored string, so events
 * of unknown (legacy or forward-version) types can still be represented and ordered.
 * {@code canonicalPayload} must be canonical JSON text (see CanonicalJson).
 * <p>
 * Deliberately carries no id and no received_at: neither may influence derivation.
 */
public record RecordedEvent(String eventType, Instant occurredAt, String location, String canonicalPayload) {

	/**
	 * The agreed fold order: (occurred_at, rank, type tie-break, location nulls first, canonical
	 * payload text), all ascending; strings compared by {@link String#compareTo} (UTF-16 code units),
	 * independent of locale and database collation. A final comparison of the raw type name only
	 * separates distinct unknown types (for known types rank + tie-break already identify the type).
	 * Two events comparing equal are the same fact (this key equals the natural duplicate key).
	 */
	public static final Comparator<RecordedEvent> FOLD_ORDER = Comparator.comparing(RecordedEvent::occurredAt)
		.thenComparingInt(RecordedEvent::rank)
		.thenComparingInt(RecordedEvent::tieBreak)
		.thenComparing(RecordedEvent::location, Comparator.nullsFirst(Comparator.<String>naturalOrder()))
		.thenComparing(RecordedEvent::canonicalPayload)
		.thenComparing(RecordedEvent::eventType);

	public RecordedEvent {
		Objects.requireNonNull(eventType, "eventType");
		Objects.requireNonNull(occurredAt, "occurredAt");
		Objects.requireNonNull(canonicalPayload, "canonicalPayload");
	}

	int rank() {
		return EventType.of(eventType).map(EventType::rank).orElse(EventType.UNKNOWN_RANK);
	}

	int tieBreak() {
		return EventType.of(eventType).map(EventType::tieBreak).orElse(EventType.UNKNOWN_TIE_BREAK);
	}

}
