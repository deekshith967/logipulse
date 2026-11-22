package com.deekshith.logipulse.event;

import static com.deekshith.logipulse.common.SqlTime.utc;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.hamcrest.Matchers.containsString;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.deekshith.logipulse.apikey.ApiKeyService;
import com.deekshith.logipulse.auth.ApiKeyAuthenticationFilter;
import com.deekshith.logipulse.shipment.state.ShipmentState;
import com.deekshith.logipulse.support.PostgresIntegrationTest;
import com.deekshith.logipulse.tenant.TenantService;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;

/** The state engine wired into ingestion: derived projection columns in PostgreSQL 17. */
class ShipmentProjectionIntegrationTest extends PostgresIntegrationTest {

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

	UUID tenant;

	String apiKey;

	@BeforeEach
	void tenant() {
		tenant = tenants.create("Projection").getId();
		apiKey = apiKeys.issue(tenant, "p").plaintext();
	}

	static String e(String ref, String type, String at) {
		return EventIngestionTest.event(ref, type, at, null, null);
	}

	static String e(String ref, String type, String at, String payload) {
		return EventIngestionTest.event(ref, type, at, null, payload);
	}

	ResultActions ingest(String... events) throws Exception {
		return mvc.perform(post("/v1/events").contentType(MediaType.APPLICATION_JSON)
			.header(ApiKeyAuthenticationFilter.HEADER, apiKey)
			.header("Idempotency-Key", "proj-" + KEYS.incrementAndGet())
			.content(EventIngestionTest.body(events)));
	}

	StoredProjection projection(String ref) {
		return StoredProjection.assertConsistent(jdbc, tenant, ref);
	}

	static Instant at(String iso) {
		return Instant.parse(iso);
	}

	@Test
	void firstEventCreatesTheShipmentWithItsDerivedState() throws Exception {
		ingest(e("P-NEW", "LABEL_CREATED", "2026-08-01T08:00:00Z")).andExpect(status().isOk());

		StoredProjection p = projection("P-NEW");
		assertThat(p.state()).isEqualTo(ShipmentState.LABEL_CREATED);
		assertThat(p.stateSince()).isEqualTo(at("2026-08-01T08:00:00Z"));
		assertThat(p.eventCount()).isEqualTo(1);
		assertThat(p.ignoredEventCount()).isZero();
	}

	@Test
	void outOfOrderBatchesConvergeAndLateEarlierEventsDoNotRegressDelivered() throws Exception {
		ingest(e("P-OOO", "DELIVERED", "2026-08-01T14:00:00Z")).andExpect(status().isOk());
		assertThat(projection("P-OOO").state()).isEqualTo(ShipmentState.DELIVERED);

		clock.advance(Duration.ofHours(1));
		ingest(e("P-OOO", "OUT_FOR_DELIVERY", "2026-08-01T09:00:00Z"), e("P-OOO", "PICKED_UP", "2026-08-01T07:00:00Z"))
			.andExpect(status().isOk());

		StoredProjection p = projection("P-OOO");
		assertThat(p.state()).isEqualTo(ShipmentState.DELIVERED);
		assertThat(p.stateSince()).isEqualTo(at("2026-08-01T14:00:00Z"));
		assertThat(p.firstOccurredAt()).isEqualTo(at("2026-08-01T07:00:00Z"));
		assertThat(p.lastOccurredAt()).isEqualTo(at("2026-08-01T14:00:00Z"));
		assertThat(p.eventCount()).isEqualTo(3);
		assertThat(p.ignoredEventCount()).isZero();
	}

