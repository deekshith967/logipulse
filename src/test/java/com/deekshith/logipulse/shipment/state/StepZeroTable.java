package com.deekshith.logipulse.shipment.state;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * TEST ORACLE: the Step 0 transition table exactly as approved (copied verbatim as text), parsed and
 * interpreted independently of {@link TransitionTable}. The production switch statements are
 * checked cell by cell against this second, literal encoding.
 */
final class StepZeroTable {

	/** Verbatim from the authoritative Step 0 table. Do not edit cells. */
	static final String TABLE = """
			| Current state | ETA_UPDATED | LABEL_CREATED | PICKED_UP | Movement | OUT_FOR_DELIVERY | DELIVERY_ATTEMPTED | EXCEPTION | RETURN_INITIATED | DELIVERED | RETURNED |
			|---|---|---|---|---|---|---|---|---|---|---|
			| PENDING | stays | → LABEL_CREATED | → IN_TRANSIT | → IN_TRANSIT | → OUT_FOR_DELIVERY | → DELIVERY_FAILED | → EXCEPTION | → RETURNING | → DELIVERED | → RETURNED |
			| LABEL_CREATED | stays | stays | → IN_TRANSIT | → IN_TRANSIT | → OUT_FOR_DELIVERY | → DELIVERY_FAILED | → EXCEPTION | → RETURNING | → DELIVERED | → RETURNED |
			| IN_TRANSIT | stays | X | stays | stays | → OUT_FOR_DELIVERY | → DELIVERY_FAILED | → EXCEPTION | → RETURNING | → DELIVERED | → RETURNED |
			| OUT_FOR_DELIVERY | stays | X | X | → IN_TRANSIT | stays | → DELIVERY_FAILED | → EXCEPTION | → RETURNING | → DELIVERED | → RETURNED |
			| DELIVERY_FAILED | stays | X | X | → IN_TRANSIT | → OUT_FOR_DELIVERY | stays | → EXCEPTION | → RETURNING | → DELIVERED | → RETURNED |
			| EXCEPTION | stays | X | → resume | → resume | → OUT_FOR_DELIVERY* | → DELIVERY_FAILED* | stays | → RETURNING | → DELIVERED* | → RETURNED |
			| RETURNING | stays | X | X | stays | stays | stays | → EXCEPTION | stays | X (DELIVERED_DURING_RETURN) | → RETURNED |
			| DELIVERED / RETURNED / CANCELLED | X | X | X | X | X | X | X | X | stays if DELIVERED, else X | stays if RETURNED, else X |
			""";

	static final List<String> COLUMNS = List.of("ETA_UPDATED", "LABEL_CREATED", "PICKED_UP", "Movement",
			"OUT_FOR_DELIVERY", "DELIVERY_ATTEMPTED", "EXCEPTION", "RETURN_INITIATED", "DELIVERED", "RETURNED");

	/** Pinned ranks / tie-breaks (Step 5 implementation decisions, approved). */
	static final Map<EventType, int[]> PINNED_ORDER = Map.ofEntries(Map.entry(EventType.ETA_UPDATED, new int[] { 5, 0 }),
			Map.entry(EventType.LABEL_CREATED, new int[] { 10, 1 }), Map.entry(EventType.PICKED_UP, new int[] { 20, 2 }),
			Map.entry(EventType.ARRIVED_AT_FACILITY, new int[] { 30, 3 }),
			Map.entry(EventType.DEPARTED_FACILITY, new int[] { 30, 4 }), Map.entry(EventType.IN_TRANSIT, new int[] { 30, 5 }),
			Map.entry(EventType.OUT_FOR_DELIVERY, new int[] { 40, 6 }),
			Map.entry(EventType.DELIVERY_ATTEMPTED, new int[] { 50, 7 }), Map.entry(EventType.EXCEPTION, new int[] { 60, 8 }),
			Map.entry(EventType.DELIVERED, new int[] { 70, 9 }), Map.entry(EventType.RETURN_INITIATED, new int[] { 80, 10 }),
			Map.entry(EventType.RETURNED, new int[] { 90, 11 }));

	private static final Map<String, Map<String, String>> CELLS = parse();

	private StepZeroTable() {
	}

	private static Map<String, Map<String, String>> parse() {
		Map<String, Map<String, String>> rows = new HashMap<>();
		List<String> lines = TABLE.lines().map(String::strip).filter(l -> l.startsWith("|")).toList();
		for (String line : lines.subList(2, lines.size())) {
			String[] parts = line.substring(1, line.length() - 1).split("\\|");
			if (parts.length != COLUMNS.size() + 1) {
				throw new IllegalStateException("Malformed row: " + line);
			}
			Map<String, String> cells = new HashMap<>();
			for (int i = 0; i < COLUMNS.size(); i++) {
				cells.put(COLUMNS.get(i), parts[i + 1].strip());
			}
			for (String state : parts[0].split("/")) {
				rows.put(state.strip(), cells);
			}
		}
		return rows;
	}

	static String column(EventType type) {
		return type.isMovement() ? "Movement" : type.name();
	}

	static String cell(ShipmentState state, EventType type) {
		Map<String, String> row = CELLS.get(state.name());
		if (row == null) {
			throw new IllegalStateException("No row for " + state);
		}
		return row.get(column(type));
	}

	/** The expected outcome: target state if applied, else the anomaly kind. */
	record Expected(ShipmentState target, AnomalyKind rejection) {
	}

	static Expected expected(ShipmentState state, boolean returnInitiated, EventType type) {
		String cell = cell(state, type);
		AnomalyKind xKind = state.isTerminal() ? AnomalyKind.AFTER_TERMINAL : AnomalyKind.INVALID_TRANSITION;
		return switch (cell) {
			case "stays" -> new Expected(state, null);
			case "X" -> new Expected(null, xKind);
			case "X (DELIVERED_DURING_RETURN)" -> new Expected(null, AnomalyKind.DELIVERED_DURING_RETURN);
			case "→ resume" -> new Expected(returnInitiated ? ShipmentState.RETURNING : ShipmentState.IN_TRANSIT, null);
			case "→ OUT_FOR_DELIVERY*" -> new Expected(returnInitiated ? ShipmentState.RETURNING : ShipmentState.OUT_FOR_DELIVERY, null);
			case "→ DELIVERY_FAILED*" -> new Expected(returnInitiated ? ShipmentState.RETURNING : ShipmentState.DELIVERY_FAILED, null);
			case "→ DELIVERED*" -> returnInitiated ? new Expected(null, AnomalyKind.DELIVERED_DURING_RETURN)
					: new Expected(ShipmentState.DELIVERED, null);
			case "stays if DELIVERED, else X" -> state == ShipmentState.DELIVERED ? new Expected(state, null)
					: new Expected(null, AnomalyKind.AFTER_TERMINAL);
			case "stays if RETURNED, else X" -> state == ShipmentState.RETURNED ? new Expected(state, null)
					: new Expected(null, AnomalyKind.AFTER_TERMINAL);
			default -> {
				if (cell.startsWith("→ ")) {
					yield new Expected(ShipmentState.valueOf(cell.substring(2)), null);
				}
				throw new IllegalStateException("Unrecognised cell '" + cell + "' at " + state + "/" + type);
			}
		};
	}

}
