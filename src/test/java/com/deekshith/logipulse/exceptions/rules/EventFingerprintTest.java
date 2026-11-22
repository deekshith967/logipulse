package com.deekshith.logipulse.exceptions.rules;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.deekshith.logipulse.shipment.state.RecordedEvent;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/** LP-EVENT-FP/1 encoding and detection-key formatting. Plain unit tests. */
class EventFingerprintTest {

	static final Instant T = Instant.parse("2026-09-01T10:00:00Z");

	static RecordedEvent ev(String type, Instant at, String location, String payload) {
		return new RecordedEvent(type, at, location, payload);
	}

	@Test
	void goldenVectorsMatchAnIndependentImplementation() {
		// Computed independently in PowerShell/.NET from the documented encoding.
		assertThat(EventFingerprint.of(ev("DELIVERED", T, null, "{}")))
			.isEqualTo("01f7648bf96a7dc301ad2f8d67ceae1fd071674655efb1ea9116f410943568e4");
		assertThat(EventFingerprint.of(ev("DELIVERED", T, "", "{}")))
			.isEqualTo("5cd9a41dabd806fb4f09737a47f16ce856e5b7fe83d2bbb72265dc4973a9d4ae");
		assertThat(EventFingerprint.of(ev("ARRIVED_AT_FACILITY", Instant.parse("2026-09-01T10:00:00.123456Z"), "BLR|HYD", "{\"a\":1}")))
			.isEqualTo("4d1f24cfb13b34fbfed6fbc1be8200b3873dc38191712446ccc6aff3ef0e781f");
	}

	@Test
	void encodingIsVersionedAndLengthPrefixed() {
		byte[] encoded = EventFingerprint.encode(ev("DELIVERED", T, null, "{}"));
		String prefix = new String(encoded, 0, "LP-EVENT-FP/1".length(), StandardCharsets.US_ASCII);
		assertThat(prefix).isEqualTo("LP-EVENT-FP/1");
		// version + type(1+4+9) + occurredAt(1+4+27) + null location(1) + payload hash(1+4+32)
		assertThat(encoded).hasSize(13 + 14 + 32 + 1 + 37);
	}

	@Test
	void nullAndEmptyLocationAreDistinct() {
		assertThat(EventFingerprint.of(ev("DELIVERED", T, null, "{}"))).isNotEqualTo(EventFingerprint.of(ev("DELIVERED", T, "", "{}")));
	}

	@Test
	void delimitersInFieldsCannotCauseCollisions() {
		// A naive "type|occurredAt|location|hash" join would make several of these ambiguous.
		List<RecordedEvent> events = List.of(ev("IN_TRANSIT", T, "BLR|HYD", "{}"), ev("IN_TRANSIT", T, "BLR", "{}"),
				ev("IN_TRANSIT", T, "BLR|", "{}"), ev("IN_TRANSIT", T, "|", "{}"), ev("IN_TRANSIT", T, "\u0000", "{}"),
				ev("IN_TRANSIT|BLR", T, null, "{}"), ev("IN_TRANSIT", T, null, "{}"), ev("IN_TRANSIT", T, "", "{}"),
				ev("IN_TRANSIT", T, "2026-09-01T10:00:00.000000Z", "{}"));
		Set<String> fingerprints = new HashSet<>();
		events.forEach(e -> fingerprints.add(EventFingerprint.of(e)));
		assertThat(fingerprints).hasSize(events.size());
	}

	@Test
	void everyFieldContributesAndEqualEventsAgree() {
		RecordedEvent base = ev("IN_TRANSIT", T, "BLR", "{\"a\":1}");
		assertThat(EventFingerprint.of(base)).isEqualTo(EventFingerprint.of(ev("IN_TRANSIT", T, "BLR", "{\"a\":1}")));
		assertThat(EventFingerprint.of(base)).isNotEqualTo(EventFingerprint.of(ev("DELIVERED", T, "BLR", "{\"a\":1}")));
		assertThat(EventFingerprint.of(base)).isNotEqualTo(EventFingerprint.of(ev("IN_TRANSIT", T.plusNanos(1_000), "BLR", "{\"a\":1}")));
		assertThat(EventFingerprint.of(base)).isNotEqualTo(EventFingerprint.of(ev("IN_TRANSIT", T, "HYD", "{\"a\":1}")));
		assertThat(EventFingerprint.of(base)).isNotEqualTo(EventFingerprint.of(ev("IN_TRANSIT", T, "BLR", "{\"a\":2}")));
		assertThat(EventFingerprint.of(base)).matches("[0-9a-f]{64}");
	}

	@Test
	void detectionKeysUseOneFixedMicrosecondFormat() {
		assertThat(DetectionKeys.stalled(T)).isEqualTo("T=2026-09-01T10:00:00.000000Z");
		assertThat(DetectionKeys.late(Instant.parse("2026-09-01T10:00:00.5Z"))).isEqualTo("ETA=2026-09-01T10:00:00.500000Z");
		assertThat(DetectionKeys.late(Instant.parse("2026-09-01T15:30:00+05:30"))).isEqualTo("ETA=2026-09-01T10:00:00.000000Z");
		UUID id = UUID.fromString("00000000-0000-0000-0000-000000000042");
		assertThat(DetectionKeys.anomaly(id)).isEqualTo("EVENT=00000000-0000-0000-0000-000000000042");
		assertThat(DetectionKeys.parseStalled(DetectionKeys.stalled(T))).isEqualTo(T);
		assertThat(DetectionKeys.parseLate(DetectionKeys.late(T))).isEqualTo(T);
		assertThat(DetectionKeys.parseAnomaly(DetectionKeys.anomaly(id))).isEqualTo(id);
		assertThat(DetectionKeys.stalled(Instant.parse("9999-12-31T23:59:59.999999Z")).length()).isLessThanOrEqualTo(100);
	}

	@Test
	void malformedOrImpreciseKeysAreRejected() {
		assertThatThrownBy(() -> DetectionKeys.format(T.plusNanos(1))).isInstanceOf(IllegalArgumentException.class);
		assertThatThrownBy(() -> DetectionKeys.parseStalled("ETA=2026-09-01T10:00:00.000000Z")).isInstanceOf(IllegalArgumentException.class);
		assertThatThrownBy(() -> DetectionKeys.parseLate("ETA=2026-09-01T10:00:00Z")).isInstanceOf(IllegalArgumentException.class);
		assertThatThrownBy(() -> DetectionKeys.parseAnomaly("EVENT=not-a-uuid")).isInstanceOf(IllegalArgumentException.class);
	}

}
