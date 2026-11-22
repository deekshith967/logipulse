package com.deekshith.logipulse.event;

import static com.deekshith.logipulse.common.SqlTime.utc;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.hamcrest.Matchers.containsString;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.deekshith.logipulse.apikey.ApiKeyService;
import com.deekshith.logipulse.auth.ApiKeyAuthenticationFilter;
import com.deekshith.logipulse.support.PostgresIntegrationTest;
import com.deekshith.logipulse.tenant.TenantService;
import com.jayway.jsonpath.JsonPath;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;

/** GET /v1/shipments/{ref}/state?asOf=... over HTTP against PostgreSQL 17. */
class ShipmentReplayApiTest extends PostgresIntegrationTest {

	static final AtomicInteger KEYS = new AtomicInteger();

	@Autowired
	MockMvc mvc;

	@Autowired
	TenantService tenants;

	@Autowired
	ApiKeyService apiKeys;

	@Autowired
	EventIngestionService ingestion;

	@Autowired
	JdbcClient jdbc;

	UUID tenantA;

	UUID tenantB;

	String keyA;

	String keyB;

	@BeforeEach
	void fixture() {
		tenantA = tenants.create("Replay A").getId();
		tenantB = tenants.create("Replay B").getId();
		keyA = apiKeys.issue(tenantA, "a").plaintext();
		keyB = apiKeys.issue(tenantB, "b").plaintext();
		clock.set(Instant.parse("2026-09-10T00:00:00Z"));
	}

	static String ev(String ref, String type, String at, String payload) {
		return "{\"shipmentRef\":\"" + ref + "\",\"eventType\":\"" + type + "\",\"occurredAt\":\"" + at + "\""
				+ (payload == null ? "" : ",\"payload\":" + payload) + "}";
	}

	static String ev(String ref, String type, String at) {
		return ev(ref, type, at, null);
	}

	void ingest(UUID tenant, String... events) {
		String body = "{\"events\":[" + String.join(",", events) + "]}";
		ingestion.ingest(tenant, "replay-" + KEYS.incrementAndGet(), IngestRequest.parse(body.getBytes(StandardCharsets.UTF_8)));
	}

	ResultActions state(String key, String ref, String asOf) throws Exception {
		var request = get("/v1/shipments/{ref}/state", ref);
		if (asOf != null) {
			request.param("asOf", asOf);
		}
		return mvc.perform(key == null ? request : request.header(ApiKeyAuthenticationFilter.HEADER, key));
	}

	String stateOf(String ref, String asOf) throws Exception {
		return JsonPath.read(state(keyA, ref, asOf).andExpect(status().isOk()).andReturn().getResponse().getContentAsString(), "$.state");
	}

	void lifecycle(String ref) {
		ingest(tenantA, ev(ref, "LABEL_CREATED", "2026-09-01T08:00:00Z"),
				ev(ref, "PICKED_UP", "2026-09-01T09:00:00Z"),
				ev(ref, "OUT_FOR_DELIVERY", "2026-09-01T12:00:00Z", "{\"estimatedDeliveryAt\":\"2026-09-01T15:00:00Z\"}"),
				ev(ref, "DELIVERED", "2026-09-01T14:00:00Z"),
				ev(ref, "IN_TRANSIT", "2026-09-01T16:00:00Z"));
	}

