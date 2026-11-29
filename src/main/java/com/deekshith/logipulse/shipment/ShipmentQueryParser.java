package com.deekshith.logipulse.shipment;

import com.deekshith.logipulse.shipment.state.EventTimestamp;
import com.deekshith.logipulse.shipment.state.ShipmentState;
import java.time.Instant;
import java.util.Arrays;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * Turns raw query parameters into a validated {@link ShipmentQuery}. Strict on purpose: unknown or
 * repeated parameters are rejected (so a typo never silently widens a result, and a client-supplied
 * tenant id is an error, never a hint).
 */
final class ShipmentQueryParser {

	static final Set<String> ALLOWED = Set.of("state", "shipmentRef", "createdFrom", "createdTo", "updatedFrom",
			"updatedTo", "sort", "page", "size");

	static final String DEFAULT_SORT = "createdAt,desc";

	private ShipmentQueryParser() {
	}

	/** The message is safe to return to the client. */
	static final class InvalidQueryException extends RuntimeException {

		InvalidQueryException(String message) {
			super(message);
		}

	}

	static ShipmentQuery parse(Map<String, String[]> params) {
		for (Map.Entry<String, String[]> p : params.entrySet()) {
			if (!ALLOWED.contains(p.getKey())) {
				throw new InvalidQueryException("Unknown query parameter '" + truncate(p.getKey()) + "'; allowed: "
						+ ALLOWED.stream().sorted().collect(Collectors.joining(", ")));
			}
			if (p.getValue().length != 1) {
				throw new InvalidQueryException("Query parameter '" + p.getKey() + "' must be given exactly once");
			}
		}

		ShipmentState state = null;
		String stateText = single(params, "state");
		if (stateText != null) {
			try {
				state = ShipmentState.valueOf(stateText);
			}
			catch (IllegalArgumentException e) {
				throw new InvalidQueryException("state must be one of " + Arrays.toString(ShipmentState.values()));
			}
		}

		String shipmentRef = single(params, "shipmentRef");
		if (shipmentRef != null && (shipmentRef.isEmpty() || shipmentRef.length() > 100)) {
			throw new InvalidQueryException("shipmentRef must be 1-100 characters");
		}

		Instant createdFrom = timestamp(params, "createdFrom");
		Instant createdTo = timestamp(params, "createdTo");
		Instant updatedFrom = timestamp(params, "updatedFrom");
		Instant updatedTo = timestamp(params, "updatedTo");
		checkRange("created", createdFrom, createdTo);
		checkRange("updated", updatedFrom, updatedTo);

		String sortText = single(params, "sort");
		String[] sortParts = (sortText == null ? DEFAULT_SORT : sortText).split(",", -1);
		if (sortParts.length > 2) {
			throw new InvalidQueryException("sort must be '<field>' or '<field>,asc|desc'");
		}
		ShipmentQuery.SortField field;
		try {
			field = ShipmentQuery.SortField.valueOf(sortParts[0]);
		}
		catch (IllegalArgumentException e) {
			throw new InvalidQueryException("Unsupported sort field; supported: "
					+ Arrays.stream(ShipmentQuery.SortField.values()).map(Enum::name).collect(Collectors.joining(", ")));
		}
		boolean descending;
		if (sortParts.length == 1 || sortParts[1].equals("asc")) {
			descending = false;
		}
		else if (sortParts[1].equals("desc")) {
			descending = true;
		}
		else {
			throw new InvalidQueryException("sort direction must be 'asc' or 'desc'");
		}

		int page = integer(params, "page", 0);
		int size = integer(params, "size", ShipmentQuery.DEFAULT_SIZE);
		if (page < 0) {
			throw new InvalidQueryException("page must be >= 0");
		}
		if (size < 1 || size > ShipmentQuery.MAX_SIZE) {
			throw new InvalidQueryException("size must be between 1 and " + ShipmentQuery.MAX_SIZE);
		}
		return new ShipmentQuery(state, shipmentRef, createdFrom, createdTo, updatedFrom, updatedTo, field, descending, page,
				size);
	}

	private static String single(Map<String, String[]> params, String name) {
		String[] values = params.get(name);
		return values == null ? null : values[0];
	}

	private static Instant timestamp(Map<String, String[]> params, String name) {
		String text = single(params, name);
		if (text == null) {
			return null;
		}
		try {
			return EventTimestamp.parse(text);
		}
		catch (EventTimestamp.InvalidTimestampException e) {
			throw new InvalidQueryException(name + " must be an ISO-8601 timestamp with offset, e.g. 2026-01-01T00:00:00Z");
		}
	}

	private static void checkRange(String what, Instant from, Instant to) {
		if (from != null && to != null && from.isAfter(to)) {
			throw new InvalidQueryException(what + "From must not be after " + what + "To");
		}
	}

	private static int integer(Map<String, String[]> params, String name, int defaultValue) {
		String text = single(params, name);
		if (text == null) {
			return defaultValue;
		}
		try {
			return Integer.parseInt(text);
		}
		catch (NumberFormatException e) {
			throw new InvalidQueryException(name + " must be an integer");
		}
	}

	private static String truncate(String s) {
		return s.length() <= 50 ? s : s.substring(0, 50) + "...";
	}

}