	@Test
	void eventsAfterDeliveryAreStoredButIgnored() throws Exception {
		ingest(e("P-AFTER", "OUT_FOR_DELIVERY", "2026-08-01T09:00:00Z"), e("P-AFTER", "DELIVERED", "2026-08-01T14:00:00Z"));
		ingest(e("P-AFTER", "IN_TRANSIT", "2026-08-01T16:00:00Z"), e("P-AFTER", "RETURNED", "2026-08-01T18:00:00Z"));

		StoredProjection p = projection("P-AFTER");
		assertThat(p.state()).isEqualTo(ShipmentState.DELIVERED);
		assertThat(p.stateSince()).isEqualTo(at("2026-08-01T14:00:00Z"));
		assertThat(p.eventCount()).isEqualTo(4);
		assertThat(p.ignoredEventCount()).isEqualTo(2);
		assertThat(p.lastOccurredAt()).isEqualTo(at("2026-08-01T18:00:00Z"));
		Integer stored = jdbc.sql("select count(*) from events where tenant_id = :t and shipment_ref = 'P-AFTER'")
			.param("t", tenant).query(Integer.class).single();
		assertThat(stored).isEqualTo(4); // immutable log keeps the ignored events
	}

	@Test
	void lateReturnInitiatedBeforeDeliveredRederivesToReturning() throws Exception {
		ingest(e("P-RET", "PICKED_UP", "2026-08-01T08:00:00Z"), e("P-RET", "DELIVERED", "2026-08-01T14:00:00Z"));
		assertThat(projection("P-RET").state()).isEqualTo(ShipmentState.DELIVERED);

		ingest(e("P-RET", "RETURN_INITIATED", "2026-08-01T10:00:00Z")).andExpect(status().isOk());

		StoredProjection p = projection("P-RET");
		assertThat(p.state()).isEqualTo(ShipmentState.RETURNING);
		assertThat(p.stateSince()).isEqualTo(at("2026-08-01T10:00:00Z"));
		assertThat(p.ignoredEventCount()).isEqualTo(1); // DELIVERED_DURING_RETURN
	}

	@Test
	void etaIsDerivedAndFrozenAtTheFirstTerminalTransition() throws Exception {
		ingest(e("P-ETA", "LABEL_CREATED", "2026-08-01T08:00:00Z", "{\"estimatedDeliveryAt\":\"2026-08-05T18:00:00Z\"}"),
				e("P-ETA", "OUT_FOR_DELIVERY", "2026-08-04T08:00:00Z", "{\"estimatedDeliveryAt\":\"2026-08-04T17:00:00+05:30\"}"));
		assertThat(projection("P-ETA").expectedDeliveryAt()).isEqualTo(at("2026-08-04T11:30:00Z"));

		ingest(e("P-ETA", "DELIVERED", "2026-08-04T11:00:00Z", "{\"estimatedDeliveryAt\":\"2026-09-01T00:00:00Z\",\"sig\":\"a\"}"),
				e("P-ETA", "DELIVERED", "2026-08-04T12:00:00Z", "{\"estimatedDeliveryAt\":\"2026-09-02T00:00:00Z\",\"sig\":\"b\"}"),
				e("P-ETA", "ETA_UPDATED", "2026-08-04T13:00:00Z", "{\"estimatedDeliveryAt\":null}"));

		StoredProjection p = projection("P-ETA");
		assertThat(p.state()).isEqualTo(ShipmentState.DELIVERED);
		assertThat(p.stateSince()).isEqualTo(at("2026-08-04T11:00:00Z"));
		assertThat(p.expectedDeliveryAt()).isEqualTo(at("2026-08-04T11:30:00Z"));
		assertThat(p.ignoredEventCount()).isEqualTo(1); // only the ETA_UPDATED after delivery
	}

	@Test
	void etaOnlyShipmentStaysPending() throws Exception {
		ingest(e("P-PEND", "ETA_UPDATED", "2026-08-01T08:00:00Z", "{\"estimatedDeliveryAt\":\"2026-08-06T00:00:00Z\"}"));
		StoredProjection p = projection("P-PEND");
		assertThat(p.state()).isEqualTo(ShipmentState.PENDING);
		assertThat(p.stateSince()).isNull();
		assertThat(p.expectedDeliveryAt()).isEqualTo(at("2026-08-06T00:00:00Z"));
	}

