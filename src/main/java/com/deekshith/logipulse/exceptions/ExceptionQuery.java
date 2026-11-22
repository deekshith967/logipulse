package com.deekshith.logipulse.exceptions;

import com.deekshith.logipulse.exceptions.rules.ExceptionType;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * A validated {@code GET /v1/exceptions} query. Strict: unknown or repeated parameters are rejected, so a
 * typo never silently widens a result and a client-supplied tenant id is an error.
 *
 * @param statuses statuses to include; {@code ACTIVE} (default) = OPEN and ACKNOWLEDGED, {@code ALL} = every status
 */
record ExceptionQuery(List<String> statuses, ExceptionType type, String shipmentRef, int page, int size) {

	static final int DEFAULT_SIZE = 20;

	static final int MAX_SIZE = 100;

	static final Set<String> ALLOWED = Set.of("status", "type", "shipmentRef", "page", "size");

	static final List<String> STATUS_VALUES = List.of("ACTIVE", "OPEN", "ACKNOWLEDGED", "RESOLVED", "ALL");

	/** Message is safe to return to the client. */
	static final class InvalidQueryException extends RuntimeException {

		InvalidQueryException(String message) {
			super(message);
		}

	}

	long offset() {
		return (long) page * size;
	}

	static ExceptionQuery parse(Map<String, String[]> params) {
		for (Map.Entry<String, String[]> p : params.entrySet()) {
			if (!ALLOWED.contains(p.getKey())) {
				throw new InvalidQueryException("Unknown query parameter '" + truncate(p.getKey()) + "'; allowed: "
						+ ALLOWED.stream().sorted().collect(Collectors.joining(", ")));
			}
			if (p.getValue().length != 1) {
				throw new InvalidQueryException("Query parameter '" + p.getKey() + "' must be given exactly once");
			}
		}
		String status = single(params, "status", "ACTIVE");
		List<String> statuses = switch (status) {
			case "ACTIVE" -> List.of("OPEN", "ACKNOWLEDGED");
			case "ALL" -> List.of("OPEN", "ACKNOWLEDGED", "RESOLVED");
			case "OPEN", "ACKNOWLEDGED", "RESOLVED" -> List.of(status);
			default -> throw new InvalidQueryException("status must be one of " + STATUS_VALUES);
		};
		ExceptionType type = null;
		String typeText = single(params, "type", null);
		if (typeText != null) {
			try {
				type = ExceptionType.valueOf(typeText);
			}
			catch (IllegalArgumentException e) {
				throw new InvalidQueryException("type must be one of " + List.of(ExceptionType.values()));
			}
		}
		String shipmentRef = single(params, "shipmentRef", null);
		if (shipmentRef != null && (shipmentRef.isEmpty() || shipmentRef.length() > 100)) {
			throw new InvalidQueryException("shipmentRef must be 1-100 characters");
		}
		int page = integer(params, "page", 0);
		int size = integer(params, "size", DEFAULT_SIZE);
		if (page < 0) {
			throw new InvalidQueryException("page must be >= 0");
		}
		if (size < 1 || size > MAX_SIZE) {
			throw new InvalidQueryException("size must be between 1 and " + MAX_SIZE);
		}
		return new ExceptionQuery(statuses, type, shipmentRef, page, size);
	}

	private static String single(Map<String, String[]> params, String name, String defaultValue) {
		String[] values = params.get(name);
		return values == null ? defaultValue : values[0];
	}

	private static int integer(Map<String, String[]> params, String name, int defaultValue) {
		String text = single(params, name, null);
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
