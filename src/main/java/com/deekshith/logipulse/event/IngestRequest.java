package com.deekshith.logipulse.event;

import com.deekshith.logipulse.shipment.state.EstimatedDelivery;
import com.deekshith.logipulse.shipment.state.EventTimestamp;
import com.deekshith.logipulse.shipment.state.EventType;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;
import tools.jackson.databind.JsonNode;

/**
 * A parsed and fully validated {@code POST /v1/events} body. Pure Java (Jackson tree model only).
 * <p>
 * Body: {@code {"events": [ {shipmentRef, eventType, occurredAt, location?, payload?}, ... ]}}
 * <ul>
 * <li>Unknown fields are rejected (a client-supplied tenant id is an error, never a hint).</li>
 * <li>{@code eventType}: one of the supported {@link EventType}s; anything else is rejected.</li>
 * <li>{@code occurredAt}: per {@link EventTimestamp}: ISO-8601 with offset, at most microsecond
 * precision (what timestamptz stores; finer precision would make distinct values collide).</li>
 * <li>{@code location}: optional; absent and {@code null} are the same.</li>
 * <li>{@code payload}: optional JSON object; absent and {@code null} mean {@code {}}. If it has a
 * top-level {@code estimatedDeliveryAt}, that must be null or a valid {@link EventTimestamp}, on
 * every event type (one invalid value rejects the whole batch).</li>
 * </ul>
 * {@code requestSha256} is SHA-256 of the canonical JSON of the whole body, so formatting, key order
 * and numeric spelling do not make two requests different for idempotency purposes.
 */
public record IngestRequest(List<NewEvent> events, byte[] requestSha256) {

	public static final int MAX_EVENTS = 100;

	public static final int MAX_PAYLOAD_CHARS = 64 * 1024;

	private static final Set<String> ROOT_FIELDS = Set.of("events");

	private static final Set<String> EVENT_FIELDS = Set.of("shipmentRef", "eventType", "occurredAt", "location", "payload");

	private static final Pattern EVENT_TYPE = Pattern.compile("[A-Z][A-Z0-9_]{0,49}");

	public IngestRequest {
		events = List.copyOf(events);
		requestSha256 = requestSha256.clone();
	}

	@Override
	public byte[] requestSha256() {
		return requestSha256.clone();
	}

	public String requestSha256Hex() {
		return HexFormat.of().formatHex(requestSha256);
	}

	/** Thrown for any invalid request; the message is safe to return to the client. */
	public static final class InvalidRequestException extends RuntimeException {

		public InvalidRequestException(String message) {
			super(message);
		}

	}

	public static IngestRequest parse(byte[] body) {
		JsonNode root;
		try {
			root = CanonicalJson.parse(body);
		}
		catch (CanonicalJson.InvalidJsonException e) {
			throw new InvalidRequestException(e.getMessage());
		}
		if (!root.isObject()) {
			throw new InvalidRequestException("Body must be a JSON object");
		}
		rejectUnknownFields(root, ROOT_FIELDS, "body");
		JsonNode events = root.get("events");
		if (events == null || !events.isArray() || events.isEmpty()) {
			throw new InvalidRequestException("'events' must be a non-empty array");
		}
		if (events.size() > MAX_EVENTS) {
			throw new InvalidRequestException("At most " + MAX_EVENTS + " events per request");
		}
		List<NewEvent> parsed = new ArrayList<>(events.size());
		int index = 0;
		for (JsonNode event : events.values()) {
			parsed.add(parseEvent(event, "events[" + index++ + "]"));
		}
		String canonicalBody;
		try {
			canonicalBody = CanonicalJson.canonicalize(root);
		}
		catch (CanonicalJson.InvalidJsonException e) {
			throw new InvalidRequestException(e.getMessage());
		}
		return new IngestRequest(parsed, CanonicalJson.sha256(canonicalBody));
	}

