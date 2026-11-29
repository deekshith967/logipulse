package com.deekshith.logipulse.shipment;

import static org.assertj.core.api.Assertions.assertThat;

import com.deekshith.logipulse.event.EventIngestionService;
import com.deekshith.logipulse.event.IngestRequest;
import com.deekshith.logipulse.shipment.ShipmentQuery.SortField;
import com.deekshith.logipulse.shipment.state.ShipmentState;
import com.deekshith.logipulse.support.PostgresIntegrationTest;
import com.deekshith.logipulse.support.QueryPlans;
import com.deekshith.logipulse.tenant.TenantService;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Step 12 (C5): {@code ix_shipments_tenant_created} can serve the shipment listing's default order, its
 * createdAt ranges and state filters without sorting the tenant's shipments, for exactly the SQL the
 * repository runs; and an index-ordered plan returns the same deterministic order (ties by shipment_ref in
 * the C collation) as before.
 */
class ShipmentListingIndexTest extends PostgresIntegrationTest {

	static final Instant T0 = Instant.parse("2026-11-25T08:00:00Z");

	static final String INDEX = "ix_shipments_tenant_created";

	@Autowired
	ShipmentReadRepository repository;

	@Autowired
	EventIngestionService ingestion;

	@Autowired
	TenantService tenants;

	@Autowired
	JdbcClient jdbc;

	@Autowired
	PlatformTransactionManager transactionManager;

	UUID tenant;

	@BeforeEach
	void tenant() {
		tenant = tenants.create("Listing index").getId();
		clock.set(T0);
	}

	static ShipmentQuery query(ShipmentState state, Instant createdFrom, Instant createdTo, boolean descending, int page) {
		return new ShipmentQuery(state, null, createdFrom, createdTo, null, null, SortField.createdAt, descending, page, 20);
	}

	QueryPlans.Plan plan(ShipmentQuery query) {
		ShipmentReadRepository.ListStatement statement = repository.listStatement(tenant, query);
		return QueryPlans.explain(jdbc, transactionManager, statement.pageSql(), statement.params());
	}

	@Test
	void theDefaultListingIsServedByTheIndexInBothDirections() {
		for (boolean descending : new boolean[] { true, false }) {
			QueryPlans.Plan plan = plan(query(null, null, null, descending, 0));
			assertThat(plan.indexNames()).as("descending=%s", descending).contains(INDEX);
			assertThat(plan.hasFullSort()).as("descending=%s: %s", descending, plan.json()).isFalse();
		}
	}

	@Test
	void deepPagesCreatedAtRangesAndStateFiltersAreServedByTheIndex() {
		List<ShipmentQuery> queries = List.of(query(null, null, null, true, 2500),
				query(null, T0.minusSeconds(3600), T0, true, 0),
				query(ShipmentState.IN_TRANSIT, null, null, true, 0),
				query(ShipmentState.RETURNED, T0.minusSeconds(86400), null, false, 3));
		for (ShipmentQuery q : queries) {
			QueryPlans.Plan plan = plan(q);
			assertThat(plan.indexNames()).as("%s", q).contains(INDEX);
			assertThat(plan.hasFullSort()).as("%s: %s", q, plan.json()).isFalse();
		}
	}

	@Test
	void anIndexOrderedPlanKeepsTheDeterministicTieBreak() {
		// Same created_at for all three; "C" order (B < a < b) differs from the en_US collation (a < b < B).
		String body = "{\"events\":[" + String.join(",", List.of(ev("b-1"), ev("B-2"), ev("a-3"))) + "]}";
		ingestion.ingest(tenant, "listing-index-1", IngestRequest.parse(body.getBytes(StandardCharsets.UTF_8)));

		List<String> refs = new TransactionTemplate(transactionManager).execute(status -> {
			jdbc.sql("set local enable_seqscan = off").update();
			jdbc.sql("set local enable_bitmapscan = off").update();
			jdbc.sql("set local enable_sort = off").update();
			return repository.find(tenant, query(null, null, null, true, 0)).content().stream().map(ShipmentView::shipmentRef).toList();
		});

		assertThat(refs).containsExactly("B-2", "a-3", "b-1");
	}

	static String ev(String ref) {
		return "{\"shipmentRef\":\"" + ref + "\",\"eventType\":\"PICKED_UP\",\"occurredAt\":\"" + T0 + "\"}";
	}

}
