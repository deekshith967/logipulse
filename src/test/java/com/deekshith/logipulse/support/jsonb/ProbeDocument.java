package com.deekshith.logipulse.support.jsonb;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;

/** Typed JSON document covering nested objects, arrays, nulls and numeric edge cases. */
public record ProbeDocument(
		String name,
		Location location,
		List<String> tags,
		List<Location> stops,
		String missing,
		BigDecimal amount,
		long bigCount,
		double ratio,
		Integer optionalCount,
		Instant occurredAt) {

	public record Location(String code, double lat, double lon) {
	}

}
