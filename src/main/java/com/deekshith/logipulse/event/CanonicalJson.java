package com.deekshith.logipulse.event;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import tools.jackson.core.JacksonException;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.cfg.JsonNodeFeature;
import tools.jackson.databind.json.JsonMapper;

/**
 * Deterministic JSON canonicalization and hashing. Pure Java plus Jackson 3; no Spring.
 * <p>
 * This class owns its parser configuration and writes the canonical text itself, so the HTTP
 * {@code JsonMapper} (or any {@code spring.jackson.*} setting) can never change a hash.
 * <h2>Rules</h2>
 * <ul>
 * <li><b>Objects:</b> members sorted by key, comparing UTF-16 code units ({@link String#compareTo},
 * as in RFC 8785). Duplicate keys are rejected, not resolved.</li>
 * <li><b>Arrays:</b> element order preserved.</li>
 * <li><b>null:</b> preserved, both as values and as object members ({@code {"a":null}} differs
 * from {@code {}}).</li>
 * <li><b>Numbers:</b> parsed as {@link BigDecimal} (never double), then written by <em>numeric
 * value</em>: trailing fractional zeros and exponent notation carry no meaning. So {@code 1},
 * {@code 1.0}, {@code 1.00}, {@code 1e0} and {@code 10e-1} all canonicalize to {@code 1};
 * {@code 0}, {@code -0} and {@code 0.0} to {@code 0}; {@code 1.50} to {@code 1.5};
 * {@code 1e2} to {@code 100}. Output is plain decimal notation, no exponent. Numbers needing more
 * than {@value #MAX_SCALE} digits on either side of the decimal point are rejected.</li>
 * <li><b>Strings:</b> only {@code "}, {@code \} and control characters U+0000..U+001F are
 * escaped (as {@code \b \t \n \f \r}, otherwise as a six-character backslash-u escape with lowercase hex); everything else is
 * literal UTF-8, including {@code /} and non-ASCII. Unpaired surrogates are rejected. U+0000 is
 * rejected because PostgreSQL jsonb cannot store it.</li>
 * <li><b>Whitespace:</b> none.</li>
 * </ul>
 * The hash is SHA-256 over the UTF-8 bytes of the canonical text.
 */
public final class CanonicalJson {

	static final int MAX_SCALE = 1000;

	private static final JsonMapper PARSER = JsonMapper.builder()
		.enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
		.enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS)
		.enable(DeserializationFeature.USE_BIG_INTEGER_FOR_INTS)
		.enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
		.enable(JsonNodeFeature.USE_BIG_DECIMAL_FOR_FLOATS)
		.enable(JsonNodeFeature.READ_NULL_PROPERTIES)
		.disable(JsonNodeFeature.STRIP_TRAILING_BIGDECIMAL_ZEROES)
		.build();

	private CanonicalJson() {
	}

	/** Thrown for input that is not JSON or cannot be represented canonically. */
	public static final class InvalidJsonException extends RuntimeException {

		InvalidJsonException(String message, Throwable cause) {
			super(message, cause);
		}

	}

	/** Parses strictly (duplicate keys, trailing content and non-JSON numbers are errors). */
	public static JsonNode parse(byte[] json) {
		try {
			JsonNode node = PARSER.readTree(json);
			if (node == null || node.isMissingNode()) {
				throw new InvalidJsonException("Empty JSON document", null);
			}
			return node;
		}
		catch (JacksonException e) {
			throw new InvalidJsonException("Malformed JSON: " + e.getOriginalMessage(), e);
		}
	}

	public static JsonNode parse(String json) {
		return parse(json.getBytes(StandardCharsets.UTF_8));
	}

	public static String canonicalize(JsonNode node) {
		StringBuilder out = new StringBuilder();
		write(node, out);
		return out.toString();
	}

	public static String canonicalize(String json) {
		return canonicalize(parse(json));
	}

	public static byte[] sha256(String canonical) {
		try {
			return MessageDigest.getInstance("SHA-256").digest(canonical.getBytes(StandardCharsets.UTF_8));
		}
		catch (NoSuchAlgorithmException e) {
			throw new IllegalStateException("SHA-256 is required by every Java platform", e);
		}
	}

	private static void write(JsonNode node, StringBuilder out) {
		switch (node.getNodeType()) {
			case OBJECT -> writeObject(node, out);
			case ARRAY -> {
				out.append('[');
				boolean first = true;
				for (JsonNode element : node.values()) {
					if (!first) {
						out.append(',');
					}
					first = false;
					write(element, out);
				}
				out.append(']');
			}
			case STRING -> writeString(node.stringValue(), out);
			case NUMBER -> out.append(canonicalNumber(node.decimalValue()));
			case BOOLEAN -> out.append(node.booleanValue() ? "true" : "false");
			case NULL -> out.append("null");
			default -> throw new InvalidJsonException("Unsupported JSON node type: " + node.getNodeType(), null);
		}
	}

	private static void writeObject(JsonNode node, StringBuilder out) {
		List<Map.Entry<String, JsonNode>> members = new ArrayList<>(node.properties());
		members.sort(Map.Entry.comparingByKey());
		out.append('{');
		boolean first = true;
		for (Map.Entry<String, JsonNode> member : members) {
			if (!first) {
				out.append(',');
			}
			first = false;
			writeString(member.getKey(), out);
			out.append(':');
			write(member.getValue(), out);
		}
		out.append('}');
	}

	static String canonicalNumber(BigDecimal value) {
		if (value.signum() == 0) {
			return "0";
		}
		BigDecimal stripped = value.stripTrailingZeros();
		int integerDigits = stripped.precision() - stripped.scale();
		if (stripped.scale() > MAX_SCALE || integerDigits > MAX_SCALE) {
			throw new InvalidJsonException("Number out of supported range", null);
		}
		return stripped.toPlainString();
	}

	private static void writeString(String value, StringBuilder out) {
		out.append('"');
		for (int i = 0; i < value.length(); i++) {
			char c = value.charAt(i);
			if (Character.isHighSurrogate(c)) {
				if (i + 1 >= value.length() || !Character.isLowSurrogate(value.charAt(i + 1))) {
					throw new InvalidJsonException("Unpaired surrogate in string", null);
				}
				out.append(c).append(value.charAt(++i));
				continue;
			}
			if (Character.isLowSurrogate(c)) {
				throw new InvalidJsonException("Unpaired surrogate in string", null);
			}
			switch (c) {
				case '"' -> out.append("\\\"");
				case '\\' -> out.append("\\\\");
				case '\b' -> out.append("\\b");
				case '\t' -> out.append("\\t");
				case '\n' -> out.append("\\n");
				case '\f' -> out.append("\\f");
				case '\r' -> out.append("\\r");
				case '\u0000' -> throw new InvalidJsonException("U+0000 is not supported in strings", null);
				default -> {
					if (c < 0x20) {
						out.append(String.format("\\u%04x", (int) c));
					}
					else {
						out.append(c);
					}
				}
			}
		}
		out.append('"');
	}

}
