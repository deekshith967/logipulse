package com.deekshith.logipulse.support;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.concurrent.atomic.AtomicReference;

/** Deterministic UTC clock for tests. Reset to {@link #DEFAULT} before every integration test. */
public final class MutableClock extends Clock {

	public static final Instant DEFAULT = Instant.parse("2026-01-01T00:00:00Z");

	private final AtomicReference<Instant> now = new AtomicReference<>(DEFAULT);

	public void set(Instant instant) {
		now.set(instant);
	}

	public Instant advance(Duration by) {
		return now.updateAndGet(i -> i.plus(by));
	}

	public void reset() {
		now.set(DEFAULT);
	}

	@Override
	public Instant instant() {
		return now.get();
	}

	@Override
	public ZoneId getZone() {
		return ZoneOffset.UTC;
	}

	@Override
	public Clock withZone(ZoneId zone) {
		if (ZoneOffset.UTC.equals(zone.normalized())) {
			return this;
		}
		throw new UnsupportedOperationException("The application runs in UTC");
	}

}
