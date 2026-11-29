package com.deekshith.logipulse.shipment;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.hasSize;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.deekshith.logipulse.apikey.ApiKeyService;
import com.deekshith.logipulse.auth.ApiKeyAuthenticationFilter;
import com.deekshith.logipulse.event.CanonicalJson;
import com.deekshith.logipulse.event.EventIngestionService;
import com.deekshith.logipulse.event.IngestRequest;
import com.deekshith.logipulse.support.PostgresIntegrationTest;
import com.deekshith.logipulse.tenant.TenantService;
import com.jayway.jsonpath.JsonPath;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HexFormat;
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

/**
 * Read API over HTTP (real filter chain) against PostgreSQL 17.
 * <p>
 * Fixture per test, tenant A (created_at controlled by the test clock):
 * <pre>
 * T1  S-001  LABEL_CREATED                        -> LABEL_CREATED
 * T1  S-003  PICKED_UP                            -> IN_TRANSIT      (created_at tie with S-001)
 * T2  S-002  OUT_FOR_DELIVERY(eta), DELIVERED     -> DELIVERED, eta
 * T3  S-004  DELIVERED, later IN_TRANSIT          -> DELIVERED, 1 ignored
 * T4  S-005  ETA_UPDATED(eta)                     -> PENDING, eta
 * </pre>
 * Tenant B: S-001 (same ref as A) EXCEPTION, and B-ONLY IN_TRANSIT.
 */
class ShipmentReadApiTest extends PostgresIntegrationTest {

	static final AtomicInteger KEYS = new AtomicInteger();

	static final Instant T1 = Instant.parse("2026-09-01T08:00:00Z");

	static final Instant T2 = Instant.parse("2026-09-02T08:00:00Z");

	static final Instant T3 = Instant.parse("2026-09-03T08:00:00Z");

	static final Instant T4 = Instant.parse("2026-09-04T08:00:00Z");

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
		tenantA = tenants.create("Read A").getId();
		tenantB = tenants.create("Read B").getId();
		keyA = apiKeys.issue(tenantA, "a").plaintext();
		keyB = apiKeys.issue(tenantB, "b").plaintext();

		clock.set(T1);
		ingest(tenantA, ev("S-001", "LABEL_CREATED", "2026-09-01T07:00:00Z", null));
		ingest(tenantA, ev("S-003", "PICKED_UP", "2026-09-01T07:30:00Z", null));
		clock.set(T2);
		ingest(tenantA, ev("S-002", "OUT_FOR_DELIVERY", "2026-09-02T06:00:00Z", "{\"estimatedDeliveryAt\":\"2026-09-02T18:00:00Z\"}"),
				ev("S-002", "DELIVERED", "2026-09-02T07:00:00Z", null));
		clock.set(T3);
		ingest(tenantA, ev("S-004", "DELIVERED", "2026-09-03T06:00:00Z", null), ev("S-004", "IN_TRANSIT", "2026-09-03T07:00:00Z", null));
		clock.set(T4);
		ingest(tenantA, ev("S-005", "ETA_UPDATED", "2026-09-04T06:00:00Z", "{\"estimatedDeliveryAt\":\"2026-09-10T12:00:00Z\"}"));

