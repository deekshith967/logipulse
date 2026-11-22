package com.deekshith.logipulse.event;

import com.deekshith.logipulse.shipment.ShipmentNotFoundException;
import com.deekshith.logipulse.shipment.state.EventTimestamp;
import com.deekshith.logipulse.tenancy.TenantContext;
import jakarta.servlet.http.HttpServletRequest;
import java.time.Instant;
import java.util.Map;
import org.springframework.http.HttpStatus;
import org.springframework.http.ProblemDetail;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RestController;

/**
 * {@code GET /v1/shipments/{shipmentRef}/state?asOf=<timestamp>}: historical state of the authenticated
 * tenant's shipment. {@code asOf} is required and validated with the same rule as event times
 * ({@link EventTimestamp}: ISO-8601 with offset, at most microsecond precision, 1970-9999); a '+' offset
 * must be URL-encoded as {@code %2B}. Only {@code asOf} is accepted, exactly once.
 */
@RestController
class ShipmentReplayController {

	static final String AS_OF = "asOf";

	private final ShipmentReplayService replay;

	ShipmentReplayController(ShipmentReplayService replay) {
		this.replay = replay;
	}

	@GetMapping("/v1/shipments/{shipmentRef}/state")
	ShipmentReplayService.HistoricalState state(@PathVariable String shipmentRef, HttpServletRequest request) {
		return replay.stateAsOf(TenantContext.requireTenantId(), shipmentRef, asOf(request.getParameterMap()));
	}

	static Instant asOf(Map<String, String[]> params) {
		for (String name : params.keySet()) {
			if (!AS_OF.equals(name)) {
				throw new IngestRequest.InvalidRequestException("Unknown query parameter '"
						+ (name.length() <= 50 ? name : name.substring(0, 50) + "...") + "'; allowed: asOf");
			}
		}
		String[] values = params.get(AS_OF);
		if (values == null) {
			throw new IngestRequest.InvalidRequestException("asOf is required, e.g. asOf=2026-01-01T00:00:00Z");
		}
		if (values.length != 1) {
			throw new IngestRequest.InvalidRequestException("Query parameter 'asOf' must be given exactly once");
		}
		try {
			return EventTimestamp.parse(values[0]);
		}
		catch (EventTimestamp.InvalidTimestampException e) {
			throw new IngestRequest.InvalidRequestException(switch (e.problem()) {
				case FORMAT -> "asOf must be an ISO-8601 timestamp with offset, e.g. 2026-01-01T10:15:30Z (encode '+' as %2B)";
				case PRECISION -> "asOf supports at most microsecond precision";
				case RANGE -> "asOf is out of range";
			});
		}
	}

	/** Same body as the shipment detail and timeline 404, for unknown and other-tenant refs alike. */
	@ExceptionHandler(ShipmentNotFoundException.class)
	ProblemDetail notFound(ShipmentNotFoundException e) {
		return ProblemDetail.forStatusAndDetail(HttpStatus.NOT_FOUND, e.getMessage());
	}

	@ExceptionHandler(IngestRequest.InvalidRequestException.class)
	ProblemDetail invalid(IngestRequest.InvalidRequestException e) {
		return ProblemDetail.forStatusAndDetail(HttpStatus.BAD_REQUEST, e.getMessage());
	}

}
