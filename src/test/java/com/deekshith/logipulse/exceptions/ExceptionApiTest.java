package com.deekshith.logipulse.exceptions;

import static com.deekshith.logipulse.common.SqlTime.utc;
import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.hasSize;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.deekshith.logipulse.apikey.ApiKeyService;
import com.deekshith.logipulse.apikey.IssuedApiKey;
import com.deekshith.logipulse.auth.ApiKeyAuthenticationFilter;
import com.deekshith.logipulse.event.EventIngestionService;
import com.deekshith.logipulse.event.IngestRequest;
import com.deekshith.logipulse.exceptions.queue.ExceptionCheckQueue;
import com.deekshith.logipulse.support.PostgresIntegrationTest;
import com.deekshith.logipulse.tenant.TenantService;
import com.jayway.jsonpath.JsonPath;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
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
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

/** Phase 4: the exception lifecycle API over HTTP (real filter chain) against PostgreSQL 17. */
class ExceptionApiTest extends PostgresIntegrationTest {

	static final AtomicInteger KEYS = new AtomicInteger();

	static final Instant T0 = Instant.parse("2026-11-01T08:00:00Z");

	static final Instant T1 = Instant.parse("2026-11-02T08:00:00Z");

	static final Instant T2 = Instant.parse("2026-11-03T08:00:00Z");

	static final Instant T3 = Instant.parse("2026-11-04T08:00:00Z");

	@Autowired
	MockMvc mvc;

	@Autowired
	TenantService tenants;

	@Autowired
	ApiKeyService apiKeys;

	@Autowired
	EventIngestionService ingestion;

	@Autowired
	ExceptionWorker worker;

	@Autowired
	ExceptionCheckQueue queue;

	@Autowired
	JdbcClient jdbc;

	UUID tenantA;

	UUID tenantB;

	IssuedApiKey keyA;

	String keyB;

	@BeforeEach
	void fixture() {
		jdbc.sql("update exception_checks set due_at = null, generation = generation + 1 where due_at is not null").update();
		tenantA = tenants.create("Exceptions A").getId();
		tenantB = tenants.create("Exceptions B").getId();
		keyA = apiKeys.issue(tenantA, "ops-a");
		keyB = apiKeys.issue(tenantB, "ops-b").plaintext();
		clock.set(T0);
	}

	// ---------------------------------------------------------------- helpers

	static String ev(String ref, String type, Instant at) {
		return "{\"shipmentRef\":\"" + ref + "\",\"eventType\":\"" + type + "\",\"occurredAt\":\"" + at + "\"}";
	}

	void ingest(UUID tenant, String... events) {
		String body = "{\"events\":[" + String.join(",", events) + "]}";
		ingestion.ingest(tenant, "api-" + KEYS.incrementAndGet(), IngestRequest.parse(body.getBytes(StandardCharsets.UTF_8)));
	}

	UUID shipment(UUID tenant, String ref) {
		return jdbc.sql("select id from shipments where tenant_id = :t and shipment_ref = :r").param("t", tenant).param("r", ref)
			.query(UUID.class).single();
	}

	/** Raw record (controlled opened_at), as the worker would write it. */
	UUID record(UUID tenant, String ref, String type, String key, Instant openedAt) {
		UUID id = UUID.randomUUID();
		jdbc.sql("""
				insert into exception_records (id, tenant_id, shipment_id, shipment_ref, exception_type, detection_key, details,
				                               status, opened_at)
				values (:id, :t, :s, :ref, :type, :key, cast(:d as jsonb), 'OPEN', :at)
				""").param("id", id).param("t", tenant).param("s", shipment(tenant, ref)).param("ref", ref).param("type", type)
			.param("key", key).param("d", "{\"state\":\"IN_TRANSIT\",\"n\":1}").param("at", utc(openedAt)).update();
		return id;
	}

	ResultActions as(String key, MockHttpServletRequestBuilder request) throws Exception {
		return mvc.perform(key == null ? request : request.header(ApiKeyAuthenticationFilter.HEADER, key));
	}

	ResultActions resolve(String key, UUID id, String json) throws Exception {
		var req = post("/v1/exceptions/{id}/resolve", id).contentType(MediaType.APPLICATION_JSON);
		return as(key, json == null ? req : req.content(json));
	}

