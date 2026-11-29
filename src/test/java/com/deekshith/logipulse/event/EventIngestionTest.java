package com.deekshith.logipulse.event;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.hasSize;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.deekshith.logipulse.apikey.ApiKeyService;
import com.deekshith.logipulse.auth.ApiKeyAuthenticationFilter;
import com.deekshith.logipulse.support.PostgresIntegrationTest;
import com.deekshith.logipulse.tenant.TenantService;
import com.jayway.jsonpath.JsonPath;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import tools.jackson.databind.json.JsonMapper;

/** POST /v1/events through the real filter chain against PostgreSQL 17. */
class EventIngestionTest extends PostgresIntegrationTest {

	@Autowired
	MockMvc mvc;

	@Autowired
	TenantService tenants;

	@Autowired
	ApiKeyService apiKeys;

	@Autowired
	JdbcClient jdbc;

	@Autowired
	JsonMapper jsonMapper;

	UUID tenantA;

	UUID tenantB;

	String keyA;

	String keyB;

	@BeforeEach
	void tenants() {
		tenantA = tenants.create("Events A").getId();
		tenantB = tenants.create("Events B").getId();
		keyA = apiKeys.issue(tenantA, "a").plaintext();
		keyB = apiKeys.issue(tenantB, "b").plaintext();
	}

	static String body(String... events) {
		return "{\"events\":[" + String.join(",", events) + "]}";
	}

	static String event(String ref, String type, String occurredAt, String location, String payload) {
		return "{\"shipmentRef\":\"" + ref + "\",\"eventType\":\"" + type + "\",\"occurredAt\":\"" + occurredAt + "\""
				+ (location == null ? "" : ",\"location\":\"" + location + "\"")
				+ (payload == null ? "" : ",\"payload\":" + payload) + "}";
	}

	ResultActions postEvents(String apiKey, String idempotencyKey, String body) throws Exception {
		var request = post("/v1/events").contentType(MediaType.APPLICATION_JSON).content(body);
		if (apiKey != null) {
			request.header(ApiKeyAuthenticationFilter.HEADER, apiKey);
		}
		if (idempotencyKey != null) {
			request.header("Idempotency-Key", idempotencyKey);
		}
		return mvc.perform(request);
	}

	int count(String sql, Object... params) {
		var spec = jdbc.sql(sql);
		for (int i = 0; i < params.length; i++) {
			spec = spec.param(i + 1, params[i]);
		}
		return spec.query(Integer.class).single();
	}

