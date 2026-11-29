package com.deekshith.logipulse.exceptions;

import com.deekshith.logipulse.exceptions.ExceptionLifecycleService.ExceptionNotFoundException;
import com.deekshith.logipulse.exceptions.ExceptionLifecycleService.ExceptionStateConflictException;
import com.deekshith.logipulse.tenancy.AuthenticatedTenant;
import com.deekshith.logipulse.tenancy.TenantContext;
import jakarta.servlet.http.HttpServletRequest;
import java.util.List;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.http.ProblemDetail;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

/**
 * Exception records of the authenticated tenant (API-key filter on /v1/*). The tenant and the actor always
 * come from {@link TenantContext}; another tenant's record behaves exactly like an unknown id (404).
 * Thin: parsing, one service call.
 * <ul>
 * <li>{@code GET /v1/exceptions}: status (ACTIVE default = OPEN+ACKNOWLEDGED, OPEN, ACKNOWLEDGED, RESOLVED,
 * ALL), type, shipmentRef, page, size (20 / max 100).</li>
 * <li>{@code GET /v1/exceptions/{id}}</li>
 * <li>{@code POST /v1/exceptions/{id}/acknowledge}: 200; repeat 200 unchanged; on RESOLVED 409.</li>
 * <li>{@code POST /v1/exceptions/{id}/resolve} with {@code {"resolutionNote": "..."}}: 200; repeat 409;
 * missing or invalid note 400.</li>
 * </ul>
 */
@RestController
class ExceptionController {

	private final ExceptionLifecycleService exceptions;

	ExceptionController(ExceptionLifecycleService exceptions) {
		this.exceptions = exceptions;
	}

	record PageResponse(List<ExceptionView> content, int page, int size, long totalElements, long totalPages) {
	}

	record ResolveRequest(String resolutionNote) {
	}

	@GetMapping("/v1/exceptions")
	PageResponse list(HttpServletRequest request) {
		ExceptionQuery query = ExceptionQuery.parse(request.getParameterMap());
		ExceptionReadRepository.Page page = exceptions.list(TenantContext.requireTenantId(), query);
		long totalPages = (page.totalElements() + query.size() - 1) / query.size();
		return new PageResponse(page.content(), query.page(), query.size(), page.totalElements(), totalPages);
	}

	@GetMapping("/v1/exceptions/{id}")
	ExceptionView get(@PathVariable UUID id, HttpServletRequest request) {
		rejectQueryParameters(request);
		return exceptions.get(TenantContext.requireTenantId(), id);
	}

	@PostMapping("/v1/exceptions/{id}/acknowledge")
	ExceptionView acknowledge(@PathVariable UUID id, HttpServletRequest request) {
		rejectQueryParameters(request);
		AuthenticatedTenant caller = TenantContext.require();
		return exceptions.acknowledge(caller.tenantId(), id, caller.apiKeyId());
	}

	@PostMapping("/v1/exceptions/{id}/resolve")
	ExceptionView resolve(@PathVariable UUID id, @RequestBody ResolveRequest body, HttpServletRequest request) {
		rejectQueryParameters(request);
		AuthenticatedTenant caller = TenantContext.require();
		return exceptions.resolve(caller.tenantId(), id, caller.apiKeyId(), body.resolutionNote());
	}

	private static void rejectQueryParameters(HttpServletRequest request) {
		if (!request.getParameterMap().isEmpty()) {
			throw new ExceptionQuery.InvalidQueryException("This endpoint takes no query parameters");
		}
	}

	@ExceptionHandler(ExceptionNotFoundException.class)
	ProblemDetail notFound(ExceptionNotFoundException e) {
		return ProblemDetail.forStatusAndDetail(HttpStatus.NOT_FOUND, e.getMessage());
	}

	@ExceptionHandler(ExceptionStateConflictException.class)
	ProblemDetail conflict(ExceptionStateConflictException e) {
		return ProblemDetail.forStatusAndDetail(HttpStatus.CONFLICT, e.getMessage());
	}

	@ExceptionHandler(ExceptionQuery.InvalidQueryException.class)
	ProblemDetail invalid(ExceptionQuery.InvalidQueryException e) {
		return ProblemDetail.forStatusAndDetail(HttpStatus.BAD_REQUEST, e.getMessage());
	}

}