	List<String> keysOf(String query) throws Exception {
		String body = as(keyA.plaintext(), get("/v1/exceptions" + (query.isEmpty() ? "" : "?" + query))).andExpect(status().isOk())
			.andReturn().getResponse().getContentAsString();
		List<String> refs = JsonPath.read(body, "$.content[*].shipmentRef");
		List<String> types = JsonPath.read(body, "$.content[*].type");
		List<String> keys = JsonPath.read(body, "$.content[*].detectionKey");
		List<String> out = new ArrayList<>();
		for (int i = 0; i < keys.size(); i++) {
			out.add(refs.get(i) + "/" + types.get(i) + "/" + keys.get(i));
		}
		return out;
	}

	/** S-A: STALLED + LATE at T1; S-B: two ANOMALY at T2 and a RESOLVED STALLED at T3. */
	Map<String, UUID> listingFixture() {
		ingest(tenantA, ev("S-A", "PICKED_UP", T0));
		ingest(tenantA, ev("S-B", "PICKED_UP", T0));
		UUID stalledA = record(tenantA, "S-A", "STALLED", "T=a", T1);
		UUID lateA = record(tenantA, "S-A", "LATE", "ETA=a", T1);
		UUID anomB2 = record(tenantA, "S-B", "ANOMALY", "EVENT=b2", T2);
		UUID anomB1 = record(tenantA, "S-B", "ANOMALY", "EVENT=b1", T2);
		UUID resolvedB = record(tenantA, "S-B", "STALLED", "T=b", T3);
		jdbc.sql("update exception_records set status = 'RESOLVED', resolved_at = :at, resolved_by_key_id = :k, resolution_note = 'x' where id = :id")
			.param("at", utc(T3)).param("k", keyA.key().getId()).param("id", resolvedB).update();
		clock.set(T3); // lifecycle actions happen after the records were opened (ck_exception_times)
		return Map.of("stalledA", stalledA, "lateA", lateA, "anomB1", anomB1, "anomB2", anomB2, "resolvedB", resolvedB);
	}

	// ---------------------------------------------------------------- listing

	@Test
	void listDefaultsToActiveRecordsInDeterministicOrder() throws Exception {
		listingFixture();
		as(keyA.plaintext(), get("/v1/exceptions")).andExpect(status().isOk())
			.andExpect(jsonPath("$.totalElements").value(4))
			.andExpect(jsonPath("$.totalPages").value(1))
			.andExpect(jsonPath("$.page").value(0))
			.andExpect(jsonPath("$.size").value(20));
		// opened_at desc, then shipment_ref, type, detection_key (byte order).
		assertThat(keysOf("")).containsExactly("S-B/ANOMALY/EVENT=b1", "S-B/ANOMALY/EVENT=b2", "S-A/LATE/ETA=a", "S-A/STALLED/T=a");
	}

	@Test
	void listFiltersByStatusTypeAndShipmentRef() throws Exception {
		listingFixture();
		assertThat(keysOf("status=RESOLVED")).containsExactly("S-B/STALLED/T=b");
		assertThat(keysOf("status=ALL")).hasSize(5).first().isEqualTo("S-B/STALLED/T=b");
		assertThat(keysOf("status=OPEN")).hasSize(4);
		assertThat(keysOf("status=ACKNOWLEDGED")).isEmpty();
		assertThat(keysOf("type=ANOMALY")).containsExactly("S-B/ANOMALY/EVENT=b1", "S-B/ANOMALY/EVENT=b2");
		assertThat(keysOf("shipmentRef=S-A")).containsExactly("S-A/LATE/ETA=a", "S-A/STALLED/T=a");
		assertThat(keysOf("shipmentRef=S-B&type=STALLED&status=ALL")).containsExactly("S-B/STALLED/T=b");
		assertThat(keysOf("shipmentRef=NOPE")).isEmpty();
	}

	@Test
	void listPaginatesWithoutGapsOrDuplicates() throws Exception {
		listingFixture();
		List<String> all = keysOf("status=ALL");
		List<String> paged = new ArrayList<>();
		for (int page = 0; page < 3; page++) {
			paged.addAll(keysOf("status=ALL&size=2&page=" + page));
		}
		assertThat(paged).containsExactlyElementsOf(all);
		as(keyA.plaintext(), get("/v1/exceptions?status=ALL&size=2")).andExpect(jsonPath("$.totalPages").value(3));
		as(keyA.plaintext(), get("/v1/exceptions?status=ALL&size=2&page=9")).andExpect(jsonPath("$.content", hasSize(0)))
			.andExpect(jsonPath("$.totalElements").value(5));
	}

