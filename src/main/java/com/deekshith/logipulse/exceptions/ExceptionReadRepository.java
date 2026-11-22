package com.deekshith.logipulse.exceptions;

import com.deekshith.logipulse.exceptions.ExceptionView.Actor;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/**
 * Tenant-scoped reads of exception records. Every statement has {@code r.tenant_id = :tenantId}; actor
 * joins are tenant-scoped too. SQL is built only from constant fragments; inputs are bound.
 * <p>
 * Order: {@code opened_at desc, shipment_ref COLLATE "C", exception_type, detection_key COLLATE "C"}.
 * (tenant, shipment, type, key) is unique and shipment_ref is unique per tenant, so pages never overlap.
 */
@Repository
class ExceptionReadRepository {

	private static final String SELECT = """
			select r.id, r.shipment_id, r.shipment_ref, r.exception_type, r.detection_key, r.status, r.details::text as details,
			       r.opened_at, r.acknowledged_at, r.acknowledged_by_key_id, ack.key_prefix as ack_prefix,
			       r.resolved_at, r.resolved_by_key_id, res.key_prefix as res_prefix, r.resolution_note, r.condition_cleared_at
			  from exception_records r
			  left join api_keys ack on ack.tenant_id = r.tenant_id and ack.id = r.acknowledged_by_key_id
			  left join api_keys res on res.tenant_id = r.tenant_id and res.id = r.resolved_by_key_id
			""";

	private static final String ORDER = " order by r.opened_at desc, r.shipment_ref COLLATE \"C\" asc, r.exception_type asc,"
			+ " r.detection_key COLLATE \"C\" asc";

	private final JdbcClient jdbc;

	ExceptionReadRepository(JdbcClient jdbc) {
		this.jdbc = jdbc;
	}

	Optional<ExceptionView> find(UUID tenantId, UUID id) {
		return jdbc.sql(SELECT + " where r.tenant_id = :tenantId and r.id = :id")
			.param("tenantId", tenantId)
			.param("id", id)
			.query(ExceptionReadRepository::map)
			.optional();
	}

	record Page(List<ExceptionView> content, long totalElements) {
	}

	Page find(UUID tenantId, ExceptionQuery query) {
		StringBuilder where = new StringBuilder(" where r.tenant_id = :tenantId and r.status in (:statuses)");
		Map<String, Object> params = new HashMap<>();
		params.put("tenantId", tenantId);
		params.put("statuses", query.statuses());
		if (query.type() != null) {
			where.append(" and r.exception_type = :type");
			params.put("type", query.type().name());
		}
		if (query.shipmentRef() != null) {
			where.append(" and r.shipment_ref = :ref");
			params.put("ref", query.shipmentRef());
		}
		long total = jdbc.sql("select count(*) from exception_records r" + where).params(params).query(Long.class).single();
		if (total == 0 || query.offset() >= total) {
			return new Page(List.of(), total);
		}
		params.put("limit", query.size());
		params.put("offset", query.offset());
		List<ExceptionView> content = jdbc.sql(SELECT + where + ORDER + " limit :limit offset :offset")
			.params(params)
			.query(ExceptionReadRepository::map)
			.list();
		return new Page(content, total);
	}

	private static ExceptionView map(ResultSet rs, int row) throws SQLException {
		UUID ackBy = rs.getObject("acknowledged_by_key_id", UUID.class);
		UUID resBy = rs.getObject("resolved_by_key_id", UUID.class);
		return new ExceptionView(rs.getObject("id", UUID.class), rs.getObject("shipment_id", UUID.class),
				rs.getString("shipment_ref"), rs.getString("exception_type"), rs.getString("detection_key"), rs.getString("status"),
				rs.getString("details"), instant(rs, "opened_at"), instant(rs, "acknowledged_at"),
				ackBy == null ? null : new Actor(ackBy, rs.getString("ack_prefix")), instant(rs, "resolved_at"),
				resBy == null ? null : new Actor(resBy, rs.getString("res_prefix")), rs.getString("resolution_note"),
				instant(rs, "condition_cleared_at"));
	}

	private static Instant instant(ResultSet rs, String column) throws SQLException {
		OffsetDateTime value = rs.getObject(column, OffsetDateTime.class);
		return value == null ? null : value.toInstant();
	}

}
