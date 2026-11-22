package com.deekshith.logipulse.tenant;

import java.time.Clock;
import java.util.UUID;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class TenantService {

	private final TenantRepository tenants;

	private final Clock clock;

	TenantService(TenantRepository tenants, Clock clock) {
		this.tenants = tenants;
		this.clock = clock;
	}

	@Transactional
	public Tenant create(String name) {
		String trimmed = name == null ? "" : name.strip();
		if (trimmed.isEmpty()) {
			throw new IllegalArgumentException("Tenant name must not be blank");
		}
		if (trimmed.length() > Tenant.MAX_NAME_LENGTH) {
			throw new IllegalArgumentException("Tenant name must be at most " + Tenant.MAX_NAME_LENGTH + " characters");
		}
		Tenant tenant = new Tenant(UUID.randomUUID(), trimmed, clock.instant());
		tenants.add(tenant);
		return tenant;
	}

	/** Pass only the authenticated tenant's id (or one this process just created). */
	@Transactional(readOnly = true)
	public Tenant get(UUID tenantId) {
		return tenants.findById(tenantId).orElseThrow(() -> new TenantNotFoundException(tenantId));
	}

	@Transactional(readOnly = true)
	public boolean exists(UUID tenantId) {
		return tenants.findById(tenantId).isPresent();
	}

}
