package com.deekshith.logipulse.event;

/** The Idempotency-Key was already used by this tenant for a request with a different body. */
public class IdempotencyConflictException extends RuntimeException {

	public IdempotencyConflictException() {
		super("Idempotency-Key was already used with a different request");
	}

}
