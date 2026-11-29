package com.deekshith.logipulse.exceptions;

import com.fasterxml.jackson.annotation.JsonRawValue;
import java.time.Instant;
import java.util.UUID;

/**
 * Read model of one exception record (API DTO). Contains no tenant id. {@code details} is the stored
 * detection details JSON (written once by the worker, never rewritten), emitted verbatim. Actors are the
 * API keys that acknowledged / resolved the record, shown by id and non-secret prefix; they remain shown
 * after the key is revoked.
 */
public record ExceptionView(UUID id, UUID shipmentId, String shipmentRef, String type, String detectionKey, String status,
		@JsonRawValue String details, Instant openedAt, Instant acknowledgedAt, Actor acknowledgedBy, Instant resolvedAt,
		Actor resolvedBy, String resolutionNote, Instant conditionClearedAt) {

	public record Actor(UUID keyId, String keyPrefix) {
	}

}
