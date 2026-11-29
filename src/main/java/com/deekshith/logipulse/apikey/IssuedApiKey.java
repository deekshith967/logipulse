package com.deekshith.logipulse.apikey;

/**
 * A newly issued key: its stored metadata plus the plaintext, which exists only in this object and
 * must be handed to the caller once and then discarded. {@code toString()} redacts the plaintext.
 */
public record IssuedApiKey(ApiKey key, String plaintext) {

	@Override
	public String toString() {
		return "IssuedApiKey[" + key + ", plaintext=<redacted>]";
	}

}
