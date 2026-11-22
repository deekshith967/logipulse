package com.deekshith.logipulse.support.web;

import com.deekshith.logipulse.tenancy.AuthenticatedTenant;
import com.deekshith.logipulse.tenancy.TenantContext;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * TEST ONLY (lives in src/test). Lets HTTP tests observe the tenant context inside a protected
 * request and force an exception mid-request to prove the context is still cleared.
 */
@RestController
class TenantContextProbeController {

	static final String CONTEXT = "/v1/_probe/context";

	static final String FAIL = "/v1/_probe/fail";

	@GetMapping(CONTEXT)
	AuthenticatedTenant context() {
		return TenantContext.require();
	}

	@GetMapping(FAIL)
	String fail() {
		throw new IllegalStateException("probe failure inside an authenticated request");
	}

}