	@Test
	void listIsTenantScopedAndRejectsInvalidParameters() throws Exception {
		listingFixture();
		as(keyB, get("/v1/exceptions?status=ALL")).andExpect(jsonPath("$.totalElements").value(0));
		Map<String, String> cases = Map.of("tenantId=" + tenantB, "Unknown query parameter 'tenantId'", "status=active",
				"status must be one of", "type=CANCELLED", "type must be one of", "size=0", "size must be between 1 and 100",
				"size=101", "size must be between 1 and 100", "size=abc", "size must be an integer", "page=-1", "page must be >= 0",
				"shipmentRef=", "shipmentRef must be 1-100", "status=OPEN&status=RESOLVED", "must be given exactly once");
		for (Map.Entry<String, String> c : cases.entrySet()) {
			as(keyA.plaintext(), get("/v1/exceptions?" + c.getKey())).andExpect(status().isBadRequest())
				.andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
				.andExpect(jsonPath("$.detail", containsString(c.getValue())));
		}
	}

	// ---------------------------------------------------------------- get

	@Test
	void getReturnsTheRecordAndOtherTenantsRecordsAreIndistinguishableFromMissingOnes() throws Exception {
		Map<String, UUID> ids = listingFixture();
		UUID id = ids.get("stalledA");
		String body = as(keyA.plaintext(), get("/v1/exceptions/{id}", id)).andExpect(status().isOk())
			.andExpect(jsonPath("$.id").value(id.toString()))
			.andExpect(jsonPath("$.shipmentRef").value("S-A"))
			.andExpect(jsonPath("$.type").value("STALLED"))
			.andExpect(jsonPath("$.detectionKey").value("T=a"))
			.andExpect(jsonPath("$.status").value("OPEN"))
			.andExpect(jsonPath("$.details.state").value("IN_TRANSIT"))
			.andExpect(jsonPath("$.details.n").value(1))
			.andExpect(jsonPath("$.openedAt").value("2026-11-02T08:00:00Z"))
			.andExpect(jsonPath("$.acknowledgedBy").doesNotExist())
			.andReturn().getResponse().getContentAsString();
		assertThat(body).doesNotContain(tenantA.toString()).doesNotContain("tenant");

		String otherTenant = as(keyB, get("/v1/exceptions/{id}", id)).andExpect(status().isNotFound())
			.andReturn().getResponse().getContentAsString();
		UUID random = UUID.randomUUID();
		String missing = as(keyB, get("/v1/exceptions/{id}", random)).andExpect(status().isNotFound())
			.andExpect(jsonPath("$.detail").value("Exception not found."))
			.andReturn().getResponse().getContentAsString();
		assertThat(otherTenant.replace(id.toString(), "{id}")).isEqualTo(missing.replace(random.toString(), "{id}"));

		as(keyA.plaintext(), get("/v1/exceptions/not-a-uuid")).andExpect(status().isBadRequest());
		as(keyA.plaintext(), get("/v1/exceptions/{id}?tenantId=" + tenantB, id)).andExpect(status().isBadRequest());
	}

	// ---------------------------------------------------------------- acknowledge

	@Test
	void acknowledgeRecordsTheActorAndIsIdempotent() throws Exception {
		UUID id = listingFixture().get("stalledA");
		clock.set(T3);
		as(keyA.plaintext(), post("/v1/exceptions/{id}/acknowledge", id)).andExpect(status().isOk())
			.andExpect(jsonPath("$.status").value("ACKNOWLEDGED"))
			.andExpect(jsonPath("$.acknowledgedAt").value("2026-11-04T08:00:00Z"))
			.andExpect(jsonPath("$.acknowledgedBy.keyId").value(keyA.key().getId().toString()))
			.andExpect(jsonPath("$.acknowledgedBy.keyPrefix").value(keyA.key().getKeyPrefix()));

		clock.advance(Duration.ofHours(1));
		as(keyA.plaintext(), post("/v1/exceptions/{id}/acknowledge", id)).andExpect(status().isOk())
			.andExpect(jsonPath("$.status").value("ACKNOWLEDGED"))
			.andExpect(jsonPath("$.acknowledgedAt").value("2026-11-04T08:00:00Z")); // unchanged
	}

