package com.deekshith.logipulse.shipment.state;

import java.util.Objects;

/**
 * The Step 0 shipment state-transition table, encoded exactly. Pure function, no I/O.
 *
 * <pre>
 * Current state     | ETA_UPDATED | LABEL_CREATED   | PICKED_UP    | Movement     | OUT_FOR_DELIVERY  | DELIVERY_ATTEMPTED | EXCEPTION   | RETURN_INITIATED | DELIVERED                   | RETURNED
 * PENDING           | stays       | → LABEL_CREATED | → IN_TRANSIT | → IN_TRANSIT | → OUT_FOR_DELIVERY  | → DELIVERY_FAILED  | → EXCEPTION | → RETURNING      | → DELIVERED                 | → RETURNED
 * LABEL_CREATED     | stays       | stays           | → IN_TRANSIT | → IN_TRANSIT | → OUT_FOR_DELIVERY  | → DELIVERY_FAILED  | → EXCEPTION | → RETURNING      | → DELIVERED                 | → RETURNED
 * IN_TRANSIT        | stays       | X               | stays        | stays        | → OUT_FOR_DELIVERY  | → DELIVERY_FAILED  | → EXCEPTION | → RETURNING      | → DELIVERED                 | → RETURNED
 * OUT_FOR_DELIVERY  | stays       | X               | X            | → IN_TRANSIT | stays               | → DELIVERY_FAILED  | → EXCEPTION | → RETURNING      | → DELIVERED                 | → RETURNED
 * DELIVERY_FAILED   | stays       | X               | X            | → IN_TRANSIT | → OUT_FOR_DELIVERY  | stays              | → EXCEPTION | → RETURNING      | → DELIVERED                 | → RETURNED
 * EXCEPTION         | stays       | X               | → resume     | → resume     | → OUT_FOR_DELIVERY* | → DELIVERY_FAILED* | stays       | → RETURNING      | → DELIVERED*                | → RETURNED
 * RETURNING         | stays       | X               | X            | stays        | stays               | stays              | → EXCEPTION | stays            | X (DELIVERED_DURING_RETURN) | → RETURNED
 * DELIVERED / RETURNED / CANCELLED | X | X | X | X | X | X | X | X | stays if DELIVERED, else X | stays if RETURNED, else X
 * </pre>
 *
 * resume = IN_TRANSIT, or RETURNING if returnInitiated. In the EXCEPTION row with returnInitiated:
 * OUT_FOR_DELIVERY* and DELIVERY_FAILED* become RETURNING, DELIVERED* is X (DELIVERED_DURING_RETURN).
 * <p>
 * Implementation decision (approved): X in a terminal row is reported as {@code AFTER_TERMINAL};
 * other X cells as {@code INVALID_TRANSITION}, except the DELIVERED_DURING_RETURN cases.
 */
public final class TransitionTable {

	private TransitionTable() {
	}

	/** Result of one table lookup: either applied (to {@code target}, possibly unchanged) or rejected. */
	public record Transition(ShipmentState target, AnomalyKind rejection) {

		static Transition to(ShipmentState target) {
			return new Transition(Objects.requireNonNull(target), null);
		}

		static Transition rejected(AnomalyKind kind) {
			return new Transition(null, Objects.requireNonNull(kind));
		}

		public boolean applied() {
			return rejection == null;
		}

	}

	public static Transition step(ShipmentState current, boolean returnInitiated, EventType event) {
		Objects.requireNonNull(current, "current");
		Objects.requireNonNull(event, "event");
		if (current.isTerminal()) {
			return terminal(current, event);
		}
		return switch (current) {
			case PENDING -> fromPendingOrLabelCreated(current, event);
			case LABEL_CREATED -> fromPendingOrLabelCreated(current, event);
			case IN_TRANSIT -> fromInTransit(current, event);
			case OUT_FOR_DELIVERY -> fromOutForDelivery(current, event);
			case DELIVERY_FAILED -> fromDeliveryFailed(current, event);
			case EXCEPTION -> fromException(current, returnInitiated, event);
			case RETURNING -> fromReturning(current, event);
			case DELIVERED, RETURNED, CANCELLED -> throw new IllegalStateException("unreachable: terminal handled above");
		};
	}

	/** PENDING and LABEL_CREATED rows differ only in the LABEL_CREATED column. */
	private static Transition fromPendingOrLabelCreated(ShipmentState current, EventType event) {
		return switch (event) {
			case ETA_UPDATED -> stays(current);
			case LABEL_CREATED -> current == ShipmentState.PENDING ? Transition.to(ShipmentState.LABEL_CREATED) : stays(current);
			case PICKED_UP, ARRIVED_AT_FACILITY, DEPARTED_FACILITY, IN_TRANSIT -> Transition.to(ShipmentState.IN_TRANSIT);
			case OUT_FOR_DELIVERY -> Transition.to(ShipmentState.OUT_FOR_DELIVERY);
			case DELIVERY_ATTEMPTED -> Transition.to(ShipmentState.DELIVERY_FAILED);
			case EXCEPTION -> Transition.to(ShipmentState.EXCEPTION);
			case RETURN_INITIATED -> Transition.to(ShipmentState.RETURNING);
			case DELIVERED -> Transition.to(ShipmentState.DELIVERED);
			case RETURNED -> Transition.to(ShipmentState.RETURNED);
		};
	}

