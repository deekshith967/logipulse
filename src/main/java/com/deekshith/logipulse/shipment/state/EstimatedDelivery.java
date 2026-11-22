package com.deekshith.logipulse.shipment.state;

import java.time.Instant;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Reads the {@value #FIELD} contract field from an event payload (top level of the JSON object).
 * <ul>
 * <li>absent: {@link Kind#ABSENT} (no change to the ETA)</li>
 * <li>{@code null}: {@link Kind#CLEAR}</li>
 * <li>string valid per {@link EventTimestamp}: {@link Kind#SET}</li>
 * <li>anything else: {@link Kind#INVALID}</li>
 * </ul>
 * Only the string value is read, so the parser configuration cannot affect the result.
 */
public record EstimatedDelivery(Kind kind, Instant value) {

	public static final String FIELD = "estimatedDeliveryAt";

	private static final JsonMapper JSON = JsonMapper.builder().build();

	public enum Kind {

		ABSENT, CLEAR, SET, INVALID

	}

	public static EstimatedDelivery read(JsonNode payload) {
		if (payload == null || !payload.isObject()) {
			return new EstimatedDelivery(Kind.ABSENT, null);
		}
		JsonNode value = payload.get(FIELD);
		if (value == null) {
			return new EstimatedDelivery(Kind.ABSENT, null);
		}
		if (value.isNull()) {
			return new EstimatedDelivery(Kind.CLEAR, null);
		}
		if (!value.isString()) {
			return new EstimatedDelivery(Kind.INVALID, null);
		}
		try {
			return new EstimatedDelivery(Kind.SET, EventTimestamp.parse(value.stringValue()));
		}
		catch (EventTimestamp.InvalidTimestampException e) {
			return new EstimatedDelivery(Kind.INVALID, null);
		}
	}

	public static EstimatedDelivery read(String payloadJson) {
		try {
			return read(JSON.readTree(payloadJson));
		}
		catch (JacksonException e) {
			return new EstimatedDelivery(Kind.INVALID, null);
		}
	}

}