	@Test
	void exceptionResumeAndReturnFlowThroughIngestion() throws Exception {
		ingest(e("P-EXC", "PICKED_UP", "2026-08-01T08:00:00Z"), e("P-EXC", "EXCEPTION", "2026-08-01T09:00:00Z"));
		assertThat(projection("P-EXC").state()).isEqualTo(ShipmentState.EXCEPTION);
		ingest(e("P-EXC", "ARRIVED_AT_FACILITY", "2026-08-01T10:00:00Z"));
		assertThat(projection("P-EXC").state()).isEqualTo(ShipmentState.IN_TRANSIT);

		ingest(e("P-RX", "RETURN_INITIATED", "2026-08-01T08:00:00Z"), e("P-RX", "EXCEPTION", "2026-08-01T09:00:00Z"),
				e("P-RX", "OUT_FOR_DELIVERY", "2026-08-01T10:00:00Z"), e("P-RX", "DELIVERED", "2026-08-01T11:00:00Z"));
		StoredProjection p = projection("P-RX");
		assertThat(p.state()).isEqualTo(ShipmentState.RETURNING);
		assertThat(p.ignoredEventCount()).isEqualTo(1);
		ingest(e("P-RX", "RETURNED", "2026-08-01T12:00:00Z"));
		assertThat(projection("P-RX").state()).isEqualTo(ShipmentState.RETURNED);
	}

	@Test
	void unsupportedEventTypeAndInvalidEtaRejectTheWholeBatch() throws Exception {
		ingest(e("P-BAD", "PICKED_UP", "2026-08-01T08:00:00Z"), e("P-BAD", "CANCELLED", "2026-08-01T09:00:00Z"))
			.andExpect(status().isBadRequest())
			.andExpect(jsonPath("$.detail", containsString("events[1].eventType 'CANCELLED' is not supported")));
		ingest(e("P-BAD", "PICKED_UP", "2026-08-01T08:00:00Z"),
				e("P-BAD", "DELIVERED", "2026-08-01T09:00:00Z", "{\"estimatedDeliveryAt\":\"2026-08-02\"}"))
			.andExpect(status().isBadRequest())
			.andExpect(jsonPath("$.detail", containsString("events[1].payload.estimatedDeliveryAt")));
		Integer shipments = jdbc.sql("select count(*) from shipments where tenant_id = :t and shipment_ref = 'P-BAD'")
			.param("t", tenant).query(Integer.class).single();
		assertThat(shipments).isZero();
	}

	@Test
	void storedUnknownEventTypesDoNotBreakDerivation() throws Exception {
		ingest(e("P-LEGACY", "PICKED_UP", "2026-08-01T08:00:00Z"));
		UUID shipmentId = shipmentId("P-LEGACY");
		insertRaw(shipmentId, "P-LEGACY", "LEGACY_SCAN", at("2026-08-01T06:00:00Z"), "{\"legacy\":true}",
				CanonicalJson.sha256("{\"legacy\":true}"));

		ingest(e("P-LEGACY", "OUT_FOR_DELIVERY", "2026-08-01T10:00:00Z")).andExpect(status().isOk());

		StoredProjection p = projection("P-LEGACY");
		assertThat(p.state()).isEqualTo(ShipmentState.OUT_FOR_DELIVERY);
		assertThat(p.eventCount()).isEqualTo(3);
		assertThat(p.ignoredEventCount()).isEqualTo(1);
		assertThat(p.firstOccurredAt()).isEqualTo(at("2026-08-01T06:00:00Z"));
	}

