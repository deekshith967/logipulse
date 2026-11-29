package com.deekshith.logipulse.shipment.state;

/**
 * Shipment states (rows of the Step 0 transition table). {@link #PENDING} is the initial state.
 * {@link #CANCELLED} is a reserved terminal state: no event leads to it (approved option (a)), so
 * derivation never produces it, but it is handled as terminal wherever it appears.
 */
public enum ShipmentState {

	PENDING(false),
	LABEL_CREATED(false),
	IN_TRANSIT(false),
	OUT_FOR_DELIVERY(false),
	DELIVERY_FAILED(false),
	EXCEPTION(false),
	RETURNING(false),
	DELIVERED(true),
	RETURNED(true),
	CANCELLED(true);

	private final boolean terminal;

	ShipmentState(boolean terminal) {
		this.terminal = terminal;
	}

	public boolean isTerminal() {
		return terminal;
	}

}
