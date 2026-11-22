package com.deekshith.logipulse.apikey;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.HexFormat;
import java.util.Optional;
import java.util.regex.Pattern;

/**
 * Pure-Java API key format: generation, parsing and hashing. No Spring, no I/O.
 * <p>
 * Format: {@code lp_<publicId>_<secret>}
 * <ul>
 * <li>{@code publicId}: 8 lowercase hex chars from 4 random bytes. Non-secret; together with the
 * {@code lp_} scheme it is the stored {@code key_prefix} (11 chars) used to identify a key in logs
 * and listings.</li>
 * <li>{@code secret}: 32 random bytes, base64url without padding (43 chars). The publicId is drawn
 * separately, so the prefix reveals none of the secret's 256 bits.</li>
 * </ul>
 * The stored hash is SHA-256 over the UTF-8 bytes of the complete key string.
 */
public final class ApiKeyFormat {

	public static final String SCHEME = "lp_";

	public static final int SECRET_BYTES = 32;

	static final int PUBLIC_ID_BYTES = 4;

	public static final int PREFIX_LENGTH = SCHEME.length() + PUBLIC_ID_BYTES * 2; // 11

	private static final int SECRET_CHARS = 43; // ceil(32 * 4 / 3) without padding

	public static final int KEY_LENGTH = PREFIX_LENGTH + 1 + SECRET_CHARS; // 55

	private static final Pattern FORMAT = Pattern.compile("lp_[0-9a-f]{8}_[A-Za-z0-9_-]{43}");

	private static final Base64.Encoder ENCODER = Base64.getUrlEncoder().withoutPadding();

	private ApiKeyFormat() {
	}

	/** A freshly generated key. {@code toString()} never reveals the plaintext. */
	public record Generated(String plaintext, String prefix, byte[] sha256) {

		@Override
		public String toString() {
			return "Generated[prefix=" + prefix + ", plaintext=<redacted>]";
		}

	}

	public static Generated generate(SecureRandom random) {
		byte[] publicId = new byte[PUBLIC_ID_BYTES];
		byte[] secret = new byte[SECRET_BYTES];
		random.nextBytes(publicId);
		random.nextBytes(secret);
		String prefix = SCHEME + HexFormat.of().formatHex(publicId);
		String plaintext = prefix + "_" + ENCODER.encodeToString(secret);
		return new Generated(plaintext, prefix, sha256(plaintext));
	}

	/** True only for strings shaped exactly like a key this application generates. */
	public static boolean isWellFormed(String presented) {
		return presented != null && presented.length() == KEY_LENGTH && FORMAT.matcher(presented).matches();
	}

	/** The non-secret prefix of a well-formed key, safe to log. */
	public static Optional<String> prefixOf(String presented) {
		return isWellFormed(presented) ? Optional.of(presented.substring(0, PREFIX_LENGTH)) : Optional.empty();
	}

	public static byte[] sha256(String fullKey) {
		try {
			return MessageDigest.getInstance("SHA-256").digest(fullKey.getBytes(StandardCharsets.UTF_8));
		}
		catch (NoSuchAlgorithmException e) {
			throw new IllegalStateException("SHA-256 is required by every Java platform", e);
		}
	}

}