	@Test
	void payloadHashMismatchFailsLoudlyAndRollsBack() throws Exception {
		ingest(e("P-TAMPER", "PICKED_UP", "2026-08-01T08:00:00Z"));
		UUID shipmentId = shipmentId("P-TAMPER");
		insertRaw(shipmentId, "P-TAMPER", "IN_TRANSIT", at("2026-08-01T09:00:00Z"), "{\"a\":1}", CanonicalJson.sha256("{\"a\":2}"));
		StoredProjection before = StoredProjection.load(jdbc, tenant, "P-TAMPER");

		IngestRequest req = IngestRequest.parse(EventIngestionTest.body(e("P-TAMPER", "OUT_FOR_DELIVERY", "2026-08-01T10:00:00Z"))
			.getBytes(StandardCharsets.UTF_8));
		assertThatThrownBy(() -> ingestion.ingest(tenant, "tamper-key", req)).isExactlyInstanceOf(StoredEventIntegrityException.class)
			.hasMessageContaining("does not match payload_sha256");

		assertThat(StoredProjection.load(jdbc, tenant, "P-TAMPER")).isEqualTo(before);
		Integer outForDelivery = jdbc.sql("select count(*) from events where tenant_id = :t and event_type = 'OUT_FOR_DELIVERY' and shipment_ref = 'P-TAMPER'")
			.param("t", tenant).query(Integer.class).single();
		assertThat(outForDelivery).isZero();
		Integer keys = jdbc.sql("select count(*) from idempotency_keys where tenant_id = :t and idempotency_key = 'tamper-key'")
			.param("t", tenant).query(Integer.class).single();
		assertThat(keys).isZero();
	}

	@Test
	void sameRefInTwoTenantsHasIndependentStates() throws Exception {
		UUID other = tenants.create("Projection other").getId();
		ingest(e("P-SHARED", "DELIVERED", "2026-08-01T14:00:00Z"));
		ingestion.ingest(other, "other-1", IngestRequest.parse(
				EventIngestionTest.body(e("P-SHARED", "EXCEPTION", "2026-08-01T15:00:00Z")).getBytes(StandardCharsets.UTF_8)));

		assertThat(projection("P-SHARED").state()).isEqualTo(ShipmentState.DELIVERED);
		assertThat(StoredProjection.assertConsistent(jdbc, other, "P-SHARED").state()).isEqualTo(ShipmentState.EXCEPTION);
	}

	@Test
	void v3ConstraintsGuardTheProjection() throws Exception {
		ingest(e("P-CK", "PICKED_UP", "2026-08-01T08:00:00Z"));
		assertThatThrownBy(() -> updateShipment("state = 'LOST'")).isInstanceOf(DataIntegrityViolationException.class)
			.hasMessageContaining("ck_shipments_state");
		assertThatThrownBy(() -> updateShipment("state = 'PENDING'")).hasMessageContaining("ck_shipments_state_since");
		assertThatThrownBy(() -> updateShipment("state_since = null")).hasMessageContaining("ck_shipments_state_since");
		assertThatThrownBy(() -> updateShipment("ignored_event_count = event_count + 1")).hasMessageContaining("ck_shipments_ignored_count");
		assertThatThrownBy(() -> updateShipment("ignored_event_count = -1")).hasMessageContaining("ck_shipments_ignored_count");
		assertThatThrownBy(() -> updateShipment("state = null")).isInstanceOf(DataIntegrityViolationException.class);
		assertThat(projection("P-CK").state()).isEqualTo(ShipmentState.IN_TRANSIT);
	}

	private void updateShipment(String set) {
		jdbc.sql("update shipments set " + set + " where tenant_id = :t and shipment_ref = 'P-CK'").param("t", tenant).update();
	}

	private UUID shipmentId(String ref) {
		return jdbc.sql("select id from shipments where tenant_id = :t and shipment_ref = :ref")
			.param("t", tenant).param("ref", ref).query(UUID.class).single();
	}

	/** Simulates legacy or corrupted rows that bypassed ingestion validation. */
	private void insertRaw(UUID shipmentId, String ref, String type, Instant occurredAt, String payload, byte[] hash) {
		jdbc.sql("""
				insert into events (id, tenant_id, shipment_id, shipment_ref, event_type, occurred_at, received_at,
				                    location, payload, payload_sha256)
				values (:id, :t, :s, :ref, :type, :at, :at, null, cast(:payload as jsonb), :hash)
				""")
			.param("id", UUID.randomUUID())
			.param("t", tenant)
			.param("s", shipmentId)
			.param("ref", ref)
			.param("type", type)
			.param("at", utc(occurredAt))
			.param("payload", payload)
			.param("hash", hash)
			.update();
	}

}
