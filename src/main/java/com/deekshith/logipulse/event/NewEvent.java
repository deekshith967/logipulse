package com.deekshith.logipulse.event;

import java.time.Instant;
import java.util.HexFormat;
import java.util.Objects;

/**
 * A validated, immutable event as submitted, before it is assigned an id, shipment and receipt time.
 * {@code canonicalPayload} is the exact text stored in {@code events.payload};
 * {@code payloadSha256} is SHA-256 of that text.
 */
public record NewEvent(String shipmentRef, String eventType, Instant occurredAt, String location,
		String canonicalPayload, byte[] payloadSha256) {

	public NewEvent {
		Objects.requireNonNull(shipmentRef, "shipmentRef");
		Objects.requireNonNull(eventType, "eventType");
		Objects.requireNonNull(occurredAt, "occurredAt");
		Objects.requireNonNull(canonicalPayload, "canonicalPayload");
		payloadSha256 = Objects.requireNonNull(payloadSha256, "payloadSha256").clone();
	}

	@Override
	public byte[] payloadSha256() {
		return payloadSha256.clone();
	}

	public String payloadSha256Hex() {
		return HexFormat.of().formatHex(payloadSha256);
	}

	// Records compare arrays by identity; define value semantics explicitly.
	@Override
	public boolean equals(Object o) {
		return o instanceof NewEvent e && shipmentRef.equals(e.shipmentRef) && eventType.equals(e.eventType)
				&& occurredAt.equals(e.occurredAt) && Objects.equals(location, e.location)
				&& canonicalPayload.equals(e.canonicalPayload) && java.util.Arrays.equals(payloadSha256, e.payloadSha256);
	}

	@Override
	public int hashCode() {
		return Objects.hash(shipmentRef, eventType, occurredAt, location, canonicalPayload);
	}

	@Override
	public String toString() {
		return "NewEvent[shipmentRef=" + shipmentRef + ", eventType=" + eventType + ", occurredAt=" + occurredAt
				+ ", location=" + location + ", payloadSha256=" + payloadSha256Hex() + "]";
	}

}