	@Test
	void reconstructsHistoricalStateWithProjectionFieldsAndCounts() throws Exception {
		lifecycle("R-1");
		UUID shipmentId = jdbc.sql("select id from shipments where tenant_id = :t and shipment_ref = 'R-1'").param("t", tenantA)
			.query(UUID.class).single();

		state(keyA, "R-1", "2026-09-01T13:00:00Z").andExpect(status().isOk())
			.andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
			.andExpect(jsonPath("$.shipmentId").value(shipmentId.toString()))
			.andExpect(jsonPath("$.shipmentRef").value("R-1"))
			.andExpect(jsonPath("$.asOf").value("2026-09-01T13:00:00Z"))
			.andExpect(jsonPath("$.state").value("OUT_FOR_DELIVERY"))
			.andExpect(jsonPath("$.stateSince").value("2026-09-01T12:00:00Z"))
			.andExpect(jsonPath("$.expectedDeliveryAt").value("2026-09-01T15:00:00Z"))
			.andExpect(jsonPath("$.firstOccurredAt").value("2026-09-01T08:00:00Z"))
			.andExpect(jsonPath("$.lastOccurredAt").value("2026-09-01T12:00:00Z"))
			.andExpect(jsonPath("$.eventCount").value(3))
			.andExpect(jsonPath("$.ignoredEventCount").value(0))
			.andExpect(jsonPath("$.totalEventCount").value(5))
			.andExpect(jsonPath("$.eventsAfterAsOf").value(2));

		assertThat(stateOf("R-1", "2026-09-01T07:00:00Z")).isEqualTo("PENDING");
		assertThat(stateOf("R-1", "2026-09-01T08:30:00Z")).isEqualTo("LABEL_CREATED");
		assertThat(stateOf("R-1", "2026-09-01T10:00:00Z")).isEqualTo("IN_TRANSIT");
		assertThat(stateOf("R-1", "2026-09-01T14:30:00Z")).isEqualTo("DELIVERED");
		state(keyA, "R-1", "2026-09-01T17:00:00Z").andExpect(jsonPath("$.state").value("DELIVERED"))
			.andExpect(jsonPath("$.stateSince").value("2026-09-01T14:00:00Z"))
			.andExpect(jsonPath("$.ignoredEventCount").value(1)) // IN_TRANSIT after delivery
			.andExpect(jsonPath("$.eventsAfterAsOf").value(0));
	}

	@Test
	void beforeTheFirstEventTheResponseIsPendingWithNoEvents() throws Exception {
		lifecycle("R-EMPTY");
		state(keyA, "R-EMPTY", "2026-01-01T00:00:00Z").andExpect(status().isOk())
			.andExpect(jsonPath("$.state").value("PENDING"))
			.andExpect(jsonPath("$.stateSince").doesNotExist())
			.andExpect(jsonPath("$.firstOccurredAt").doesNotExist())
			.andExpect(jsonPath("$.eventCount").value(0))
			.andExpect(jsonPath("$.totalEventCount").value(5))
			.andExpect(jsonPath("$.eventsAfterAsOf").value(5));
	}

	@Test
	void boundaryIsInclusiveIncludingMicrosecondsAndOffsets() throws Exception {
		ingest(tenantA, ev("R-B", "PICKED_UP", "2026-09-01T09:00:00Z"), ev("R-B", "DELIVERED", "2026-09-01T10:00:00.123456Z"));
		assertThat(stateOf("R-B", "2026-09-01T10:00:00.123456Z")).isEqualTo("DELIVERED");
		assertThat(stateOf("R-B", "2026-09-01T10:00:00.123455Z")).isEqualTo("IN_TRANSIT");
		assertThat(stateOf("R-B", "2026-09-01T15:30:00.123456+05:30")).as("same instant with an offset").isEqualTo("DELIVERED");
		state(keyA, "R-B", "2026-09-01T15:30:00.123456+05:30").andExpect(jsonPath("$.asOf").value("2026-09-01T10:00:00.123456Z"));
	}

	@Test
	void equalOccurredAtEventsAreIncludedTogetherInTheAgreedOrder() throws Exception {
		ingest(tenantA, ev("R-EQ", "PICKED_UP", "2026-09-01T09:00:00Z"), ev("R-EQ", "DELIVERED", "2026-09-01T12:00:00Z"),
				ev("R-EQ", "OUT_FOR_DELIVERY", "2026-09-01T12:00:00Z"));
		state(keyA, "R-EQ", "2026-09-01T12:00:00Z").andExpect(jsonPath("$.state").value("DELIVERED"))
			.andExpect(jsonPath("$.eventCount").value(3))
			.andExpect(jsonPath("$.ignoredEventCount").value(0)); // OUT_FOR_DELIVERY (rank 40) before DELIVERED (70)
		state(keyA, "R-EQ", "2026-09-01T11:59:59.999999Z").andExpect(jsonPath("$.state").value("IN_TRANSIT"))
			.andExpect(jsonPath("$.eventCount").value(1));
	}

