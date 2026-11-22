package com.deekshith.logipulse.exceptions.rules;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;

/**
 * An exception whose condition currently holds. The caller inserts it with
 * {@code ON CONFLICT DO NOTHING}; the database's episode key and one-active index are authoritative
 * (an episode resolved earlier is never reopened). {@code disposition} is the evaluator's view from the
 * active records it was given, for logging and tests.
 *
 * @param details rule inputs at detection time, in a fixed order; stored once and never rewritten
 */
public record Candidate(ExceptionType type, String detectionKey, Map<String, String> details, Disposition disposition) {

	public enum Disposition {

		/** No active record conflicts; insert (unless this episode was resolved before). */
		INSERT,

		/** An active record with the same detection key exists. */
		ALREADY_ACTIVE,

		/** STALLED/LATE only: another episode of the same type is active; suppressed until it is resolved. */
		BLOCKED

	}

	public Candidate {
		Objects.requireNonNull(type, "type");
		Objects.requireNonNull(detectionKey, "detectionKey");
		Objects.requireNonNull(disposition, "disposition");
		details = Collections.unmodifiableMap(new LinkedHashMap<>(details));
	}

}