	private static Transition fromInTransit(ShipmentState current, EventType event) {
		return switch (event) {
			case ETA_UPDATED -> stays(current);
			case LABEL_CREATED -> invalid();
			case PICKED_UP, ARRIVED_AT_FACILITY, DEPARTED_FACILITY, IN_TRANSIT -> stays(current);
			case OUT_FOR_DELIVERY -> Transition.to(ShipmentState.OUT_FOR_DELIVERY);
			case DELIVERY_ATTEMPTED -> Transition.to(ShipmentState.DELIVERY_FAILED);
			case EXCEPTION -> Transition.to(ShipmentState.EXCEPTION);
			case RETURN_INITIATED -> Transition.to(ShipmentState.RETURNING);
			case DELIVERED -> Transition.to(ShipmentState.DELIVERED);
			case RETURNED -> Transition.to(ShipmentState.RETURNED);
		};
	}

	private static Transition fromOutForDelivery(ShipmentState current, EventType event) {
		return switch (event) {
			case ETA_UPDATED -> stays(current);
			case LABEL_CREATED, PICKED_UP -> invalid();
			case ARRIVED_AT_FACILITY, DEPARTED_FACILITY, IN_TRANSIT -> Transition.to(ShipmentState.IN_TRANSIT);
			case OUT_FOR_DELIVERY -> stays(current);
			case DELIVERY_ATTEMPTED -> Transition.to(ShipmentState.DELIVERY_FAILED);
			case EXCEPTION -> Transition.to(ShipmentState.EXCEPTION);
			case RETURN_INITIATED -> Transition.to(ShipmentState.RETURNING);
			case DELIVERED -> Transition.to(ShipmentState.DELIVERED);
			case RETURNED -> Transition.to(ShipmentState.RETURNED);
		};
	}

	private static Transition fromDeliveryFailed(ShipmentState current, EventType event) {
		return switch (event) {
			case ETA_UPDATED -> stays(current);
			case LABEL_CREATED, PICKED_UP -> invalid();
			case ARRIVED_AT_FACILITY, DEPARTED_FACILITY, IN_TRANSIT -> Transition.to(ShipmentState.IN_TRANSIT);
			case OUT_FOR_DELIVERY -> Transition.to(ShipmentState.OUT_FOR_DELIVERY);
			case DELIVERY_ATTEMPTED -> stays(current);
			case EXCEPTION -> Transition.to(ShipmentState.EXCEPTION);
			case RETURN_INITIATED -> Transition.to(ShipmentState.RETURNING);
			case DELIVERED -> Transition.to(ShipmentState.DELIVERED);
			case RETURNED -> Transition.to(ShipmentState.RETURNED);
		};
	}

	private static Transition fromException(ShipmentState current, boolean returnInitiated, EventType event) {
		ShipmentState resume = returnInitiated ? ShipmentState.RETURNING : ShipmentState.IN_TRANSIT;
		return switch (event) {
			case ETA_UPDATED -> stays(current);
			case LABEL_CREATED -> invalid();
			case PICKED_UP, ARRIVED_AT_FACILITY, DEPARTED_FACILITY, IN_TRANSIT -> Transition.to(resume);
			case OUT_FOR_DELIVERY -> Transition.to(returnInitiated ? ShipmentState.RETURNING : ShipmentState.OUT_FOR_DELIVERY);
			case DELIVERY_ATTEMPTED -> Transition.to(returnInitiated ? ShipmentState.RETURNING : ShipmentState.DELIVERY_FAILED);
			case EXCEPTION -> stays(current);
			case RETURN_INITIATED -> Transition.to(ShipmentState.RETURNING);
			case DELIVERED -> returnInitiated ? Transition.rejected(AnomalyKind.DELIVERED_DURING_RETURN)
					: Transition.to(ShipmentState.DELIVERED);
			case RETURNED -> Transition.to(ShipmentState.RETURNED);
		};
	}

	private static Transition fromReturning(ShipmentState current, EventType event) {
		return switch (event) {
			case ETA_UPDATED -> stays(current);
			case LABEL_CREATED, PICKED_UP -> invalid();
			case ARRIVED_AT_FACILITY, DEPARTED_FACILITY, IN_TRANSIT -> stays(current);
			case OUT_FOR_DELIVERY, DELIVERY_ATTEMPTED -> stays(current);
			case EXCEPTION -> Transition.to(ShipmentState.EXCEPTION);
			case RETURN_INITIATED -> stays(current);
			case DELIVERED -> Transition.rejected(AnomalyKind.DELIVERED_DURING_RETURN);
			case RETURNED -> Transition.to(ShipmentState.RETURNED);
		};
	}

	private static Transition terminal(ShipmentState current, EventType event) {
		if (current == ShipmentState.DELIVERED && event == EventType.DELIVERED) {
			return stays(current);
		}
		if (current == ShipmentState.RETURNED && event == EventType.RETURNED) {
			return stays(current);
		}
		return Transition.rejected(AnomalyKind.AFTER_TERMINAL);
	}

	private static Transition stays(ShipmentState current) {
		return Transition.to(current);
	}

	private static Transition invalid() {
		return Transition.rejected(AnomalyKind.INVALID_TRANSITION);
	}

}
