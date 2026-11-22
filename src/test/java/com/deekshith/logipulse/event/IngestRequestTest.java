package com.deekshith.logipulse.event;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.deekshith.logipulse.event.IngestRequest.InvalidRequestException;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import org.junit.jupiter.api.Test;

/** Plain unit tests for request parsing and validation. */
class IngestRequestTest {

	private static IngestRequest parse(String json) {
		return IngestRequest.parse(json.getBytes(StandardCharsets.UTF_8));
	}

	private static String event(String fields) {
		return "{\"events\":[{" + fields + "}]}";
	}

	private static final String VALID = "\"shipmentRef\":\"SHP-1\",\"eventType\":\"PICKED_UP\",\"occurredAt\":\"2026-02-01T10:00:00Z\"";

	@Test
	void parsesAValidEventWithDefaults() {
		NewEvent e = parse(event(VALID)).events().get(0);

		assertThat(e.shipmentRef()).isEqualTo("SHP-1");
		assertThat(e.eventType()).isEqualTo("PICKED_UP");
		assertThat(e.occurredAt()).isEqualTo(Instant.parse("2026-02-01T10:00:00Z"));
		assertThat(e.location()).isNull();
		assertThat(e.canonicalPayload()).isEqualTo("{}");
		assertThat(e.payloadSha256()).isEqualTo(CanonicalJson.sha256("{}"));
	}

	@Test
	void offsetsAreNormalizedToInstants() {
		NewEvent e = parse(event("\"shipmentRef\":\"S\",\"eventType\":\"PICKED_UP\",\"occurredAt\":\"2026-02-01T15:30:00.123456+05:30\"")).events().get(0);
		assertThat(e.occurredAt()).isEqualTo(Instant.parse("2026-02-01T10:00:00.123456Z"));
	}

	@Test
	void absentAndNullPayloadAndLocationAreEquivalent() {
		NewEvent absent = parse(event(VALID)).events().get(0);
		NewEvent nulls = parse(event(VALID + ",\"location\":null,\"payload\":null")).events().get(0);
		NewEvent empty = parse(event(VALID + ",\"payload\":{}")).events().get(0);
		assertThat(nulls).isEqualTo(absent);
		assertThat(empty).isEqualTo(absent);
	}

	@Test
	void requestHashIgnoresFormattingButNotContent() {
		IngestRequest a = parse(event(VALID + ",\"payload\":{\"a\":1.0,\"b\":2}"));
		IngestRequest b = parse("{ \"events\" : [ { \"payload\":{\"b\":2,\"a\":1}, " + VALID + " } ] }");
		IngestRequest c = parse(event(VALID + ",\"payload\":{\"a\":1.5,\"b\":2}"));

		assertThat(a.requestSha256()).isEqualTo(b.requestSha256());
		assertThat(a.requestSha256()).isNotEqualTo(c.requestSha256());
	}

	@Test
	void rejectsInvalidRequests() {
		assertInvalid("not json", "Malformed JSON");
		assertInvalid("[]", "must be a JSON object");
		assertInvalid("{}", "'events' must be a non-empty array");
		assertInvalid("{\"events\":[]}", "'events' must be a non-empty array");
		assertInvalid("{\"events\":[{" + VALID + "}],\"tenantId\":\"x\"}", "Unknown field 'tenantId'");
		assertInvalid(event(VALID + ",\"tenantId\":\"x\""), "Unknown field 'tenantId'");
		assertInvalid(event("\"eventType\":\"PICKED_UP\",\"occurredAt\":\"2026-02-01T10:00:00Z\""), "shipmentRef is required");
		assertInvalid(event("\"shipmentRef\":\" S \",\"eventType\":\"PICKED_UP\",\"occurredAt\":\"2026-02-01T10:00:00Z\""), "shipmentRef must be");
		assertInvalid(event("\"shipmentRef\":\"S\",\"eventType\":\"picked_up\",\"occurredAt\":\"2026-02-01T10:00:00Z\""), "eventType must match");
		assertInvalid(event("\"shipmentRef\":\"S\",\"eventType\":\"PICKED_UP\",\"occurredAt\":\"2026-02-01 10:00\""), "occurredAt must be");
		assertInvalid(event("\"shipmentRef\":\"S\",\"eventType\":\"PICKED_UP\",\"occurredAt\":\"2026-02-01T10:00:00\""), "occurredAt must be");
		assertInvalid(event("\"shipmentRef\":\"S\",\"eventType\":\"PICKED_UP\",\"occurredAt\":\"2026-02-01T10:00:00.1234567Z\""), "microsecond");
		assertInvalid(event("\"shipmentRef\":\"S\",\"eventType\":\"PICKED_UP\",\"occurredAt\":\"1969-12-31T23:59:59Z\""), "out of range");
		assertInvalid(event(VALID + ",\"location\":\"  \""), "location must be");
		assertInvalid(event(VALID + ",\"location\":5"), "location must be a string");
		assertInvalid(event(VALID + ",\"payload\":[1]"), "payload must be a JSON object");
		assertInvalid(event(VALID + ",\"payload\":{\"a\":1,\"a\":2}"), "Malformed JSON");
	}

