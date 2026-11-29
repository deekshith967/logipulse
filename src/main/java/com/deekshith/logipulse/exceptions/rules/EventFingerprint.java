package com.deekshith.logipulse.exceptions.rules;

import com.deekshith.logipulse.shipment.state.RecordedEvent;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;

/**
 * {@code LP-EVENT-FP/1}: a deterministic, unambiguous fingerprint of an event's natural key.
 *
 * <pre>
 * fingerprint = lowercase hex( SHA-256( encode ) )
 * encode      = ascii("LP-EVENT-FP/1")
 *             || field(event_type)        UTF-8
 *             || field(occurred_at)       UTC, exactly 6 fractional digits (DetectionKeys.format)
 *             || field(location)          nullable
 *             || field(payload_sha256)    the 32 raw bytes of SHA-256(canonical payload UTF-8)
 * field(null)  = 0x00
 * field(bytes) = 0x01 || uint32 big-endian length || bytes
 * </pre>
 *
 * Length prefixes make delimiter characters in any field harmless, and null differs from the empty
 * string. payload_sha256 is the same hash stored in events.payload_sha256 (SHA-256 of the canonical
 * payload text), so the stored hash and this fingerprint always agree.
 */
public final class EventFingerprint {

	static final String VERSION = "LP-EVENT-FP/1";

	private EventFingerprint() {
	}

	public static String of(RecordedEvent event) {
		return HexFormat.of().formatHex(sha256(encode(event)));
	}

	static byte[] encode(RecordedEvent event) {
		ByteArrayOutputStream out = new ByteArrayOutputStream();
		out.writeBytes(VERSION.getBytes(StandardCharsets.US_ASCII));
		field(out, event.eventType().getBytes(StandardCharsets.UTF_8));
		field(out, DetectionKeys.format(event.occurredAt()).getBytes(StandardCharsets.UTF_8));
		field(out, event.location() == null ? null : event.location().getBytes(StandardCharsets.UTF_8));
		field(out, sha256(event.canonicalPayload().getBytes(StandardCharsets.UTF_8)));
		return out.toByteArray();
	}

	private static void field(ByteArrayOutputStream out, byte[] bytes) {
		if (bytes == null) {
			out.write(0x00);
			return;
		}
		out.write(0x01);
		int n = bytes.length;
		out.write((n >>> 24) & 0xff);
		out.write((n >>> 16) & 0xff);
		out.write((n >>> 8) & 0xff);
		out.write(n & 0xff);
		out.writeBytes(bytes);
	}

	static byte[] sha256(byte[] bytes) {
		try {
			return MessageDigest.getInstance("SHA-256").digest(bytes);
		}
		catch (NoSuchAlgorithmException e) {
			throw new IllegalStateException("SHA-256 is required by every Java platform", e);
		}
	}

}
