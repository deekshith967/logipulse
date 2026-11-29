package com.deekshith.logipulse.tenancy;

import java.util.Objects;
import java.util.UUID;

/** Who the current request is authenticated as. Contains no secret material. */
public record AuthenticatedTenant(UUID tenantId, UUID apiKeyId, String keyPrefix) {

	public AuthenticatedTenant {
		Objects.requireNonNull(tenantId, "tenantId");
		Objects.requireNonNull(apiKeyId, "apiKeyId");
		Objects.requireNonNull(keyPrefix, "keyPrefix");
	}

}
