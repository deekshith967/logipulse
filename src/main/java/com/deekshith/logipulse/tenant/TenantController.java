package com.deekshith.logipulse.tenant;

import com.deekshith.logipulse.tenancy.TenantContext;
import java.time.Instant;
import java.util.UUID;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * The authenticated tenant's own record. There is deliberately no {@code /v1/tenants/{id}}: the
 * tenant is always the one bound to the API key.
 */
@RestController
class TenantController {

	private final TenantService tenants;

	TenantController(TenantService tenants) {
		this.tenants = tenants;
	}

	@GetMapping("/v1/tenant")
	TenantResponse current() {
		Tenant tenant = tenants.get(TenantContext.requireTenantId());
		return new TenantResponse(tenant.getId(), tenant.getName(), tenant.getCreatedAt());
	}

	record TenantResponse(UUID id, String name, Instant createdAt) {
	}

}