	@Test
	void lateArrivingEventsAreReplayedByEventTime() throws Exception {
		ingest(tenantA, ev("R-LATE", "PICKED_UP", "2026-09-01T09:00:00Z"), ev("R-LATE", "DELIVERED", "2026-09-01T14:00:00Z"));
		assertThat(stateOf("R-LATE", "2026-09-01T15:00:00Z")).isEqualTo("DELIVERED");

		// Received later, occurred earlier: changes the history of every asOf from 10:00 on.
		clock.advance(Duration.ofDays(3));
		ingest(tenantA, ev("R-LATE", "RETURN_INITIATED", "2026-09-01T10:00:00Z"));
		state(keyA, "R-LATE", "2026-09-01T15:00:00Z").andExpect(jsonPath("$.state").value("RETURNING"))
			.andExpect(jsonPath("$.ignoredEventCount").value(1)); // DELIVERED_DURING_RETURN
		assertThat(stateOf("R-LATE", "2026-09-01T09:30:00Z")).isEqualTo("IN_TRANSIT");
		assertThat(stateOf("R-LATE", "2026-09-01T10:00:00Z")).isEqualTo("RETURNING");
	}

	@Test
	void replayAtOrAfterTheLastEventEqualsThePersistedProjection() throws Exception {
		lifecycle("R-CUR");
		String current = mvc.perform(get("/v1/shipments/{ref}", "R-CUR").header(ApiKeyAuthenticationFilter.HEADER, keyA))
			.andReturn().getResponse().getContentAsString();
		String replay = state(keyA, "R-CUR", "2026-09-01T16:00:00Z").andReturn().getResponse().getContentAsString();
		for (String field : List.of("state", "stateSince", "expectedDeliveryAt", "firstOccurredAt", "lastOccurredAt", "eventCount",
				"ignoredEventCount")) {
			Object a = JsonPath.read(current, "$." + field);
			Object b = JsonPath.read(replay, "$." + field);
			assertThat(b).as(field).isEqualTo(a);
		}
	}

	@Test
	void replayNeverWritesAnything() throws Exception {
		lifecycle("R-RO");
		ingest(tenantA, ev("R-RO", "LABEL_CREATED", "2026-09-01T17:00:00Z")); // an anomaly, for good measure
		String before = snapshot();
		for (String asOf : List.of("2026-09-01T07:00:00Z", "2026-09-01T10:00:00Z", "2026-09-01T14:00:00Z", "2030-01-01T00:00:00Z")) {
			state(keyA, "R-RO", asOf).andExpect(status().isOk());
		}
		assertThat(snapshot()).isEqualTo(before);
	}

	String snapshot() {
		return jdbc.sql("""
				select (select string_agg(s.shipment_ref || '|' || s.state || '|' || coalesce(s.state_since::text, '-') || '|'
				                          || s.event_count || '|' || s.ignored_event_count || '|' || s.updated_at::text, ','
				                          order by s.shipment_ref) from shipments s where s.tenant_id = :t)
				    || '#' || (select count(*) from events where tenant_id = :t)
				    || '#' || (select count(*) from exception_records where tenant_id = :t)
				    || '#' || coalesce((select string_agg(c.generation::text || coalesce(c.due_at::text, '-'), ',' order by c.shipment_id)
				                         from exception_checks c where c.tenant_id = :t), '-')
				""").param("t", tenantA).query(String.class).single();
	}

