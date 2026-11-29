package com.deekshith.logipulse.exceptions;

import com.deekshith.logipulse.exceptions.queue.ExceptionCheckQueue;
import com.deekshith.logipulse.exceptions.rules.ExceptionRules;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Reconciliation sweep (daily and at startup). Re-enqueues every shipment that may need evaluation:
 * <ol type="a">
 * <li>it has no queue row;</li>
 * <li>its event set grew since the last evaluation ({@code evaluated_event_count} is NULL or below the
 * persisted {@code event_count}): this catches every anomaly, including INVALID_ESTIMATED_DELIVERY on
 * terminal shipments, which does not increment ignored_event_count;</li>
 * <li>it was evaluated with an older {@link ExceptionRules#RULES_VERSION};</li>
 * <li>it is non-terminal (time-based rules depend on configurable thresholds).</li>
 * </ol>
 * (b) to (d) apply only to rows that are not in failure handling ({@code attempts = 0}). A row backing off
 * after a failure already has its retry scheduled, and a row parked after {@code worker.max-attempts}
 * failures ({@code due_at IS NULL AND attempts > 0}) is never retried by the sweep: otherwise every startup
 * and every 03:00 run would retry all broken shipments at once. New events, a resolution or a manual
 * re-queue make such a row due again.
 * Keyset batches over {@code (tenant_id, id)} (prefix of the unique shipments index), one transaction per
 * batch, rows written one at a time in {@code (tenant_id, shipment_id)} order, never waiting on a locked
 * queue row. A crash resumes on the next run; fully evaluated terminal shipments are never re-enqueued.
 */
@Component
public class ExceptionReconciliation {

	private static final Logger log = LoggerFactory.getLogger(ExceptionReconciliation.class);

	private static final UUID NIL = new UUID(0, 0);

	private final JdbcClient jdbc;

	private final ExceptionCheckQueue queue;

	private final ExceptionProperties properties;

	private final Clock clock;

	private final TransactionTemplate tx;

	ExceptionReconciliation(JdbcClient jdbc, ExceptionCheckQueue queue, ExceptionProperties properties, Clock clock,
			PlatformTransactionManager transactionManager) {
		this.jdbc = jdbc;
		this.queue = queue;
		this.properties = properties;
		this.clock = clock;
		this.tx = new TransactionTemplate(transactionManager);
		this.tx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
	}

	private record Candidate(UUID tenantId, UUID shipmentId, String shipmentRef) {
	}

	/** @return the number of shipments enqueued */
	public int sweep() {
		return sweep(ExceptionRules.RULES_VERSION);
	}

	int sweep(int rulesVersion) {
		return sweep(rulesVersion, null);
	}

	/**
	 * TEST SEAM (package-private): {@code onlyTenant} limits the sweep to one tenant, so concurrency tests in
	 * the shared test database are not affected by other tests' deliberately broken shipments. Production
	 * always sweeps every tenant ({@code onlyTenant == null}).
	 */
	int sweep(int rulesVersion, UUID onlyTenant) {
		int batchSize = properties.getReconciliation().getBatchSize();
		String tenantFilter = onlyTenant == null ? "" : " and s.tenant_id = :onlyTenant";
		UUID lastTenant = NIL;
		UUID lastShipment = NIL;
		int total = 0;
		while (true) {
			UUID afterTenant = lastTenant;
			UUID afterShipment = lastShipment;
			List<Candidate> batch = tx.execute(status -> {
				var spec = jdbc.sql("""
					select s.tenant_id, s.id, s.shipment_ref
					  from shipments s
					  left join exception_checks c on c.tenant_id = s.tenant_id and c.shipment_id = s.id
					 where (s.tenant_id, s.id) > (:afterTenant, :afterShipment)""" + tenantFilter + """

					   and ( c.shipment_id is null
					      or ( c.attempts = 0
					       and ( c.evaluated_event_count is null or c.evaluated_event_count < s.event_count
					          or c.evaluated_rules_version < :rulesVersion
					          or s.state not in ('DELIVERED', 'RETURNED', 'CANCELLED') ) ) )
					 order by s.tenant_id, s.id
					 limit :limit
					""");
				if (onlyTenant != null) {
					spec = spec.param("onlyTenant", onlyTenant);
				}
				return spec
				.param("afterTenant", afterTenant)
				.param("afterShipment", afterShipment)
				.param("rulesVersion", rulesVersion)
				.param("limit", batchSize)
				.query((rs, n) -> new Candidate(rs.getObject("tenant_id", UUID.class), rs.getObject("id", UUID.class),
						rs.getString("shipment_ref")))
				.list();
			});
			if (batch == null || batch.isEmpty()) {
				break;
			}
			Instant now = clock.instant();
			tx.executeWithoutResult(status -> batch.forEach(c -> queue.enqueueWithoutWaiting(c.tenantId(),
					new ExceptionCheckQueue.ShipmentKey(c.shipmentId(), c.shipmentRef()), now)));
			total += batch.size();
			Candidate last = batch.get(batch.size() - 1);
			lastTenant = last.tenantId();
			lastShipment = last.shipmentId();
			if (batch.size() < batchSize) {
				break;
			}
		}
		log.info("Exception reconciliation enqueued {} shipment(s)", total);
		return total;
	}

}
