package com.deekshith.logipulse.exceptions;

import static com.deekshith.logipulse.common.SqlTime.utc;

import com.deekshith.logipulse.exceptions.rules.ActiveRecord;
import com.deekshith.logipulse.exceptions.rules.ExceptionType;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/** Worker-side writes to exception_records. Tenant-scoped; never changes status, details or keys. */
@Repository
class ExceptionRecordRepository {

	private final JdbcClient jdbc;

	ExceptionRecordRepository(JdbcClient jdbc) {
		this.jdbc = jdbc;
	}

	List<ActiveRecord> activeRecords(UUID tenantId, UUID shipmentId) {
		return jdbc.sql("""
				select id, exception_type, detection_key, condition_cleared_at is not null as cleared
				  from exception_records
				 where tenant_id = :t and shipment_id = :s and status in ('OPEN', 'ACKNOWLEDGED')
				 order by id
				""").param("t", tenantId).param("s", shipmentId)
			.query((rs, n) -> new ActiveRecord(rs.getObject("id", UUID.class), ExceptionType.valueOf(rs.getString("exception_type")),
					rs.getString("detection_key"), rs.getBoolean("cleared")))
			.list();
	}

	/**
	 * Opens a record unless the episode was ever recorded (episode key) or another STALLED/LATE episode is
	 * active (one-active index). {@code ON CONFLICT DO NOTHING} without a target covers both.
	 *
	 * @return true if a record was opened
	 */
	boolean openIfAbsent(UUID tenantId, UUID shipmentId, String shipmentRef, ExceptionType type, String detectionKey,
			String detailsJson, Instant now) {
		return jdbc.sql("""
				insert into exception_records (id, tenant_id, shipment_id, shipment_ref, exception_type, detection_key,
				                               details, status, opened_at)
				values (:id, :t, :s, :ref, :type, :key, cast(:details as jsonb), 'OPEN', :now)
				on conflict do nothing
				""")
			.param("id", UUID.randomUUID())
			.param("t", tenantId)
			.param("s", shipmentId)
			.param("ref", shipmentRef)
			.param("type", type.name())
			.param("key", detectionKey)
			.param("details", detailsJson)
			.param("now", utc(now))
			.update() == 1;
	}

	/** Sets the historical hint once; a record resolved meanwhile (or already marked) is untouched. */
	boolean markConditionCleared(UUID tenantId, UUID recordId, Instant now) {
		return jdbc.sql("""
				update exception_records set condition_cleared_at = :now
				 where tenant_id = :t and id = :id and status in ('OPEN', 'ACKNOWLEDGED') and condition_cleared_at is null
				""").param("now", utc(now)).param("t", tenantId).param("id", recordId).update() == 1;
	}

}
