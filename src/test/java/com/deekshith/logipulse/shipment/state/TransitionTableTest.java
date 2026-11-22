package com.deekshith.logipulse.shipment.state;

import static org.assertj.core.api.Assertions.assertThat;

import com.deekshith.logipulse.shipment.state.TransitionTable.Transition;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;

/** Plain unit tests: every cell of the Step 0 table against the literal oracle. */
class TransitionTableTest {

	@Test
	void everyCellMatchesTheStepZeroTableForBothReturnFlagValues() {
		List<String> mismatches = new ArrayList<>();
		int checked = 0;
		for (ShipmentState state : ShipmentState.values()) {
			for (boolean returnInitiated : new boolean[] { false, true }) {
				for (EventType type : EventType.values()) {
					StepZeroTable.Expected expected = StepZeroTable.expected(state, returnInitiated, type);
					Transition actual = TransitionTable.step(state, returnInitiated, type);
					checked++;
					if (actual.applied() != (expected.rejection() == null)
							|| (actual.applied() ? actual.target() != expected.target() : actual.rejection() != expected.rejection())) {
						mismatches.add(state + "/" + type + "/returnInitiated=" + returnInitiated + ": expected " + expected
								+ " but was " + actual);
					}
				}
			}
		}
		assertThat(checked).isEqualTo(10 * 2 * 12);
		assertThat(mismatches).isEmpty();
	}

	@Test
	void oracleCoversEveryStateAndColumnOfTheOriginalTable() {
		for (ShipmentState state : ShipmentState.values()) {
			for (EventType type : EventType.values()) {
				assertThat(StepZeroTable.cell(state, type)).as(state + "/" + type).isNotBlank();
			}
		}
		assertThat(Arrays.stream(EventType.values()).map(StepZeroTable::column).collect(Collectors.toSet()))
			.containsExactlyInAnyOrderElementsOf(StepZeroTable.COLUMNS);
	}

	@Test
	void exceptionRowWithoutReturn() {
		boolean ri = false;
		assertStays(ShipmentState.EXCEPTION, ri, EventType.ETA_UPDATED);
		assertRejected(ShipmentState.EXCEPTION, ri, EventType.LABEL_CREATED, AnomalyKind.INVALID_TRANSITION);
		for (EventType t : List.of(EventType.PICKED_UP, EventType.ARRIVED_AT_FACILITY, EventType.DEPARTED_FACILITY, EventType.IN_TRANSIT)) {
			assertTo(ShipmentState.EXCEPTION, ri, t, ShipmentState.IN_TRANSIT);
		}
		assertTo(ShipmentState.EXCEPTION, ri, EventType.OUT_FOR_DELIVERY, ShipmentState.OUT_FOR_DELIVERY);
		assertTo(ShipmentState.EXCEPTION, ri, EventType.DELIVERY_ATTEMPTED, ShipmentState.DELIVERY_FAILED);
		assertStays(ShipmentState.EXCEPTION, ri, EventType.EXCEPTION);
		assertTo(ShipmentState.EXCEPTION, ri, EventType.RETURN_INITIATED, ShipmentState.RETURNING);
		assertTo(ShipmentState.EXCEPTION, ri, EventType.DELIVERED, ShipmentState.DELIVERED);
		assertTo(ShipmentState.EXCEPTION, ri, EventType.RETURNED, ShipmentState.RETURNED);
	}

	@Test
	void exceptionRowAfterReturnInitiated() {
		boolean ri = true;
		assertStays(ShipmentState.EXCEPTION, ri, EventType.ETA_UPDATED);
		assertRejected(ShipmentState.EXCEPTION, ri, EventType.LABEL_CREATED, AnomalyKind.INVALID_TRANSITION);
		for (EventType t : List.of(EventType.PICKED_UP, EventType.ARRIVED_AT_FACILITY, EventType.DEPARTED_FACILITY, EventType.IN_TRANSIT)) {
			assertTo(ShipmentState.EXCEPTION, ri, t, ShipmentState.RETURNING);
		}
		assertTo(ShipmentState.EXCEPTION, ri, EventType.OUT_FOR_DELIVERY, ShipmentState.RETURNING);
		assertTo(ShipmentState.EXCEPTION, ri, EventType.DELIVERY_ATTEMPTED, ShipmentState.RETURNING);
		assertStays(ShipmentState.EXCEPTION, ri, EventType.EXCEPTION);
		assertTo(ShipmentState.EXCEPTION, ri, EventType.RETURN_INITIATED, ShipmentState.RETURNING);
		assertRejected(ShipmentState.EXCEPTION, ri, EventType.DELIVERED, AnomalyKind.DELIVERED_DURING_RETURN);
		assertTo(ShipmentState.EXCEPTION, ri, EventType.RETURNED, ShipmentState.RETURNED);
	}

