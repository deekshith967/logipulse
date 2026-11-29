package com.deekshith.logipulse.apikey;

import java.util.UUID;

/** Also thrown for keys that exist but belong to another tenant, so existence is never revealed. */
public class ApiKeyNotFoundException extends RuntimeException {

	public ApiKeyNotFoundException(UUID keyId) {
		super("API key not found: " + keyId);
	}

}