	@Test
	void acknowledgeIsTenantScopedAndRejectedOnResolvedRecords() throws Exception {
		Map<String, UUID> ids = listingFixture();
		as(keyB, post("/v1/exceptions/{id}/acknowledge", ids.get("stalledA"))).andExpect(status().isNotFound());
		as(keyA.plaintext(), get("/v1/exceptions/{id}", ids.get("stalledA"))).andExpect(jsonPath("$.status").value("OPEN"));
		as(keyA.plaintext(), post("/v1/exceptions/{id}/acknowledge", ids.get("resolvedB"))).andExpect(status().isConflict())
			.andExpect(jsonPath("$.detail", containsString("resolved")));
		as(keyA.plaintext(), post("/v1/exceptions/{id}/acknowledge", UUID.randomUUID())).andExpect(status().isNotFound());
	}

	// ---------------------------------------------------------------- resolve

	@Test
	void resolveRecordsActorAndNoteAndEnqueuesTheShipmentInTheSameTransaction() throws Exception {
		UUID id = listingFixture().get("lateA");
		clock.set(T2);
		as(keyA.plaintext(), post("/v1/exceptions/{id}/acknowledge", id)).andExpect(status().isOk());
		UUID shipmentA = shipment(tenantA, "S-A");
		// As after an evaluation: parked, so the resolution must make it due.
		jdbc.sql("update exception_checks set due_at = null, generation = generation + 1 where tenant_id = :t and shipment_id = :s")
			.param("t", tenantA).param("s", shipmentA).update();
		long generation = queue.find(tenantA, shipmentA).orElseThrow().generation();

		clock.set(T3);
		resolve(keyA.plaintext(), id, "{\"resolutionNote\":\"  carrier confirmed new ETA  \"}").andExpect(status().isOk())
			.andExpect(jsonPath("$.status").value("RESOLVED"))
			.andExpect(jsonPath("$.resolvedAt").value("2026-11-04T08:00:00Z"))
			.andExpect(jsonPath("$.resolutionNote").value("carrier confirmed new ETA"))
			.andExpect(jsonPath("$.resolvedBy.keyId").value(keyA.key().getId().toString()))
			.andExpect(jsonPath("$.acknowledgedAt").value("2026-11-03T08:00:00Z"));

		ExceptionCheckQueue.Row row = queue.find(tenantA, shipmentA).orElseThrow();
		assertThat(row.dueAt()).isEqualTo(T3);
		assertThat(row.generation()).isEqualTo(generation + 1);

		// Repeat: 409, original note kept, no further enqueue.
		resolve(keyA.plaintext(), id, "{\"resolutionNote\":\"different\"}").andExpect(status().isConflict());
		as(keyA.plaintext(), get("/v1/exceptions/{id}", id)).andExpect(jsonPath("$.resolutionNote").value("carrier confirmed new ETA"));
		assertThat(queue.find(tenantA, shipmentA).orElseThrow().generation()).isEqualTo(generation + 1);
	}

	@Test
	void resolveValidatesTheNoteAndChangesNothingOnFailure() throws Exception {
		UUID id = listingFixture().get("stalledA");
		long generation = queue.find(tenantA, shipment(tenantA, "S-A")).orElseThrow().generation();
		resolve(keyA.plaintext(), id, null).andExpect(status().isBadRequest());
		resolve(keyA.plaintext(), id, "{}").andExpect(status().isBadRequest()).andExpect(jsonPath("$.detail", containsString("resolutionNote")));
		resolve(keyA.plaintext(), id, "{\"resolutionNote\":\"   \"}").andExpect(status().isBadRequest());
		resolve(keyA.plaintext(), id, "{\"resolutionNote\":\"" + "x".repeat(1001) + "\"}").andExpect(status().isBadRequest());
		as(keyA.plaintext(), get("/v1/exceptions/{id}", id)).andExpect(jsonPath("$.status").value("OPEN"));
		assertThat(queue.find(tenantA, shipment(tenantA, "S-A")).orElseThrow().generation()).isEqualTo(generation);
		resolve(keyA.plaintext(), id, "{\"resolutionNote\":\"" + "x".repeat(1000) + "\"}").andExpect(status().isOk());
	}

