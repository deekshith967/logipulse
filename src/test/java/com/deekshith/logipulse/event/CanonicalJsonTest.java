package com.deekshith.logipulse.event;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.HexFormat;
import java.util.List;
import org.junit.jupiter.api.Test;

/** Plain unit tests: canonicalization has no Spring or database dependency. */
class CanonicalJsonTest {

	private static String canon(String json) {
		return CanonicalJson.canonicalize(json);
	}

	@Test
	void goldenVectorPinsTheExactCanonicalBytesAndHash() {
		// Hash computed independently (PowerShell, .NET SHA256) over the expected canonical text.
		String input = """
				{ "s" : "caf\\u00e9 \\"q\\" \\\\ \\/",
				  "n" : -0.50, "e" : 1E2,
				  "b" : [ 3, { "z" : null, "a" : 1.0 } ],
				  "a" : "x" }
				""";
		String canonical = canon(input);

		assertThat(canonical).isEqualTo("{\"a\":\"x\",\"b\":[3,{\"a\":1,\"z\":null}],\"e\":100,\"n\":-0.5,\"s\":\"café \\\"q\\\" \\\\ /\"}");
		assertThat(HexFormat.of().formatHex(CanonicalJson.sha256(canonical)))
			.isEqualTo("6869c6d2ca0c1c45d97746228d7ccad3e983252e2db30445df4a4fff772b840a");
	}

	@Test
	void objectKeysAreSortedRecursivelyByUtf16CodeUnits() {
		assertThat(canon("{\"b\":1,\"a\":{\"d\":1,\"c\":2},\"B\":0,\"\":3}")).isEqualTo("{\"\":3,\"B\":0,\"a\":{\"c\":2,\"d\":1},\"b\":1}");
		// U+00E9 (é) sorts after 'z'; U+1F600 (surrogate pair, D83D...) sorts after U+FB01 (ﬁ) by code units.
		assertThat(canon("{\"é\":1,\"z\":2,\"\uD83D\uDE00\":3,\"\uFB01\":4}")).isEqualTo("{\"z\":2,\"é\":1,\"\uD83D\uDE00\":3,\"\uFB01\":4}");
	}

	@Test
	void arrayOrderIsPreserved() {
		assertThat(canon("[3,1,2,[\"b\",\"a\"]]")).isEqualTo("[3,1,2,[\"b\",\"a\"]]");
		assertThat(canon("[1,2]")).isNotEqualTo(canon("[2,1]"));
	}

	@Test
	void nullValuesArePreservedAndDistinctFromAbsence() {
		assertThat(canon("{\"a\":null,\"b\":[null]}")).isEqualTo("{\"a\":null,\"b\":[null]}");
		assertThat(canon("{\"a\":null}")).isNotEqualTo(canon("{}"));
	}

	@Test
	void numbersAreCanonicalizedByNumericValue() {
		// Documented rule: 1 and 1.0 are the same number and canonicalize identically.
		for (String one : List.of("1", "1.0", "1.00", "1e0", "1E0", "10e-1", "0.1e1")) {
			assertThat(canon("{\"n\":" + one + "}")).as(one).isEqualTo("{\"n\":1}");
		}
		for (String zero : List.of("0", "-0", "0.0", "-0.0", "0e10")) {
			assertThat(canon("[" + zero + "]")).as(zero).isEqualTo("[0]");
		}
		assertThat(canon("[1.50]")).isEqualTo("[1.5]");
		assertThat(canon("[-1.50]")).isEqualTo("[-1.5]");
		assertThat(canon("[1e2]")).isEqualTo("[100]");
		assertThat(canon("[1.5e-3]")).isEqualTo("[0.0015]");
		assertThat(canon("[100]")).isEqualTo("[100]");
	}

	@Test
	void numbersNeverPassThroughDouble() {
		assertThat(canon("[12345678901234567890.123456789000]")).isEqualTo("[12345678901234567890.123456789]");
		assertThat(canon("[0.1]")).isEqualTo("[0.1]");
		assertThat(canon("[9007199254740993]")).isEqualTo("[9007199254740993]"); // 2^53 + 1, not representable as double
		assertThat(canon("[123456789012345678901234567890]")).isEqualTo("[123456789012345678901234567890]");
	}

	@Test
	void formattingAndKeyOrderDoNotChangeTheHash() {
		String a = "{\"weight\":{\"kg\":12.50,\"unit\":\"kg\"},\"tags\":[\"x\",\"y\"],\"note\":null}";
		String b = """
				{
				  "note"   : null,
				  "tags"   : [ "x", "y" ],
				  "weight" : { "unit": "kg", "kg": 1.25e1 }
				}
				""";
		assertThat(CanonicalJson.sha256(canon(a))).isEqualTo(CanonicalJson.sha256(canon(b)));
	}

	@Test
	void canonicalizationIsDeterministicAndIdempotent() {
		String input = "{\"z\":[{\"b\":2,\"a\":1}],\"a\":\"\\u20ac\",\"m\":1.10}";
		String once = canon(input);
		for (int i = 0; i < 100; i++) {
			assertThat(canon(input)).isEqualTo(once);
		}
		assertThat(canon(once)).isEqualTo(once);
	}

	@Test
	void stringsUseMinimalEscaping() {
		assertThat(canon("[\"a\\/b\"]")).isEqualTo("[\"a/b\"]");
		assertThat(canon("[\"\\u0041\\u00e9\\u20ac\"]")).isEqualTo("[\"Aé€\"]");
		assertThat(canon("[\"\\b\\t\\n\\f\\r\\u0001\\u001f\"]")).isEqualTo("[\"\\b\\t\\n\\f\\r\\u0001\\u001f\"]");
		assertThat(canon("[\"\\\"\\\\\"]")).isEqualTo("[\"\\\"\\\\\"]");
		assertThat(canon("[\"\\ud83d\\ude00\"]")).isEqualTo("[\"\uD83D\uDE00\"]");
	}

	@Test
	void rejectsInputThatCannotBeCanonicalizedSafely() {
		assertThatThrownBy(() -> canon("{\"a\":1,\"a\":2}")).isInstanceOf(CanonicalJson.InvalidJsonException.class);
		assertThatThrownBy(() -> canon("{\"a\":1} {}")).isInstanceOf(CanonicalJson.InvalidJsonException.class);
		assertThatThrownBy(() -> canon("{\"a\":")).isInstanceOf(CanonicalJson.InvalidJsonException.class);
		assertThatThrownBy(() -> canon("[NaN]")).isInstanceOf(CanonicalJson.InvalidJsonException.class);
		assertThatThrownBy(() -> canon("")).isInstanceOf(CanonicalJson.InvalidJsonException.class);
		assertThatThrownBy(() -> canon("[\"\\ud800\"]")).isInstanceOf(CanonicalJson.InvalidJsonException.class);
		assertThatThrownBy(() -> canon("[\"\\ude00x\"]")).isInstanceOf(CanonicalJson.InvalidJsonException.class);
		assertThatThrownBy(() -> canon("[\"\\u0000\"]")).isInstanceOf(CanonicalJson.InvalidJsonException.class);
	}

	@Test
	void hugeExponentsAreRejectedInsteadOfExpanded() {
		assertThatThrownBy(() -> canon("[1e1000000]")).isInstanceOf(CanonicalJson.InvalidJsonException.class)
			.hasMessageContaining("out of supported range");
		assertThatThrownBy(() -> canon("[1e-1000000]")).isInstanceOf(CanonicalJson.InvalidJsonException.class);
		assertThat(canon("[1e999]")).hasSize(1002); // "[" + 1 followed by 999 zeros + "]"
	}

}