		ingest(tenantB, ev("S-001", "EXCEPTION", "2026-09-01T09:00:00Z", null));
		ingest(tenantB, ev("B-ONLY", "IN_TRANSIT", "2026-09-01T09:00:00Z", null));
	}

	// ------------------------------------------------------------------ helpers

	static String ev(String ref, String type, String occurredAt, String payload) {
		return ev(ref, type, occurredAt, null, payload);
	}

	static String ev(String ref, String type, String occurredAt, String location, String payload) {
		return "{\"shipmentRef\":\"" + ref + "\",\"eventType\":\"" + type + "\",\"occurredAt\":\"" + occurredAt + "\""
				+ (location == null ? "" : ",\"location\":\"" + location + "\"") + (payload == null ? "" : ",\"payload\":" + payload) + "}";
	}

	void ingest(UUID tenant, String... events) {
		String body = "{\"events\":[" + String.join(",", events) + "]}";
		ingestion.ingest(tenant, "read-" + KEYS.incrementAndGet(), IngestRequest.parse(body.getBytes(StandardCharsets.UTF_8)));
	}

	ResultActions getAs(String apiKey, MockHttpServletRequestBuilder request) throws Exception {
		return mvc.perform(apiKey == null ? request : request.header(ApiKeyAuthenticationFilter.HEADER, apiKey));
	}

	ResultActions list(String query) throws Exception {
		return getAs(keyA, get("/v1/shipments" + (query.isEmpty() ? "" : "?" + query)));
	}

	List<String> refs(String query) throws Exception {
		String body = list(query).andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
		return JsonPath.read(body, "$.content[*].shipmentRef");
	}

	UUID shipmentId(UUID tenant, String ref) {
		return jdbc.sql("select id from shipments where tenant_id = :t and shipment_ref = :r")
			.param("t", tenant).param("r", ref).query(UUID.class).single();
	}

	// ------------------------------------------------------------------ 1-6 listing

	@Test
	void listsOnlyTheTenantsShipmentsWithDefaultPagingAndSort() throws Exception {
		String body = list("").andExpect(status().isOk())
			.andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
			.andExpect(jsonPath("$.page").value(0))
			.andExpect(jsonPath("$.size").value(20))
			.andExpect(jsonPath("$.totalElements").value(5))
			.andExpect(jsonPath("$.totalPages").value(1))
			.andExpect(jsonPath("$.sort").value("createdAt,desc"))
			.andExpect(jsonPath("$.content", hasSize(5)))
			.andReturn().getResponse().getContentAsString();

		// createdAt desc, then shipmentRef asc as the unique tie-breaker (S-001 / S-003 share T1).
		assertThat((List<String>) JsonPath.read(body, "$.content[*].shipmentRef")).containsExactly("S-005", "S-004", "S-002", "S-001", "S-003");
		assertThat((String) JsonPath.read(body, "$.content[3].shipmentId")).isEqualTo(shipmentId(tenantA, "S-001").toString());
		assertThat(body).doesNotContain(shipmentId(tenantB, "S-001").toString())
			.doesNotContain("B-ONLY")
			.doesNotContain(tenantA.toString())
			.doesNotContain("tenant");
	}

	@Test
	void filtersByState() throws Exception {
		assertThat(refs("state=DELIVERED")).containsExactly("S-004", "S-002");
		assertThat(refs("state=PENDING")).containsExactly("S-005");
		assertThat(refs("state=EXCEPTION")).as("B's EXCEPTION shipment is invisible to A").isEmpty();
		list("state=DELIVERED").andExpect(jsonPath("$.totalElements").value(2)).andExpect(jsonPath("$.totalPages").value(1));
	}

	@Test
	void filtersByExactShipmentRefWithinTheTenant() throws Exception {
		String body = list("shipmentRef=S-001").andExpect(jsonPath("$.totalElements").value(1)).andReturn().getResponse().getContentAsString();
		assertThat((String) JsonPath.read(body, "$.content[0].shipmentId")).isEqualTo(shipmentId(tenantA, "S-001").toString());
		assertThat((String) JsonPath.read(body, "$.content[0].state")).isEqualTo("LABEL_CREATED");
		assertThat(refs("shipmentRef=S-00")).as("exact match, not prefix").isEmpty();
		assertThat(refs("shipmentRef=s-001")).as("case-sensitive").isEmpty();
		assertThat(refs("shipmentRef=B-ONLY")).isEmpty();
	}

	@Test
	void filtersByCreatedAndUpdatedRangesHalfOpen() throws Exception {
		assertThat(refs("createdFrom=2026-09-02T08:00:00Z&createdTo=2026-09-04T08:00:00Z")).containsExactly("S-004", "S-002");
		assertThat(refs("createdFrom=2026-09-04T08:00:00Z")).containsExactly("S-005");
		assertThat(refs("createdTo=2026-09-01T08:00:00Z")).isEmpty();
		// Offset timestamps (same instant as 2026-09-03T08:00:00Z); passed as a parameter so '+' is not re-encoded.
		String offsetQuery = getAs(keyA, get("/v1/shipments").param("updatedFrom", "2026-09-03T13:30:00+05:30").param("sort", "shipmentRef"))
			.andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
		assertThat((List<String>) JsonPath.read(offsetQuery, "$.content[*].shipmentRef")).containsExactly("S-004", "S-005");
		assertThat(refs("createdFrom=2026-09-02T08:00:00Z&createdTo=2026-09-02T08:00:00Z")).isEmpty();
	}

	@Test
	void paginatesWithCorrectBoundariesAndNoGapsOrDuplicates() throws Exception {
		List<String> all = refs("");
		List<String> paged = new ArrayList<>();
		for (int page = 0; page < 3; page++) {
			String body = list("size=2&page=" + page).andExpect(status().isOk())
				.andExpect(jsonPath("$.totalElements").value(5))
				.andExpect(jsonPath("$.totalPages").value(3))
				.andExpect(jsonPath("$.page").value(page))
				.andExpect(jsonPath("$.size").value(2))
				.andReturn().getResponse().getContentAsString();
			paged.addAll(JsonPath.read(body, "$.content[*].shipmentRef"));
		}
		assertThat(paged).containsExactlyElementsOf(all);
		assertThat(refs("size=2&page=2")).containsExactly("S-003");
		list("size=2&page=3").andExpect(jsonPath("$.content", hasSize(0))).andExpect(jsonPath("$.totalElements").value(5));
		list("page=1000000").andExpect(status().isOk()).andExpect(jsonPath("$.content", hasSize(0)));
		list("size=1").andExpect(jsonPath("$.totalPages").value(5));
		list("size=100").andExpect(status().isOk()).andExpect(jsonPath("$.content", hasSize(5)));
		list("size=5").andExpect(jsonPath("$.totalPages").value(1));
	}

	@Test
	void sortingIsDeterministicWithUniqueTieBreaker() throws Exception {
		assertThat(refs("sort=shipmentRef")).containsExactly("S-001", "S-002", "S-003", "S-004", "S-005");
		assertThat(refs("sort=shipmentRef,desc")).containsExactly("S-005", "S-004", "S-003", "S-002", "S-001");
		assertThat(refs("sort=createdAt,asc")).containsExactly("S-001", "S-003", "S-002", "S-004", "S-005");
		// Nullable sort keys: nulls last in both directions, ties broken by shipmentRef asc.
		assertThat(refs("sort=expectedDeliveryAt,asc")).containsExactly("S-002", "S-005", "S-001", "S-003", "S-004");
		assertThat(refs("sort=expectedDeliveryAt,desc")).containsExactly("S-005", "S-002", "S-001", "S-003", "S-004");
		assertThat(refs("sort=stateSince,desc")).containsExactly("S-004", "S-002", "S-003", "S-001", "S-005");
		for (int i = 0; i < 5; i++) {
			assertThat(refs("sort=updatedAt,desc&size=3")).isEqualTo(refs("sort=updatedAt,desc&size=3"));
		}
	}

	@Test
	void emptyResultsAreWellFormed() throws Exception {
		list("state=RETURNED").andExpect(status().isOk())
			.andExpect(jsonPath("$.content", hasSize(0)))
			.andExpect(jsonPath("$.totalElements").value(0))
			.andExpect(jsonPath("$.totalPages").value(0));
		UUID empty = tenants.create("Empty").getId();
		String emptyKey = apiKeys.issue(empty, "e").plaintext();
		getAs(emptyKey, get("/v1/shipments")).andExpect(jsonPath("$.content", hasSize(0))).andExpect(jsonPath("$.totalElements").value(0));
		getAs(emptyKey, get("/v1/shipments/summary")).andExpect(jsonPath("$.totalShipments").value(0))
			.andExpect(jsonPath("$.byState.PENDING").value(0))
			.andExpect(jsonPath("$.byState.CANCELLED").value(0))
			.andExpect(jsonPath("$.withExpectedDelivery").value(0))
			.andExpect(jsonPath("$.withIgnoredEvents").value(0));
	}

	// ------------------------------------------------------------------ 7-9 details

	@Test
	void detailsReturnThePersistedProjection() throws Exception {
		String body = getAs(keyA, get("/v1/shipments/{ref}", "S-002")).andExpect(status().isOk())
			.andExpect(jsonPath("$.shipmentRef").value("S-002"))
			.andExpect(jsonPath("$.state").value("DELIVERED"))
			.andExpect(jsonPath("$.stateSince").value("2026-09-02T07:00:00Z"))
			.andExpect(jsonPath("$.expectedDeliveryAt").value("2026-09-02T18:00:00Z"))
			.andExpect(jsonPath("$.firstOccurredAt").value("2026-09-02T06:00:00Z"))
			.andExpect(jsonPath("$.lastOccurredAt").value("2026-09-02T07:00:00Z"))
			.andExpect(jsonPath("$.eventCount").value(2))
			.andExpect(jsonPath("$.ignoredEventCount").value(0))
			.andExpect(jsonPath("$.createdAt").value("2026-09-02T08:00:00Z"))
			.andExpect(jsonPath("$.updatedAt").value("2026-09-02T08:00:00Z"))
			.andReturn().getResponse().getContentAsString();
		assertThat((String) JsonPath.read(body, "$.shipmentId")).isEqualTo(shipmentId(tenantA, "S-002").toString());
		assertThat(body).doesNotContain("tenant");

		getAs(keyA, get("/v1/shipments/{ref}", "S-004")).andExpect(jsonPath("$.state").value("DELIVERED"))
			.andExpect(jsonPath("$.ignoredEventCount").value(1))
			.andExpect(jsonPath("$.lastOccurredAt").value("2026-09-03T07:00:00Z"));
		getAs(keyA, get("/v1/shipments/{ref}", "S-005")).andExpect(jsonPath("$.state").value("PENDING"))
			.andExpect(jsonPath("$.stateSince").doesNotExist()); // JSON null
	}

	@Test
	void detailsOfNonexistentAndOtherTenantShipmentsAreIndistinguishable() throws Exception {
		String missing = getAs(keyA, get("/v1/shipments/{ref}", "NOPE")).andExpect(status().isNotFound())
			.andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
			.andExpect(jsonPath("$.detail").value("Shipment not found."))
			.andReturn().getResponse().getContentAsString();
		String otherTenant = getAs(keyA, get("/v1/shipments/{ref}", "B-ONLY")).andExpect(status().isNotFound())
			.andReturn().getResponse().getContentAsString();

		assertThat(otherTenant.replace("B-ONLY", "{ref}")).isEqualTo(missing.replace("NOPE", "{ref}"));
		// The same ref resolves to each caller's own shipment.
		getAs(keyB, get("/v1/shipments/{ref}", "S-001")).andExpect(jsonPath("$.state").value("EXCEPTION"));
		getAs(keyA, get("/v1/shipments/{ref}", "S-001")).andExpect(jsonPath("$.state").value("LABEL_CREATED"));
	}

	@Test
	void refsNeedingEncodingAndTheReservedSummaryRefAreReachable() throws Exception {
		ingest(tenantA, ev("REF WITH SPACE é", "PICKED_UP", "2026-09-05T06:00:00Z", null), ev("summary", "PICKED_UP", "2026-09-05T06:00:00Z", null));
		getAs(keyA, get("/v1/shipments/{ref}", "REF WITH SPACE é")).andExpect(status().isOk())
			.andExpect(jsonPath("$.shipmentRef").value("REF WITH SPACE é"));
		getAs(keyA, get("/v1/shipments/{ref}/timeline", "REF WITH SPACE é")).andExpect(jsonPath("$.eventCount").value(1));
		// "/v1/shipments/summary" is the summary route; that shipment is reachable via the filter and its timeline.
		getAs(keyA, get("/v1/shipments/summary")).andExpect(jsonPath("$.totalShipments").value(7));
		assertThat(refs("shipmentRef=summary")).containsExactly("summary");
		getAs(keyA, get("/v1/shipments/summary/timeline")).andExpect(jsonPath("$.shipmentRef").value("summary"));
	}

	// ------------------------------------------------------------------ 10-12 timeline

	@Test
	void timelineUsesTheAgreedFoldOrderNotArrivalOrder() throws Exception {
		// Arrival order is deliberately the reverse of business order; ties exercise every key.
		clock.set(Instant.parse("2026-09-06T00:00:00Z"));
		ingest(tenantA, ev("TL", "DELIVERED", "2026-09-05T12:00:00Z", null));
		clock.set(Instant.parse("2026-09-06T01:00:00Z"));
		ingest(tenantA, ev("TL", "OUT_FOR_DELIVERY", "2026-09-05T12:00:00Z", null), // rank tie-break: before DELIVERED
				ev("TL", "ARRIVED_AT_FACILITY", "2026-09-05T10:00:00Z", "HYD", null),
				ev("TL", "ARRIVED_AT_FACILITY", "2026-09-05T10:00:00Z", "BLR", "{\"scan\":\"b\"}"),
				ev("TL", "ARRIVED_AT_FACILITY", "2026-09-05T10:00:00Z", "BLR", "{\"scan\":\"a\"}"),
				ev("TL", "ARRIVED_AT_FACILITY", "2026-09-05T10:00:00Z", null, null),
				ev("TL", "PICKED_UP", "2026-09-05T08:00:00Z", null, "{\"z\":1,\"a\":[2,1],\"n\":1.50}"));

		String body = getAs(keyA, get("/v1/shipments/{ref}/timeline", "TL")).andExpect(status().isOk())
			.andExpect(jsonPath("$.shipmentRef").value("TL"))
			.andExpect(jsonPath("$.eventCount").value(7))
			.andReturn().getResponse().getContentAsString();

		assertThat((List<String>) JsonPath.read(body, "$.events[*].eventType")).containsExactly("PICKED_UP", "ARRIVED_AT_FACILITY",
				"ARRIVED_AT_FACILITY", "ARRIVED_AT_FACILITY", "ARRIVED_AT_FACILITY", "OUT_FOR_DELIVERY", "DELIVERED");
		List<String> locations = JsonPath.read(body, "$.events[1:5].location");
		assertThat(locations).containsExactly(null, "BLR", "BLR", "HYD");
		assertThat((List<String>) JsonPath.read(body, "$.events[2:4].payload.scan")).containsExactly("a", "b");
		// DELIVERED arrived first (earlier received_at) but is ordered last: received_at is not an ordering key.
		assertThat((String) JsonPath.read(body, "$.events[6].receivedAt")).isEqualTo("2026-09-06T00:00:00Z");

		// Payload is the canonical text verbatim and matches the stored hash.
		Map<String, Object> first = JsonPath.read(body, "$.events[0]");
		String canonical = "{\"a\":[2,1],\"n\":1.5,\"z\":1}";
		assertThat(body).contains("\"payload\":" + canonical);
		assertThat(first.get("payloadSha256")).isEqualTo(HexFormat.of().formatHex(CanonicalJson.sha256(canonical)));
		assertThat(body).doesNotContain("tenant");
	}

	@Test
	void timelineIsTenantIsolatedAndUnknownRefsAreNotFound() throws Exception {
		String a = getAs(keyA, get("/v1/shipments/{ref}/timeline", "S-001")).andExpect(status().isOk())
			.andReturn().getResponse().getContentAsString();
		assertThat((List<String>) JsonPath.read(a, "$.events[*].eventType")).containsExactly("LABEL_CREATED");
		String b = getAs(keyB, get("/v1/shipments/{ref}/timeline", "S-001")).andReturn().getResponse().getContentAsString();
		assertThat((List<String>) JsonPath.read(b, "$.events[*].eventType")).containsExactly("EXCEPTION");
		assertThat(a).doesNotContain((String) JsonPath.read(b, "$.events[0].eventId"));

		String otherTenant = getAs(keyA, get("/v1/shipments/{ref}/timeline", "B-ONLY")).andExpect(status().isNotFound())
			.andReturn().getResponse().getContentAsString();
		String missing = getAs(keyA, get("/v1/shipments/{ref}/timeline", "NOPE")).andExpect(status().isNotFound())
			.andExpect(jsonPath("$.detail").value("Shipment not found."))
			.andReturn().getResponse().getContentAsString();
		assertThat(otherTenant.replace("B-ONLY", "{ref}")).isEqualTo(missing.replace("NOPE", "{ref}"));
	}

	// ------------------------------------------------------------------ 13-14 summary

	@Test
	void summaryAggregatesInTheDatabaseWithAllStatesPresent() throws Exception {
		String body = getAs(keyA, get("/v1/shipments/summary")).andExpect(status().isOk())
			.andExpect(jsonPath("$.totalShipments").value(5))
			.andExpect(jsonPath("$.byState.PENDING").value(1))
			.andExpect(jsonPath("$.byState.LABEL_CREATED").value(1))
			.andExpect(jsonPath("$.byState.IN_TRANSIT").value(1))
			.andExpect(jsonPath("$.byState.DELIVERED").value(2))
			.andExpect(jsonPath("$.byState.EXCEPTION").value(0))
			.andExpect(jsonPath("$.byState.CANCELLED").value(0))
			.andExpect(jsonPath("$.withExpectedDelivery").value(2))
			.andExpect(jsonPath("$.withIgnoredEvents").value(1))
			.andReturn().getResponse().getContentAsString();

		Map<String, Integer> byState = JsonPath.read(body, "$.byState");
		assertThat(byState.keySet()).containsExactly("PENDING", "LABEL_CREATED", "IN_TRANSIT", "OUT_FOR_DELIVERY",
				"DELIVERY_FAILED", "EXCEPTION", "RETURNING", "DELIVERED", "RETURNED", "CANCELLED");
		assertThat(byState.values().stream().mapToInt(Integer::intValue).sum()).isEqualTo(5);
		Integer dbTotal = jdbc.sql("select count(*) from shipments where tenant_id = :t").param("t", tenantA).query(Integer.class).single();
		assertThat(dbTotal).isEqualTo(5);
	}

	@Test
	void summaryIsTenantIsolated() throws Exception {
		getAs(keyB, get("/v1/shipments/summary")).andExpect(jsonPath("$.totalShipments").value(2))
			.andExpect(jsonPath("$.byState.EXCEPTION").value(1))
			.andExpect(jsonPath("$.byState.IN_TRANSIT").value(1))
			.andExpect(jsonPath("$.byState.DELIVERED").value(0))
			.andExpect(jsonPath("$.withExpectedDelivery").value(0));
	}

	// ------------------------------------------------------------------ 15 invalid input

	@Test
	void invalidListingParametersAreRejected() throws Exception {
		Map<String, String> cases = Map.ofEntries(Map.entry("page=-1", "page must be >= 0"),
				Map.entry("size=0", "size must be between 1 and 100"), Map.entry("size=101", "size must be between 1 and 100"),
				Map.entry("size=abc", "size must be an integer"), Map.entry("page=1.5", "page must be an integer"),
				Map.entry("sort=bogus", "Unsupported sort field"), Map.entry("sort=created_at", "Unsupported sort field"),
				Map.entry("sort=createdAt,up", "sort direction"), Map.entry("sort=createdAt,desc,x", "sort must be"),
				Map.entry("sort=createdAt;drop table shipments", "Unsupported sort field"),
				Map.entry("state=LOST", "state must be one of"), Map.entry("state=delivered", "state must be one of"),
				Map.entry("createdFrom=2026-09-01", "createdFrom must be an ISO-8601"),
				Map.entry("updatedTo=yesterday", "updatedTo must be an ISO-8601"),
				Map.entry("createdFrom=2026-09-03T00:00:00Z&createdTo=2026-09-01T00:00:00Z", "createdFrom must not be after createdTo"),
				Map.entry("shipmentRef=", "shipmentRef must be 1-100"),
				Map.entry("tenantId=" + UUID.randomUUID(), "Unknown query parameter 'tenantId'"),
				Map.entry("state=DELIVERED&state=PENDING", "must be given exactly once"),
				Map.entry("pageSize=5", "Unknown query parameter 'pageSize'"));
		for (Map.Entry<String, String> c : cases.entrySet()) {
			list(c.getKey()).andExpect(status().isBadRequest())
				.andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
				.andExpect(jsonPath("$.detail", containsString(c.getValue())));
		}
	}

	@Test
	void singleResourceEndpointsRejectQueryParameters() throws Exception {
		String tenantHint = "tenantId=" + tenantB;
		getAs(keyA, get("/v1/shipments/S-001?" + tenantHint)).andExpect(status().isBadRequest());
		getAs(keyA, get("/v1/shipments/S-001/timeline?" + tenantHint)).andExpect(status().isBadRequest());
		getAs(keyA, get("/v1/shipments/summary?" + tenantHint)).andExpect(status().isBadRequest());
	}

	// ------------------------------------------------------------------ 16 authentication

	@Test
	void everyReadEndpointRequiresAuthentication() throws Exception {
		for (String path : List.of("/v1/shipments", "/v1/shipments?state=DELIVERED", "/v1/shipments/summary", "/v1/shipments/S-001",
				"/v1/shipments/S-001/timeline", "/v1/shipments/NOPE")) {
			getAs(null, get(path)).andExpect(status().isUnauthorized());
			getAs("lp_00000000_" + "A".repeat(43), get(path)).andExpect(status().isUnauthorized());
		}
	}

	@Test
	void revokedKeysCannotRead() throws Exception {
		var issued = apiKeys.issue(tenantA, "short-lived");
		getAs(issued.plaintext(), get("/v1/shipments")).andExpect(status().isOk());
		apiKeys.revoke(tenantA, issued.key().getId());
		getAs(issued.plaintext(), get("/v1/shipments")).andExpect(status().isUnauthorized());
	}

	@Test
	void exceptionsEndpointServesOnlyPersistedRecords() throws Exception {
		// Step 7 implemented exception records. Shipment state and anomaly counts are never presented as
		// exception records: this tenant has shipments (one in EXCEPTION state for tenant B) but no records.
		getAs(keyA, get("/v1/exceptions")).andExpect(status().isOk())
			.andExpect(jsonPath("$.content", hasSize(0)))
			.andExpect(jsonPath("$.totalElements").value(0));
		getAs(keyB, get("/v1/exceptions?status=ALL")).andExpect(jsonPath("$.totalElements").value(0));
		getAs(null, get("/v1/exceptions")).andExpect(status().isUnauthorized());
	}

	@Test
	void timelineRefusesToServeATamperedPayload() throws Exception {
		jdbc.sql("""
				insert into events (id, tenant_id, shipment_id, shipment_ref, event_type, occurred_at, received_at,
				                    location, payload, payload_sha256)
				values (:id, :t, :s, 'S-003', 'IN_TRANSIT', '2026-09-01T09:00:00Z', '2026-09-01T09:00:00Z', null,
				        '{"a":1}'::jsonb, :hash)
				""")
			.param("id", UUID.randomUUID())
			.param("t", tenantA)
			.param("s", shipmentId(tenantA, "S-003"))
			.param("hash", CanonicalJson.sha256("{\"a\":2}"))
			.update();

		org.assertj.core.api.Assertions.assertThatThrownBy(() -> getAs(keyA, get("/v1/shipments/S-003/timeline")))
			.hasRootCauseInstanceOf(com.deekshith.logipulse.event.StoredEventIntegrityException.class);
	}

	@Test
	void readsDoNotModifyProjections() throws Exception {
		String before = jdbc.sql("select string_agg(shipment_ref || state || updated_at::text, ',' order by shipment_ref) from shipments where tenant_id = :t")
			.param("t", tenantA).query(String.class).single();
		list("").andExpect(status().isOk());
		getAs(keyA, get("/v1/shipments/summary")).andExpect(status().isOk());
		getAs(keyA, get("/v1/shipments/S-002/timeline")).andExpect(status().isOk());
		String after = jdbc.sql("select string_agg(shipment_ref || state || updated_at::text, ',' order by shipment_ref) from shipments where tenant_id = :t")
			.param("t", tenantA).query(String.class).single();
		assertThat(after).isEqualTo(before);
	}

}
