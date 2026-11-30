package com.deekshith.logipulse.apikey;

import java.util.UUID;

/**
 * Revoking this key would leave its tenant without any active API key. Nothing could undo that through the API:
 * every request needs an active key, and the bootstrap command only creates new tenants.
 */
public class LastActiveApiKeyException extends RuntimeException {

	public LastActiveApiKeyException(UUID keyId) {
		super("API key " + keyId + " is the tenant's last active key");
	}

}
