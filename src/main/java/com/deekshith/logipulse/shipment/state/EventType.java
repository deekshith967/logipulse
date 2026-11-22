package com.deekshith.logipulse.shipment.state;

import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * Supported tracking event types (columns of the Step 0 transition table; the "Movement" column is
 * {@link #ARRIVED_AT_FACILITY}, {@link #DEPARTED_FACILITY} and {@link #IN_TRANSIT}).
 * <p>
 * {@code rank} and {@code tieBreak} are Step 5 implementation decisions, not part of the Step 0
 * table. They only matter for events with an identical {@code occurred_at}: lower rank is applied
 * first, then lower tieBreak. They are explicit constants on purpose: {@link #ordinal()} must never
 * be used for ordering, because reordering these constants would then silently re-derive history.
 * Changing a value is a deliberate, versioned change that requires recomputing projections.
 */
public enum EventType {

	ETA_UPDATED(5, 0),
	LABEL_CREATED(10, 1),
	PICKED_UP(20, 2),
	ARRIVED_AT_FACILITY(30, 3),
	DEPARTED_FACILITY(30, 4),
	IN_TRANSIT(30, 5),
	OUT_FOR_DELIVERY(40, 6),
	DELIVERY_ATTEMPTED(50, 7),
	EXCEPTION(60, 8),
	DELIVERED(70, 9),
	RETURN_INITIATED(80, 10),
	RETURNED(90, 11);

	/** Rank used to sort stored events whose type is not (or no longer) supported: after all known types. */
	public static final int UNKNOWN_RANK = 1000;

	/** Tie-break used for unknown types; they are further ordered by their raw type name. */
	public static final int UNKNOWN_TIE_BREAK = Integer.MAX_VALUE;

	private static final Map<String, EventType> BY_NAME = Arrays.stream(values())
		.collect(Collectors.toUnmodifiableMap(Enum::name, Function.identity()));

	private final int rank;

	private final int tieBreak;

	EventType(int rank, int tieBreak) {
		this.rank = rank;
		this.tieBreak = tieBreak;
	}

	public int rank() {
		return rank;
	}

	public int tieBreak() {
		return tieBreak;
	}

	public boolean isMovement() {
		return this == ARRIVED_AT_FACILITY || this == DEPARTED_FACILITY || this == IN_TRANSIT;
	}

	public static Optional<EventType> of(String name) {
		return Optional.ofNullable(name == null ? null : BY_NAME.get(name));
	}

	/** Supported type names, in tie-break order, for error messages. */
	public static List<String> names() {
		return Arrays.stream(values()).map(Enum::name).toList();
	}

}
