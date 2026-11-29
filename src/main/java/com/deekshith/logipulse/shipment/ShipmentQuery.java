package com.deekshith.logipulse.shipment;

import com.deekshith.logipulse.shipment.state.ShipmentState;
import java.time.Instant;
import java.util.Objects;

/**
 * A validated shipment listing query. Time ranges are half-open: {@code from <= value < to}.
 * Sorting is always completed by {@code shipment_ref} (unique per tenant), so pages are deterministic.
 */
public record ShipmentQuery(ShipmentState state, String shipmentRef, Instant createdFrom, Instant createdTo,
		Instant updatedFrom, Instant updatedTo, SortField sortField, boolean descending, int page, int size) {

	public static final int DEFAULT_SIZE = 20;

	public static final int MAX_SIZE = 100;

	/** Whitelisted sort fields; the SQL fragments are constants, never derived from input. */
	public enum SortField {

		createdAt("s.created_at", false),
		updatedAt("s.updated_at", false),
		stateSince("s.state_since", true),
		lastOccurredAt("s.last_occurred_at", true),
		expectedDeliveryAt("s.expected_delivery_at", true),
		shipmentRef("s.shipment_ref COLLATE \"C\"", false);

		final String column;

		final boolean nullable;

		SortField(String column, boolean nullable) {
			this.column = column;
			this.nullable = nullable;
		}

	}

	public ShipmentQuery {
		Objects.requireNonNull(sortField, "sortField");
		if (page < 0) {
			throw new IllegalArgumentException("page must be >= 0");
		}
		if (size < 1 || size > MAX_SIZE) {
			throw new IllegalArgumentException("size must be between 1 and " + MAX_SIZE);
		}
	}

	long offset() {
		return (long) page * size;
	}

}