	@Test
	void resolveIsTenantScoped() throws Exception {
		UUID id = listingFixture().get("stalledA");
		long generation = queue.find(tenantA, shipment(tenantA, "S-A")).orElseThrow().generation();
		resolve(keyB, id, "{\"resolutionNote\":\"not mine\"}").andExpect(status().isNotFound());
		as(keyA.plaintext(), get("/v1/exceptions/{id}", id)).andExpect(jsonPath("$.status").value("OPEN"));
		assertThat(queue.find(tenantA, shipment(tenantA, "S-A")).orElseThrow().generation()).as("no enqueue").isEqualTo(generation);
	}

	@Test
	void revokedActorsRemainVisibleAndRevokedKeysCannotAct() throws Exception {
		UUID id = listingFixture().get("stalledA");
		IssuedApiKey temp = apiKeys.issue(tenantA, "temp");
		as(temp.plaintext(), post("/v1/exceptions/{id}/acknowledge", id)).andExpect(status().isOk());
		apiKeys.revoke(tenantA, temp.key().getId());
		as(keyA.plaintext(), get("/v1/exceptions/{id}", id)).andExpect(jsonPath("$.acknowledgedBy.keyId").value(temp.key().getId().toString()))
			.andExpect(jsonPath("$.acknowledgedBy.keyPrefix").value(temp.key().getKeyPrefix()));
		resolve(temp.plaintext(), id, "{\"resolutionNote\":\"late\"}").andExpect(status().isUnauthorized());
	}

	@Test
	void everyRouteRequiresAuthentication() throws Exception {
		UUID id = UUID.randomUUID();
		as(null, get("/v1/exceptions")).andExpect(status().isUnauthorized());
		as(null, get("/v1/exceptions/{id}", id)).andExpect(status().isUnauthorized());
		as(null, post("/v1/exceptions/{id}/acknowledge", id)).andExpect(status().isUnauthorized());
		resolve(null, id, "{\"resolutionNote\":\"x\"}").andExpect(status().isUnauthorized());
	}

	// ---------------------------------------------------------------- end to end with the worker

	@Test
	void resolvingThroughTheApiReleasesTheBlockedEpisode() throws Exception {
		ingest(tenantA, ev("E2E", "PICKED_UP", T0));
		clock.set(T0.plus(Duration.ofHours(48)));
		worker.runOnce();
		String list = as(keyA.plaintext(), get("/v1/exceptions?shipmentRef=E2E")).andReturn().getResponse().getContentAsString();
		String e1 = JsonPath.read(list, "$.content[0].id");

		Instant progress = T0.plus(Duration.ofHours(49));
		clock.set(progress);
		ingest(tenantA, ev("E2E", "IN_TRANSIT", progress));
		worker.runOnce();
		clock.set(progress.plus(Duration.ofHours(48)));
		worker.runOnce();
		as(keyA.plaintext(), get("/v1/exceptions?shipmentRef=E2E")).andExpect(jsonPath("$.totalElements").value(1))
			.andExpect(jsonPath("$.content[0].conditionClearedAt").value(progress.toString()))
			.andExpect(jsonPath("$.content[0].status").value("OPEN")); // never auto-resolved

		resolve(keyA.plaintext(), UUID.fromString(e1), "{\"resolutionNote\":\"moving again\"}").andExpect(status().isOk());
		assertThat(worker.runOnce().opened()).isEqualTo(1);
		as(keyA.plaintext(), get("/v1/exceptions?shipmentRef=E2E")).andExpect(jsonPath("$.totalElements").value(1))
			.andExpect(jsonPath("$.content[0].detectionKey").value("T=2026-11-03T09:00:00.000000Z"))
			.andExpect(jsonPath("$.content[0].status").value("OPEN"));
		as(keyA.plaintext(), get("/v1/exceptions?shipmentRef=E2E&status=ALL")).andExpect(jsonPath("$.totalElements").value(2));
		worker.runOnce();
		as(keyA.plaintext(), get("/v1/exceptions?shipmentRef=E2E&status=ALL")).andExpect(jsonPath("$.totalElements").value(2));
	}

}
