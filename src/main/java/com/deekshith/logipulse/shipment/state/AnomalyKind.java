package com.deekshith.logipulse.shipment.state;

/** Why a stored event was not (fully) used during derivation. Events themselves are never altered. */
public enum AnomalyKind {

	/** An "X" cell in a non-terminal row. The event is not applied. */
	INVALID_TRANSITION,

	/** Any event other than the matching terminal event, in a terminal state. Not applied. */
	AFTER_TERMINAL,

	/** DELIVERED while RETURNING, or while in EXCEPTION after a return was initiated. Not applied. */
	DELIVERED_DURING_RETURN,

	/** The stored event type is not supported. Not applied. */
	UNKNOWN_EVENT_TYPE,

	/**
	 * An applied event carried an invalid estimatedDeliveryAt (legacy data only; ingestion rejects it).
	 * The event is still applied to the state, so this does not count as an ignored event.
	 */
	INVALID_ESTIMATED_DELIVERY;

	/** True if the event was skipped for state derivation (counted in ignored_event_count). */
	public boolean eventIgnored() {
		return this != INVALID_ESTIMATED_DELIVERY;
	}

}
