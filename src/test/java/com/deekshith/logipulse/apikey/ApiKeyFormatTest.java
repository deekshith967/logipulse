package com.deekshith.logipulse.apikey;

import static org.assertj.core.api.Assertions.assertThat;

import java.security.SecureRandom;
import java.util.Base64;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.Set;
import org.junit.jupiter.api.Test;

/** Plain unit tests: the key format has no Spring or database dependency. */
class ApiKeyFormatTest {

	private final SecureRandom random = new SecureRandom();

	@Test
	void generatedKeyHasDocumentedShape() {
		ApiKeyFormat.Generated key = ApiKeyFormat.generate(random);

		assertThat(key.plaintext()).hasSize(ApiKeyFormat.KEY_LENGTH)
			.startsWith("lp_")
			.matches("lp_[0-9a-f]{8}_[A-Za-z0-9_-]{43}");
		assertThat(key.prefix()).hasSize(ApiKeyFormat.PREFIX_LENGTH).isEqualTo(key.plaintext().substring(0, 11));
		assertThat(ApiKeyFormat.isWellFormed(key.plaintext())).isTrue();
		assertThat(ApiKeyFormat.prefixOf(key.plaintext())).contains(key.prefix());
	}

	@Test
	void secretPartDecodesToExactly32RandomBytes() {
		ApiKeyFormat.Generated key = ApiKeyFormat.generate(random);
		String secret = key.plaintext().substring(ApiKeyFormat.PREFIX_LENGTH + 1);

		byte[] decoded = Base64.getUrlDecoder().decode(secret);

		assertThat(decoded).hasSize(32);
		assertThat(ApiKeyFormat.SECRET_BYTES).isEqualTo(32);
	}

	@Test
	void keysAreUniqueAcrossManyGenerations() {
		Set<String> keys = new HashSet<>();
		Set<String> secrets = new HashSet<>();
		for (int i = 0; i < 10_000; i++) {
			String plaintext = ApiKeyFormat.generate(random).plaintext();
			keys.add(plaintext);
			secrets.add(plaintext.substring(ApiKeyFormat.PREFIX_LENGTH + 1));
		}
		assertThat(keys).hasSize(10_000);
		assertThat(secrets).hasSize(10_000);
	}

	@Test
	void hashIsSha256OfTheCompleteKey() {
		// FIPS 180-2 test vector
		assertThat(HexFormat.of().formatHex(ApiKeyFormat.sha256("abc")))
			.isEqualTo("ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad");

		ApiKeyFormat.Generated key = ApiKeyFormat.generate(random);
		assertThat(key.sha256()).hasSize(32).isEqualTo(ApiKeyFormat.sha256(key.plaintext()));
		assertThat(key.sha256()).isNotEqualTo(ApiKeyFormat.sha256(key.prefix()));
	}

	@Test
	void malformedValuesAreRejected() {
		String valid = ApiKeyFormat.generate(random).plaintext();
		assertThat(ApiKeyFormat.isWellFormed(null)).isFalse();
		assertThat(ApiKeyFormat.isWellFormed("")).isFalse();
		assertThat(ApiKeyFormat.isWellFormed(valid + "x")).isFalse();
		assertThat(ApiKeyFormat.isWellFormed(valid.substring(1))).isFalse();
		assertThat(ApiKeyFormat.isWellFormed("xx" + valid.substring(2))).isFalse();
		assertThat(ApiKeyFormat.isWellFormed(valid.toUpperCase())).isFalse();
		assertThat(ApiKeyFormat.isWellFormed(" " + valid.substring(1))).isFalse();
		assertThat(ApiKeyFormat.isWellFormed(valid.substring(0, 54) + "="))
			.isFalse();
		assertThat(ApiKeyFormat.prefixOf("garbage")).isEmpty();
	}

	@Test
	void toStringNeverRevealsPlaintext() {
		ApiKeyFormat.Generated key = ApiKeyFormat.generate(random);
		String secret = key.plaintext().substring(ApiKeyFormat.PREFIX_LENGTH + 1);
		assertThat(key.toString()).contains(key.prefix()).doesNotContain(secret);
	}

}
