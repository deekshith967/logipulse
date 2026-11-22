package com.deekshith.logipulse.shipment.state;

import java.time.DateTimeException;
import java.time.Instant;
import java.time.OffsetDateTime;

/**
 * The single timestamp rule for event times ({@code occurredAt}) and {@code estimatedDeliveryAt}:
 * ISO-8601 <em>with an offset</em> (date-only and offset-less values are rejected), at most
 * microsecond precision (what PostgreSQL timestamptz stores), between 1970-01-01 and 9999-12-31,
 * normalized to UTC.
 */
public final class EventTimestamp {

	static final Instant MIN = Instant.parse("1970-01-01T00:00:00Z");

	static final Instant MAX = Instant.parse("9999-12-31T23:59:59.999999Z");

	private EventTimestamp() {
	}

	public enum Problem {

		FORMAT, PRECISION, RANGE

	}

	public static final class InvalidTimestampException extends IllegalArgumentException {

		private final Problem problem;

		InvalidTimestampException(Problem problem) {
			super("Invalid timestamp: " + problem);
			this.problem = problem;
		}

		public Problem problem() {
			return problem;
		}

	}

	public static Instant parse(String text) {
		Instant instant;
		try {
			instant = OffsetDateTime.parse(text).toInstant();
		}
		catch (DateTimeException | NullPointerException e) {
			throw new InvalidTimestampException(Problem.FORMAT);
		}
		if (instant.getNano() % 1_000 != 0) {
			throw new InvalidTimestampException(Problem.PRECISION);
		}
		if (instant.isBefore(MIN) || instant.isAfter(MAX)) {
			throw new InvalidTimestampException(Problem.RANGE);
		}
		return instant;
	}

}
