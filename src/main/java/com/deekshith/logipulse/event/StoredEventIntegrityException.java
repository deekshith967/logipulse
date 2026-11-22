package com.deekshith.logipulse.event;

import org.springframework.dao.NonTransientDataAccessException;

/**
 * A stored event no longer matches its own integrity data (its payload does not hash to
 * payload_sha256). Never retried or worked around: derivation stops and the transaction rolls back.
 * A {@link org.springframework.dao.DataAccessException} on purpose, so repository exception
 * translation keeps it as is instead of re-labelling it as an API usage error.
 */
public class StoredEventIntegrityException extends NonTransientDataAccessException {

	public StoredEventIntegrityException(String message) {
		super(message);
	}

}
