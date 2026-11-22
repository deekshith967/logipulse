package com.deekshith.logipulse.exceptions.rules;

import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.UUID;

/**
 * Approved, deterministic episode identities (stored in exception_records.detection_key):
 * <ul>
 * <li>STALLED: {@code T=<frontier instant>}</li>
 * <li>LATE: {@code ETA=<expected_delivery_at>}</li>
 * <li>ANOMALY: {@code EVENT=<stored event id>}</li>
 * </ul>
 * Instants use one fixed format, UTC with exactly six fractional digits, so equal instants always give
 * equal keys (timestamptz stores microseconds, so nothing is lost).
 */
public final class DetectionKeys {

	static final String STALLED_PREFIX = "T=";

	static final String LATE_PREFIX = "ETA=";

	static final String ANOMALY_PREFIX = "EVENT=";

	private static final DateTimeFormatter INSTANT = DateTimeFormatter.ofPattern("uuuu-MM-dd'T'HH:mm:ss.SSSSSS'Z'")
		.withZone(ZoneOffset.UTC);

	private DetectionKeys() {
	}

	/** {@code yyyy-MM-ddTHH:mm:ss.SSSSSSZ}; rejects sub-microsecond precision instead of truncating it. */
	public static String format(Instant instant) {
		if (instant.getNano() % 1_000 != 0) {
			throw new IllegalArgumentException("Instant has sub-microsecond precision: " + instant);
		}
		return INSTANT.format(instant);
	}

	public static String stalled(Instant frontier) {
		return STALLED_PREFIX + format(frontier);
	}

	public static String late(Instant expectedDeliveryAt) {
		return LATE_PREFIX + format(expectedDeliveryAt);
	}

	public static String anomaly(UUID eventId) {
		return ANOMALY_PREFIX + eventId;
	}

	static Instant parseStalled(String key) {
		return parseInstant(key, STALLED_PREFIX);
	}

	static Instant parseLate(String key) {
		return parseInstant(key, LATE_PREFIX);
	}

	static UUID parseAnomaly(String key) {
		if (!key.startsWith(ANOMALY_PREFIX)) {
			throw new IllegalArgumentException("Not an ANOMALY detection key: " + key);
		}
		return UUID.fromString(key.substring(ANOMALY_PREFIX.length()));
	}

	private static Instant parseInstant(String key, String prefix) {
		if (!key.startsWith(prefix)) {
			throw new IllegalArgumentException("Expected detection key prefix " + prefix + ": " + key);
		}
		try {
			return INSTANT.parse(key.substring(prefix.length()), Instant::from);
		}
		catch (DateTimeParseException e) {
			throw new IllegalArgumentException("Malformed detection key: " + key, e);
		}
	}

}