	private static NewEvent parseEvent(JsonNode event, String path) {
		if (!event.isObject()) {
			throw new InvalidRequestException(path + " must be an object");
		}
		rejectUnknownFields(event, EVENT_FIELDS, path);

		String shipmentRef = requiredString(event, "shipmentRef", path);
		if (shipmentRef.isEmpty() || shipmentRef.length() > 100 || !shipmentRef.equals(shipmentRef.strip())
				|| shipmentRef.chars().anyMatch(Character::isISOControl)) {
			throw new InvalidRequestException(path + ".shipmentRef must be 1-100 characters, without surrounding whitespace or control characters");
		}

		String eventType = requiredString(event, "eventType", path);
		if (!EVENT_TYPE.matcher(eventType).matches()) {
			throw new InvalidRequestException(path + ".eventType must match [A-Z][A-Z0-9_]{0,49}");
		}
		if (EventType.of(eventType).isEmpty()) {
			throw new InvalidRequestException(path + ".eventType '" + eventType + "' is not supported; supported types: "
					+ String.join(", ", EventType.names()));
		}

		Instant occurredAt = parseOccurredAt(requiredString(event, "occurredAt", path), path);

		String location = optionalString(event, "location", path);
		if (location != null && (location.isBlank() || location.length() > 200 || !location.equals(location.strip())
				|| location.chars().anyMatch(Character::isISOControl))) {
			throw new InvalidRequestException(path + ".location must be 1-200 characters, without surrounding whitespace or control characters");
		}

		JsonNode payload = event.get("payload");
		String canonicalPayload;
		if (payload == null || payload.isNull()) {
			canonicalPayload = "{}";
		}
		else if (!payload.isObject()) {
			throw new InvalidRequestException(path + ".payload must be a JSON object");
		}
		else {
			if (EstimatedDelivery.read(payload).kind() == EstimatedDelivery.Kind.INVALID) {
				throw new InvalidRequestException(path + ".payload." + EstimatedDelivery.FIELD
						+ " must be null or an ISO-8601 timestamp with offset and at most microsecond precision, e.g. 2026-01-01T10:15:30Z");
			}
			try {
				canonicalPayload = CanonicalJson.canonicalize(payload);
			}
			catch (CanonicalJson.InvalidJsonException e) {
				throw new InvalidRequestException(path + ".payload: " + e.getMessage());
			}
		}
		if (canonicalPayload.length() > MAX_PAYLOAD_CHARS) {
			throw new InvalidRequestException(path + ".payload exceeds " + MAX_PAYLOAD_CHARS + " characters");
		}
		return new NewEvent(shipmentRef, eventType, occurredAt, location, canonicalPayload,
				CanonicalJson.sha256(canonicalPayload));
	}

	private static Instant parseOccurredAt(String text, String path) {
		try {
			return EventTimestamp.parse(text);
		}
		catch (EventTimestamp.InvalidTimestampException e) {
			throw new InvalidRequestException(switch (e.problem()) {
				case FORMAT -> path + ".occurredAt must be an ISO-8601 timestamp with offset, e.g. 2026-01-01T10:15:30Z";
				case PRECISION -> path + ".occurredAt supports at most microsecond precision";
				case RANGE -> path + ".occurredAt is out of range";
			});
		}
	}

	private static String requiredString(JsonNode node, String field, String path) {
		JsonNode value = node.get(field);
		if (value == null || !value.isString()) {
			throw new InvalidRequestException(path + "." + field + " is required and must be a string");
		}
		return value.stringValue();
	}

	private static String optionalString(JsonNode node, String field, String path) {
		JsonNode value = node.get(field);
		if (value == null || value.isNull()) {
			return null;
		}
		if (!value.isString()) {
			throw new InvalidRequestException(path + "." + field + " must be a string or null");
		}
		return value.stringValue();
	}

	private static void rejectUnknownFields(JsonNode node, Set<String> allowed, String path) {
		for (String name : node.propertyNames()) {
			if (!allowed.contains(name)) {
				throw new InvalidRequestException("Unknown field '" + truncate(name) + "' in " + path);
			}
		}
	}

	private static String truncate(String s) {
		return s.length() <= 50 ? s : s.substring(0, 50) + "...";
	}

}