	@Test
	void ingestsEventsAndCreatesShipmentWithProjection() throws Exception {
		Instant now = Instant.parse("2026-05-05T12:00:00Z");
		clock.set(now);
		String json = body(event("SHP-100", "PICKED_UP", "2026-05-05T08:00:00Z", "BLR", "{\"weightKg\":12.5,\"pieces\":[1,2]}"),
				event("SHP-100", "IN_TRANSIT", "2026-05-05T10:30:00.123456Z", null, null));

		String response = postEvents(keyA, "req-1", json).andExpect(status().isOk())
			.andExpect(header().string("Idempotent-Replayed", "false"))
			.andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
			.andExpect(jsonPath("$.receivedAt").value("2026-05-05T12:00:00Z"))
			.andExpect(jsonPath("$.created").value(2))
			.andExpect(jsonPath("$.duplicates").value(0))
			.andExpect(jsonPath("$.shipmentsCreated").value(1))
			.andExpect(jsonPath("$.events", hasSize(2)))
			.andExpect(jsonPath("$.events[0].status").value("CREATED"))
			.andExpect(jsonPath("$.events[1].index").value(1))
			.andReturn().getResponse().getContentAsString();
		String shipmentId = JsonPath.read(response, "$.events[0].shipmentId");
		assertThat((String) JsonPath.read(response, "$.events[1].shipmentId")).isEqualTo(shipmentId);

		Map<String, Object> shipment = jdbc.sql("select tenant_id, shipment_ref, event_count from shipments where id = :id")
			.param("id", UUID.fromString(shipmentId)).query().singleRow();
		assertThat(shipment).containsEntry("tenant_id", tenantA).containsEntry("shipment_ref", "SHP-100").containsEntry("event_count", 2);
		assertThat(timestamp("select created_at from shipments where id = ?", UUID.fromString(shipmentId))).isEqualTo(now);
		assertThat(timestamp("select first_occurred_at from shipments where id = ?", UUID.fromString(shipmentId)))
			.isEqualTo(Instant.parse("2026-05-05T08:00:00Z"));
		assertThat(timestamp("select last_occurred_at from shipments where id = ?", UUID.fromString(shipmentId)))
			.isEqualTo(Instant.parse("2026-05-05T10:30:00.123456Z"));

		Map<String, Object> stored = jdbc.sql("select event_type, location, payload::text as payload, payload_sha256 from events where id = :id")
			.param("id", UUID.fromString(JsonPath.read(response, "$.events[0].eventId")))
			.query().singleRow();
		assertThat(stored).containsEntry("event_type", "PICKED_UP").containsEntry("location", "BLR");
		assertThat(timestamp("select received_at from events where id = ?", UUID.fromString(JsonPath.read(response, "$.events[0].eventId"))))
			.isEqualTo(now);
		// Stored payload and hash agree: re-canonicalizing what PostgreSQL returns reproduces the hash.
		String recanonical = CanonicalJson.canonicalize((String) stored.get("payload"));
		assertThat(recanonical).isEqualTo("{\"pieces\":[1,2],\"weightKg\":12.5}");
		assertThat((byte[]) stored.get("payload_sha256")).isEqualTo(CanonicalJson.sha256(recanonical));
		assertThat((String) JsonPath.read(response, "$.events[0].payloadSha256"))
			.isEqualTo(HexFormat.of().formatHex(CanonicalJson.sha256(recanonical)));
	}

	@Test
	void missingOrInvalidIdempotencyKeyIsRejectedWithoutSideEffects() throws Exception {
		String json = body(event("SHP-NOKEY", "PICKED_UP", "2026-05-05T08:00:00Z", null, null));

		postEvents(keyA, null, json).andExpect(status().isBadRequest())
			.andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
			.andExpect(jsonPath("$.detail", containsString("Idempotency-Key header is required")));
		postEvents(keyA, "", json).andExpect(status().isBadRequest());
		postEvents(keyA, "has space", json).andExpect(status().isBadRequest());
		postEvents(keyA, "x".repeat(256), json).andExpect(status().isBadRequest());
		mvc.perform(post("/v1/events").contentType(MediaType.APPLICATION_JSON).content(json)
			.header(ApiKeyAuthenticationFilter.HEADER, keyA).header("Idempotency-Key", "k1", "k2"))
			.andExpect(status().isBadRequest());

		assertThat(count("select count(*) from shipments where tenant_id = ? and shipment_ref = 'SHP-NOKEY'", tenantA)).isZero();
		assertThat(count("select count(*) from idempotency_keys where tenant_id = ?", tenantA)).isZero();
	}

	@Test
	void requiresAuthentication() throws Exception {
		postEvents(null, "k", body(event("SHP-AUTH", "PICKED_UP", "2026-05-05T08:00:00Z", null, null)))
			.andExpect(status().isUnauthorized());
		assertThat(count("select count(*) from shipments where shipment_ref = 'SHP-AUTH'")).isZero();
	}

	@Test
	void invalidBodyIsRejected() throws Exception {
		postEvents(keyA, "bad-1", "{\"events\":[{\"shipmentRef\":\"S\"}]}").andExpect(status().isBadRequest())
			.andExpect(jsonPath("$.detail", containsString("eventType is required")));
		postEvents(keyA, "bad-2", "{\"events\":[").andExpect(status().isBadRequest());
		assertThat(count("select count(*) from idempotency_keys where tenant_id = ?", tenantA)).isZero();
	}

	/** A valid request padded with insignificant JSON whitespace to exactly {@code size} bytes. */
	static String paddedTo(String json, int size) {
		return json + " ".repeat(size - json.length());
	}

