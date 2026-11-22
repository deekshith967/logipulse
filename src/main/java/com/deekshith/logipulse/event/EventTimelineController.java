package com.deekshith.logipulse.event;

import com.deekshith.logipulse.shipment.ShipmentNotFoundException;
import com.deekshith.logipulse.tenancy.TenantContext;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.HttpStatus;
import org.springframework.http.ProblemDetail;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RestController;

/** {@code GET /v1/shipments/{shipmentRef}/timeline} for the authenticated tenant. */
@RestController
class EventTimelineController {

	private final EventTimelineService timelines;

	EventTimelineController(EventTimelineService timelines) {
		this.timelines = timelines;
	}

	@GetMapping("/v1/shipments/{shipmentRef}/timeline")
	EventTimelineService.Timeline timeline(@PathVariable String shipmentRef, HttpServletRequest request) {
		if (!request.getParameterMap().isEmpty()) {
			throw new IngestRequest.InvalidRequestException("This endpoint takes no query parameters");
		}
		return timelines.timeline(TenantContext.requireTenantId(), shipmentRef);
	}

	/** Same body as the shipment detail 404, for unknown and other-tenant refs alike. */
	@ExceptionHandler(ShipmentNotFoundException.class)
	ProblemDetail notFound(ShipmentNotFoundException e) {
		return ProblemDetail.forStatusAndDetail(HttpStatus.NOT_FOUND, e.getMessage());
	}

	@ExceptionHandler(IngestRequest.InvalidRequestException.class)
	ProblemDetail invalid(IngestRequest.InvalidRequestException e) {
		return ProblemDetail.forStatusAndDetail(HttpStatus.BAD_REQUEST, e.getMessage());
	}

}