	@Test
	void unsupportedEventTypesAreRejected() {
		for (String type : new String[] { "SCANNED", "CANCELLED", "DELIVRED", "ARRIVED_AT_HUB" }) {
			assertInvalid(event("\"shipmentRef\":\"S\",\"eventType\":\"" + type + "\",\"occurredAt\":\"2026-02-01T10:00:00Z\""),
					"eventType '" + type + "' is not supported");
		}
		for (com.deekshith.logipulse.shipment.state.EventType type : com.deekshith.logipulse.shipment.state.EventType.values()) {
			assertThat(parse(event("\"shipmentRef\":\"S\",\"eventType\":\"" + type.name() + "\",\"occurredAt\":\"2026-02-01T10:00:00Z\""))
				.events()).hasSize(1);
		}
	}

	@Test
	void estimatedDeliveryAtIsValidatedOnEveryEventType() {
		for (com.deekshith.logipulse.shipment.state.EventType type : com.deekshith.logipulse.shipment.state.EventType.values()) {
			String base = "\"shipmentRef\":\"S\",\"eventType\":\"" + type.name() + "\",\"occurredAt\":\"2026-02-01T10:00:00Z\"";
			for (String bad : new String[] { "\"2026-05-10\"", "\"2026-05-10T10:00:00\"", "\"2026-05-10T10:00:00.1234567Z\"",
					"\"1969-01-01T00:00:00Z\"", "1715335200", "true", "{}", "\"\"" }) {
				assertInvalid(event(base + ",\"payload\":{\"estimatedDeliveryAt\":" + bad + "}"), "estimatedDeliveryAt must be");
			}
			assertThat(parse(event(base + ",\"payload\":{\"estimatedDeliveryAt\":\"2026-05-10T10:00:00+05:30\"}")).events()).hasSize(1);
			assertThat(parse(event(base + ",\"payload\":{\"estimatedDeliveryAt\":null}")).events()).hasSize(1);
		}
		// One invalid value rejects the whole batch.
		String good = "{\"shipmentRef\":\"S\",\"eventType\":\"PICKED_UP\",\"occurredAt\":\"2026-02-01T10:00:00Z\"}";
		String bad = "{\"shipmentRef\":\"S\",\"eventType\":\"DELIVERED\",\"occurredAt\":\"2026-02-01T11:00:00Z\",\"payload\":{\"estimatedDeliveryAt\":\"2026-02-02\"}}";
		assertInvalid("{\"events\":[" + good + "," + bad + "]}", "events[1].payload.estimatedDeliveryAt");
		// Only the top-level field is the contract field.
		assertThat(parse(event(VALID + ",\"payload\":{\"leg\":{\"estimatedDeliveryAt\":\"tomorrow\"}}")).events()).hasSize(1);
	}

	@Test
	void enforcesBatchSize() {
		String one = "{" + VALID + "}";
		String many = "{\"events\":[" + String.join(",", java.util.Collections.nCopies(101, one)) + "]}";
		assertInvalid(many, "At most 100 events");
		assertThat(parse("{\"events\":[" + String.join(",", java.util.Collections.nCopies(100, one)) + "]}").events()).hasSize(100);
	}

	private static void assertInvalid(String json, String messagePart) {
		assertThatThrownBy(() -> parse(json)).isInstanceOf(InvalidRequestException.class).hasMessageContaining(messagePart);
	}

}
