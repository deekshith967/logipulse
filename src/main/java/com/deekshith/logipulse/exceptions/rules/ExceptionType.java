package com.deekshith.logipulse.exceptions.rules;

/** Kinds of exception records. STALLED and LATE allow one active record per shipment; ANOMALY one per event. */
public enum ExceptionType {

	/** No tracking progress (frontier instant) for longer than the state's threshold. */
	STALLED,

	/** The expected delivery time plus grace has passed without delivery. */
	LATE,

	/** A stored event the state machine did not (fully) use. One record per stored event, for its lifetime. */
	ANOMALY;

	/** True for types limited to one OPEN/ACKNOWLEDGED record per shipment. */
	public boolean singleActivePerShipment() {
		return this != ANOMALY;
	}

}