	@Test
	void tenantIsolationAndNotFound() throws Exception {
		lifecycle("R-ISO");
		ingest(tenantB, ev("R-ISO", "EXCEPTION", "2026-09-01T09:00:00Z"));
		ingest(tenantB, ev("B-ONLY", "PICKED_UP", "2026-09-01T09:00:00Z"));
		assertThat(stateOf("R-ISO", "2026-09-01T10:00:00Z")).isEqualTo("IN_TRANSIT");
		state(keyB, "R-ISO", "2026-09-01T10:00:00Z").andExpect(jsonPath("$.state").value("EXCEPTION"))
			.andExpect(jsonPath("$.totalEventCount").value(1));

		String otherTenant = state(keyA, "B-ONLY", "2026-09-01T10:00:00Z").andExpect(status().isNotFound())
			.andReturn().getResponse().getContentAsString();
		String missing = state(keyA, "NOPE", "2026-09-01T10:00:00Z").andExpect(status().isNotFound())
			.andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
			.andExpect(jsonPath("$.detail").value("Shipment not found."))
			.andReturn().getResponse().getContentAsString();
		assertThat(otherTenant.replace("B-ONLY", "{ref}")).isEqualTo(missing.replace("NOPE", "{ref}"));
		state(null, "R-ISO", "2026-09-01T10:00:00Z").andExpect(status().isUnauthorized());
	}

	@Test
	void invalidAsOfIsRejected() throws Exception {
		lifecycle("R-BAD");
		Map<String, String> cases = Map.of("2026-09-01", "asOf must be an ISO-8601 timestamp with offset",
				"2026-09-01T10:00:00", "asOf must be an ISO-8601 timestamp with offset",
				"2026-09-01T10:00:00.1234567Z", "at most microsecond precision", "1969-12-31T23:59:59Z", "out of range",
				"yesterday", "asOf must be an ISO-8601", "", "asOf must be an ISO-8601",
				"2026-09-01T15:30:00 05:30", "encode '+' as %2B"); // what an unencoded '+' decodes to
		for (Map.Entry<String, String> c : cases.entrySet()) {
			state(keyA, "R-BAD", c.getKey()).andExpect(status().isBadRequest())
				.andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
				.andExpect(jsonPath("$.detail", containsString(c.getValue())));
		}
		state(keyA, "R-BAD", null).andExpect(status().isBadRequest()).andExpect(jsonPath("$.detail", containsString("asOf is required")));
		mvc.perform(get("/v1/shipments/R-BAD/state").param("asOf", "2026-09-01T10:00:00Z", "2026-09-02T10:00:00Z")
			.header(ApiKeyAuthenticationFilter.HEADER, keyA)).andExpect(status().isBadRequest())
			.andExpect(jsonPath("$.detail", containsString("exactly once")));
		mvc.perform(get("/v1/shipments/R-BAD/state").param("asOf", "2026-09-01T10:00:00Z").param("tenantId", tenantB.toString())
			.header(ApiKeyAuthenticationFilter.HEADER, keyA)).andExpect(status().isBadRequest())
			.andExpect(jsonPath("$.detail", containsString("Unknown query parameter 'tenantId'")));
	}

	@Test
	void aTamperedPayloadFailsTheReplay() throws Exception {
		lifecycle("R-TAMPER");
		UUID shipmentId = jdbc.sql("select id from shipments where tenant_id = :t and shipment_ref = 'R-TAMPER'").param("t", tenantA)
			.query(UUID.class).single();
		jdbc.sql("""
				insert into events (id, tenant_id, shipment_id, shipment_ref, event_type, occurred_at, received_at, location,
				                    payload, payload_sha256)
				values (:id, :t, :s, 'R-TAMPER', 'IN_TRANSIT', :at, :at, null, '{"a":1}'::jsonb, :h)
				""").param("id", UUID.randomUUID()).param("t", tenantA).param("s", shipmentId)
			.param("at", utc(Instant.parse("2026-09-01T10:30:00Z"))).param("h", CanonicalJson.sha256("{\"a\":2}")).update();

		assertThatThrownBy(() -> state(keyA, "R-TAMPER", "2026-09-01T11:00:00Z"))
			.hasRootCauseInstanceOf(StoredEventIntegrityException.class);
		// Verification covers every stored event, even those after asOf.
		assertThatThrownBy(() -> state(keyA, "R-TAMPER", "2026-09-01T08:30:00Z"))
			.hasRootCauseInstanceOf(StoredEventIntegrityException.class);
	}

}