	@Test
	void bodyOfExactlyTheLimitIsAccepted() throws Exception {
		String json = paddedTo(body(event("SHP-LIMIT", "PICKED_UP", "2026-05-05T08:00:00Z", null, null)),
				EventController.MAX_BODY_BYTES);

		postEvents(keyA, "limit-ok", json).andExpect(status().isOk()).andExpect(jsonPath("$.created").value(1));
		assertThat(count("select count(*) from shipments where tenant_id = ? and shipment_ref = 'SHP-LIMIT'", tenantA)).isOne();
	}

	@Test
	void bodyOneByteOverTheLimitIsRejectedWithoutSideEffects() throws Exception {
		String json = paddedTo(body(event("SHP-OVER", "PICKED_UP", "2026-05-05T08:00:00Z", null, null)),
				EventController.MAX_BODY_BYTES + 1);

		postEvents(keyA, "limit-over", json).andExpect(status().isContentTooLarge());
		assertThat(count("select count(*) from shipments where shipment_ref = 'SHP-OVER'")).isZero();
		assertThat(count("select count(*) from idempotency_keys where tenant_id = ?", tenantA)).isZero();
	}

	@Test
	void emptyBodyIsRejected() throws Exception {
		postEvents(keyA, "empty-1", "").andExpect(status().isBadRequest())
			.andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON));
		assertThat(count("select count(*) from idempotency_keys where tenant_id = ?", tenantA)).isZero();
	}

	@Test
	void repeatedIdenticalRequestReturnsTheOriginalResultWithoutNewRows() throws Exception {
		String json = body(event("SHP-REPLAY", "PICKED_UP", "2026-05-05T08:00:00Z", "BLR", "{\"a\":1}"));
		String first = postEvents(keyA, "replay-1", json).andExpect(header().string("Idempotent-Replayed", "false"))
			.andReturn().getResponse().getContentAsString();

		clock.advance(Duration.ofHours(1));
		// Same request, different formatting, key order and numeric spelling: same canonical request.
		String reformatted = "{ \"events\": [ { \"payload\": {\"a\": 1.0}, \"location\": \"BLR\", \"occurredAt\": \"2026-05-05T08:00:00Z\","
				+ " \"eventType\": \"PICKED_UP\", \"shipmentRef\": \"SHP-REPLAY\" } ] }";
		for (String again : List.of(json, reformatted)) {
			String replay = postEvents(keyA, "replay-1", again).andExpect(status().isOk())
				.andExpect(header().string("Idempotent-Replayed", "true"))
				.andReturn().getResponse().getContentAsString();
			assertThat(jsonMapper.readTree(replay)).isEqualTo(jsonMapper.readTree(first));
		}
		assertThat(count("select count(*) from events where tenant_id = ? and shipment_ref = 'SHP-REPLAY'", tenantA)).isEqualTo(1);
		assertThat(count("select count(*) from shipments where tenant_id = ? and shipment_ref = 'SHP-REPLAY'", tenantA)).isEqualTo(1);
	}

	@Test
	void sameKeyWithDifferentRequestIsConflict() throws Exception {
		postEvents(keyA, "conflict-1", body(event("SHP-C", "PICKED_UP", "2026-05-05T08:00:00Z", null, "{\"a\":1}")))
			.andExpect(status().isOk());

		postEvents(keyA, "conflict-1", body(event("SHP-C", "PICKED_UP", "2026-05-05T08:00:00Z", null, "{\"a\":2}")))
			.andExpect(status().isConflict())
			.andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
			.andExpect(jsonPath("$.detail", containsString("different request")));
		postEvents(keyA, "conflict-1", body(event("SHP-OTHER", "DELIVERED", "2026-05-06T08:00:00Z", null, null)))
			.andExpect(status().isConflict());

		assertThat(count("select count(*) from events where tenant_id = ?", tenantA)).isEqualTo(1);
		assertThat(count("select count(*) from shipments where tenant_id = ? and shipment_ref = 'SHP-OTHER'", tenantA)).isZero();
	}

	@Test
	void semanticDuplicatesAreDetectedAcrossDifferentIdempotencyKeys() throws Exception {
		String original = event("SHP-DUP", "ARRIVED_AT_FACILITY", "2026-05-05T08:00:00Z", "HYD", "{\"hub\":\"HYD-1\",\"temp\":4.0}");
		String sameMeaning = "{\"shipmentRef\":\"SHP-DUP\",\"occurredAt\":\"2026-05-05T13:30:00+05:30\",\"eventType\":\"ARRIVED_AT_FACILITY\","
				+ "\"location\":\"HYD\",\"payload\":{\"temp\":4,\"hub\":\"HYD-1\"}}";
		String firstResponse = postEvents(keyA, "dup-1", body(original)).andReturn().getResponse().getContentAsString();
		String firstEventId = JsonPath.read(firstResponse, "$.events[0].eventId");

		clock.advance(Duration.ofMinutes(10));
		postEvents(keyA, "dup-2", body(sameMeaning, original))
			.andExpect(status().isOk())
			.andExpect(jsonPath("$.created").value(0))
			.andExpect(jsonPath("$.duplicates").value(2))
			.andExpect(jsonPath("$.shipmentsCreated").value(0))
			.andExpect(jsonPath("$.events[0].status").value("DUPLICATE"))
			.andExpect(jsonPath("$.events[0].eventId").value(firstEventId))
			.andExpect(jsonPath("$.events[1].eventId").value(firstEventId));

		assertThat(count("select count(*) from events where tenant_id = ? and shipment_ref = 'SHP-DUP'", tenantA)).isEqualTo(1);
		assertThat(count("select event_count from shipments where tenant_id = ? and shipment_ref = 'SHP-DUP'", tenantA)).isEqualTo(1);
		// Projection was not recalculated for an all-duplicate batch.
		assertThat(timestamp("select updated_at from shipments where tenant_id = ? and shipment_ref = 'SHP-DUP'", tenantA))
			.isEqualTo(com.deekshith.logipulse.support.MutableClock.DEFAULT);
	}

	@Test
	void duplicatesWithinOneBatchAreStoredOnce() throws Exception {
		String e = event("SHP-INBATCH", "PICKED_UP", "2026-05-05T08:00:00Z", null, null);
		postEvents(keyA, "inbatch", body(e, e, e))
			.andExpect(jsonPath("$.created").value(1))
			.andExpect(jsonPath("$.duplicates").value(2));
		assertThat(count("select count(*) from events where tenant_id = ? and shipment_ref = 'SHP-INBATCH'", tenantA)).isEqualTo(1);
	}

	@Test
	void differentPayloadsAtTheSameTimeAndLocationAreDistinctEvents() throws Exception {
		postEvents(keyA, "distinct-1", body(
				event("SHP-SAME", "ARRIVED_AT_FACILITY", "2026-05-05T08:00:00Z", "BLR", "{\"scanner\":\"A\"}"),
				event("SHP-SAME", "ARRIVED_AT_FACILITY", "2026-05-05T08:00:00Z", "BLR", "{\"scanner\":\"B\"}"),
				event("SHP-SAME", "ARRIVED_AT_FACILITY", "2026-05-05T08:00:00Z", "BLR", "{\"scanner\":\"B\",\"extra\":null}"),
				event("SHP-SAME", "ARRIVED_AT_FACILITY", "2026-05-05T08:00:00Z", null, "{\"scanner\":\"A\"}")))
			.andExpect(jsonPath("$.created").value(4))
			.andExpect(jsonPath("$.duplicates").value(0));

		assertThat(count("select count(*) from events where tenant_id = ? and shipment_ref = 'SHP-SAME'", tenantA)).isEqualTo(4);
		assertThat(count("select event_count from shipments where tenant_id = ? and shipment_ref = 'SHP-SAME'", tenantA)).isEqualTo(4);
	}

	@Test
	void nullLocationsStillDeduplicate() throws Exception {
		String noLocation = event("SHP-NULLLOC", "PICKED_UP", "2026-05-05T08:00:00Z", null, "{\"a\":1}");
		postEvents(keyA, "nullloc-1", body(noLocation)).andExpect(jsonPath("$.created").value(1));
		postEvents(keyA, "nullloc-2", body(noLocation)).andExpect(jsonPath("$.duplicates").value(1));
		assertThat(count("select count(*) from events where tenant_id = ? and shipment_ref = 'SHP-NULLLOC'", tenantA)).isEqualTo(1);
	}

	@Test
	void tenantsAreIsolatedForShipmentsEventsAndIdempotencyKeys() throws Exception {
		String json = body(event("SHARED-REF", "PICKED_UP", "2026-05-05T08:00:00Z", "BLR", "{\"a\":1}"));
		String a = postEvents(keyA, "shared-key", json).andExpect(status().isOk())
			.andExpect(header().string("Idempotent-Replayed", "false"))
			.andReturn().getResponse().getContentAsString();
		// Same idempotency key and identical body from tenant B: an independent, fresh ingestion.
		String b = postEvents(keyB, "shared-key", json).andExpect(status().isOk())
			.andExpect(header().string("Idempotent-Replayed", "false"))
			.andExpect(jsonPath("$.created").value(1))
			.andExpect(jsonPath("$.shipmentsCreated").value(1))
			.andReturn().getResponse().getContentAsString();

		String shipmentA = JsonPath.read(a, "$.events[0].shipmentId");
		String shipmentB = JsonPath.read(b, "$.events[0].shipmentId");
		assertThat(shipmentA).isNotEqualTo(shipmentB);
		assertThat(b).doesNotContain(shipmentA).doesNotContain((String) JsonPath.read(a, "$.events[0].eventId"));
		assertThat(count("select count(*) from shipments where shipment_ref = 'SHARED-REF' and tenant_id in (?, ?)", tenantA, tenantB)).isEqualTo(2);

		// B reusing the key with a different body conflicts only with B's own record.
		postEvents(keyB, "shared-key", body(event("SHARED-REF", "DELIVERED", "2026-05-06T08:00:00Z", null, null)))
			.andExpect(status().isConflict());
		// A's replay still returns A's result.
		String replayA = postEvents(keyA, "shared-key", json).andExpect(header().string("Idempotent-Replayed", "true"))
			.andReturn().getResponse().getContentAsString();
		assertThat((String) JsonPath.read(replayA, "$.events[0].shipmentId")).isEqualTo(shipmentA);
	}

	@Test
	void clientCannotTargetAnotherTenantViaTheBody() throws Exception {
		postEvents(keyA, "hint-1", "{\"tenantId\":\"" + tenantB + "\",\"events\":[" + event("X", "PICKED_UP", "2026-05-05T08:00:00Z", null, null) + "]}")
			.andExpect(status().isBadRequest())
			.andExpect(jsonPath("$.detail", containsString("Unknown field 'tenantId'")));
		assertThat(count("select count(*) from shipments where tenant_id = ?", tenantB)).isZero();
	}

	@Test
	void numericFormattingDoesNotChangeTheStoredHash() throws Exception {
		postEvents(keyA, "num-1", body(event("SHP-NUM", "IN_TRANSIT", "2026-05-05T08:00:00Z", null, "{\"kg\":1}")));
		postEvents(keyA, "num-2", body(event("SHP-NUM", "IN_TRANSIT", "2026-05-05T08:00:00Z", null, "{\"kg\":1.0}")))
			.andExpect(jsonPath("$.duplicates").value(1));
		postEvents(keyA, "num-3", body(event("SHP-NUM", "IN_TRANSIT", "2026-05-05T08:00:00Z", null, "{\"kg\":1.000000000000000000001}")))
			.andExpect(jsonPath("$.created").value(1));
		assertThat(count("select count(*) from events where tenant_id = ? and shipment_ref = 'SHP-NUM'", tenantA)).isEqualTo(2);
	}

	Instant timestamp(String sql, Object param) {
		return jdbc.sql(sql).param(1, param).query(OffsetDateTime.class).single().toInstant();
	}

}