	@Test
	void returningRow() {
		for (boolean ri : new boolean[] { false, true }) {
			assertRejected(ShipmentState.RETURNING, ri, EventType.LABEL_CREATED, AnomalyKind.INVALID_TRANSITION);
			assertRejected(ShipmentState.RETURNING, ri, EventType.PICKED_UP, AnomalyKind.INVALID_TRANSITION);
			for (EventType t : List.of(EventType.ETA_UPDATED, EventType.ARRIVED_AT_FACILITY, EventType.DEPARTED_FACILITY,
					EventType.IN_TRANSIT, EventType.OUT_FOR_DELIVERY, EventType.DELIVERY_ATTEMPTED, EventType.RETURN_INITIATED)) {
				assertStays(ShipmentState.RETURNING, ri, t);
			}
			assertTo(ShipmentState.RETURNING, ri, EventType.EXCEPTION, ShipmentState.EXCEPTION);
			assertRejected(ShipmentState.RETURNING, ri, EventType.DELIVERED, AnomalyKind.DELIVERED_DURING_RETURN);
			assertTo(ShipmentState.RETURNING, ri, EventType.RETURNED, ShipmentState.RETURNED);
		}
	}

	@Test
	void allTerminalStateCombinations() {
		for (ShipmentState terminal : List.of(ShipmentState.DELIVERED, ShipmentState.RETURNED, ShipmentState.CANCELLED)) {
			for (boolean ri : new boolean[] { false, true }) {
				for (EventType type : EventType.values()) {
					boolean sameTerminal = (terminal == ShipmentState.DELIVERED && type == EventType.DELIVERED)
							|| (terminal == ShipmentState.RETURNED && type == EventType.RETURNED);
					if (sameTerminal) {
						assertStays(terminal, ri, type);
					}
					else {
						assertRejected(terminal, ri, type, AnomalyKind.AFTER_TERMINAL);
					}
				}
			}
		}
	}

	@Test
	void noTransitionEverLeadsToCancelledOrLeavesATerminalState() {
		for (ShipmentState state : ShipmentState.values()) {
			for (boolean ri : new boolean[] { false, true }) {
				for (EventType type : EventType.values()) {
					Transition t = TransitionTable.step(state, ri, type);
					if (t.applied()) {
						if (state != ShipmentState.CANCELLED) {
							assertThat(t.target()).as(state + "/" + type).isNotEqualTo(ShipmentState.CANCELLED);
						}
						if (state.isTerminal()) {
							assertThat(t.target()).isEqualTo(state);
						}
					}
				}
			}
		}
	}

	@Test
	void terminalStatesAreExactlyDeliveredReturnedCancelled() {
		assertThat(Arrays.stream(ShipmentState.values()).filter(ShipmentState::isTerminal).collect(Collectors.toSet()))
			.isEqualTo(Set.of(ShipmentState.DELIVERED, ShipmentState.RETURNED, ShipmentState.CANCELLED));
	}

	@Test
	void ranksAndTieBreaksArePinned() {
		assertThat(EventType.values()).hasSize(12);
		for (EventType type : EventType.values()) {
			int[] pinned = StepZeroTable.PINNED_ORDER.get(type);
			assertThat(type.rank()).as(type + " rank").isEqualTo(pinned[0]);
			assertThat(type.tieBreak()).as(type + " tieBreak").isEqualTo(pinned[1]);
		}
		assertThat(Arrays.stream(EventType.values()).map(EventType::tieBreak).distinct().count()).isEqualTo(12);
		assertThat(EventType.DELIVERED.rank()).isLessThan(EventType.RETURN_INITIATED.rank());
	}

	@Test
	void unknownTypeNamesAreNotSupported() {
		assertThat(EventType.of("DELIVERED")).contains(EventType.DELIVERED);
		assertThat(EventType.of("delivered")).isEmpty();
		assertThat(EventType.of("CANCELLED")).isEmpty();
		assertThat(EventType.of("SCANNED")).isEmpty();
		assertThat(EventType.of(null)).isEmpty();
	}

	private static void assertTo(ShipmentState from, boolean ri, EventType type, ShipmentState to) {
		Transition t = TransitionTable.step(from, ri, type);
		assertThat(t.applied()).as(from + "/" + type + "/" + ri).isTrue();
		assertThat(t.target()).as(from + "/" + type + "/" + ri).isEqualTo(to);
	}

	private static void assertStays(ShipmentState state, boolean ri, EventType type) {
		assertTo(state, ri, type, state);
	}

	private static void assertRejected(ShipmentState from, boolean ri, EventType type, AnomalyKind kind) {
		Transition t = TransitionTable.step(from, ri, type);
		assertThat(t.applied()).as(from + "/" + type + "/" + ri).isFalse();
		assertThat(t.rejection()).as(from + "/" + type + "/" + ri).isEqualTo(kind);
	}

}
