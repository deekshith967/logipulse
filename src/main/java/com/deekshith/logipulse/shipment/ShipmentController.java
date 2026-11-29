package com.deekshith.logipulse.shipment;

import com.deekshith.logipulse.shipment.ShipmentQueryParser.InvalidQueryException;
import com.deekshith.logipulse.tenancy.TenantContext;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.HttpStatus;
import org.springframework.http.ProblemDetail;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RestController;

/**
 * Read API for the authenticated tenant's shipments (protected by the API-key filter on /v1/*).
 * The tenant always comes from {@link TenantContext}; a shipment of another tenant behaves exactly
 * like one that does not exist (404). Thin: parsing, then one service call.
 * <p>
 * The literal {@code /v1/shipments/summary} route takes precedence over {@code /{shipmentRef}}; a
 * shipment whose ref is literally "summary" (or contains '/') is reachable via
 * {@code GET /v1/shipments?shipmentRef=...}.
 */
@RestController
class ShipmentController {

	private final ShipmentReadService shipments;

	ShipmentController(ShipmentReadService shipments) {
		this.shipments = shipments;
	}

	@GetMapping("/v1/shipments")
	ShipmentReadService.PageResult list(HttpServletRequest request) {
		return shipments.list(TenantContext.requireTenantId(), ShipmentQueryParser.parse(request.getParameterMap()));
	}

	@GetMapping("/v1/shipments/summary")
	ShipmentReadService.SummaryResult summary(HttpServletRequest request) {
		rejectQueryParameters(request);
		return shipments.summary(TenantContext.requireTenantId());
	}

	@GetMapping("/v1/shipments/{shipmentRef}")
	ShipmentView get(@PathVariable String shipmentRef, HttpServletRequest request) {
		rejectQueryParameters(request);
		return shipments.get(TenantContext.requireTenantId(), shipmentRef);
	}

	static void rejectQueryParameters(HttpServletRequest request) {
		if (!request.getParameterMap().isEmpty()) {
			throw new InvalidQueryException("This endpoint takes no query parameters");
		}
	}

	@ExceptionHandler(ShipmentNotFoundException.class)
	ProblemDetail notFound(ShipmentNotFoundException e) {
		return ProblemDetail.forStatusAndDetail(HttpStatus.NOT_FOUND, e.getMessage());
	}

	@ExceptionHandler(InvalidQueryException.class)
	ProblemDetail invalid(InvalidQueryException e) {
		return ProblemDetail.forStatusAndDetail(HttpStatus.BAD_REQUEST, e.getMessage());
	}

}
