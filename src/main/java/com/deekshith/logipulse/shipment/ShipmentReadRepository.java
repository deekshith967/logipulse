package com.deekshith.logipulse.shipment;

import static com.deekshith.logipulse.common.SqlTime.utc;

import com.deekshith.logipulse.shipment.state.ShipmentState;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/**
 * Read-only, tenant-scoped shipment queries. Every statement has {@code tenant_id = :tenantId} as a
 * mandatory predicate; there is no unscoped lookup. SQL is assembled only from constant fragments;
 * all user input is bound as parameters.
 */
@Repository
public class ShipmentReadRepository {

	private static final String COLUMNS = """
			s.id, s.shipment_ref, s.state, s.state_since, s.expected_delivery_at, s.first_occurred_at,
			s.last_occurred_at, s.event_count, s.ignored_event_count, s.created_at, s.updated_at""";

	private final JdbcClient jdbc;

	ShipmentReadRepository(JdbcClient jdbc) {
		this.jdbc = jdbc;
	}

	public Optional<ShipmentView> findByRef(UUID tenantId, String shipmentRef) {
		return jdbc.sql("select " + COLUMNS + " from shipments s where s.tenant_id = :tenantId and s.shipment_ref = :ref")
			.param("tenantId", tenantId)
			.param("ref", shipmentRef)
			.query(ShipmentReadRepository::map)
			.optional();
	}

	public record Page(List<ShipmentView> content, long totalElements) {
	}

	/** One page plus the total under the same tenant-scoped filter. */
	public Page find(UUID tenantId, ShipmentQuery query) {
		ListStatement statement = listStatement(tenantId, query);
		long total = jdbc.sql(statement.countSql()).params(statement.params()).query(Long.class).single();
		if (total == 0 || query.offset() >= total) {
			return new Page(List.of(), total);
		}
		List<ShipmentView> content = jdbc.sql(statement.pageSql())
			.params(statement.params())
			.query(ShipmentReadRepository::map)
			.list();
		return new Page(content, total);
	}

	/** The listing's count and page statements with their bound parameters (the count ignores limit/offset). */
	record ListStatement(String countSql, String pageSql, Map<String, Object> params) {
	}

	/** Package-private so tests can EXPLAIN exactly the SQL the listing runs (Step 12 index checks). */
	ListStatement listStatement(UUID tenantId, ShipmentQuery query) {
		StringBuilder where = new StringBuilder(" from shipments s where s.tenant_id = :tenantId");
		Map<String, Object> params = new HashMap<>();
		params.put("tenantId", tenantId);
		if (query.state() != null) {
			where.append(" and s.state = :state");
			params.put("state", query.state().name());
		}
		if (query.shipmentRef() != null) {
			where.append(" and s.shipment_ref = :ref");
			params.put("ref", query.shipmentRef());
		}
		range(where, params, "s.created_at", "createdFrom", query.createdFrom(), "createdTo", query.createdTo());
		range(where, params, "s.updated_at", "updatedFrom", query.updatedFrom(), "updatedTo", query.updatedTo());

		String direction = query.descending() ? " desc" : " asc";
		String nulls = query.sortField().nullable ? " nulls last" : "";
		String orderBy = query.sortField() == ShipmentQuery.SortField.shipmentRef
				? " order by s.shipment_ref COLLATE \"C\"" + direction
				: " order by " + query.sortField().column + direction + nulls + ", s.shipment_ref COLLATE \"C\" asc";
		params.put("limit", query.size());
		params.put("offset", query.offset());
		return new ListStatement("select count(*)" + where, "select " + COLUMNS + where + orderBy + " limit :limit offset :offset",
				Map.copyOf(params));
	}

	public record Summary(long total, Map<ShipmentState, Long> byState, long withExpectedDelivery, long withIgnoredEvents) {
	}

	/** Aggregated in PostgreSQL in a single grouped query; every state is present (0 if none). */
	public Summary summarize(UUID tenantId) {
		Map<ShipmentState, Long> byState = new EnumMap<>(ShipmentState.class);
		for (ShipmentState state : ShipmentState.values()) {
			byState.put(state, 0L);
		}
		long[] totals = new long[3];
		jdbc.sql("""
				select state,
				       count(*)                                           as shipments,
				       count(expected_delivery_at)                        as with_eta,
				       count(*) filter (where ignored_event_count > 0)    as with_ignored
				  from shipments
				 where tenant_id = :tenantId
				 group by state
				""")
			.param("tenantId", tenantId)
			.query(rs -> {
				long count = rs.getLong("shipments");
				byState.put(ShipmentState.valueOf(rs.getString("state")), count);
				totals[0] += count;
				totals[1] += rs.getLong("with_eta");
				totals[2] += rs.getLong("with_ignored");
			});
		return new Summary(totals[0], byState, totals[1], totals[2]);
	}

	private static void range(StringBuilder where, Map<String, Object> params, String column, String fromName,
			Instant from, String toName, Instant to) {
		if (from != null) {
			where.append(" and ").append(column).append(" >= :").append(fromName);
			params.put(fromName, utc(from));
		}
		if (to != null) {
			where.append(" and ").append(column).append(" < :").append(toName);
			params.put(toName, utc(to));
		}
	}

	private static ShipmentView map(ResultSet rs, int row) throws SQLException {
		return new ShipmentView(rs.getObject("id", UUID.class), rs.getString("shipment_ref"),
				ShipmentState.valueOf(rs.getString("state")), instant(rs, "state_since"), instant(rs, "expected_delivery_at"),
				instant(rs, "first_occurred_at"), instant(rs, "last_occurred_at"), rs.getInt("event_count"),
				rs.getInt("ignored_event_count"), instant(rs, "created_at"), instant(rs, "updated_at"));
	}

	private static Instant instant(ResultSet rs, String column) throws SQLException {
		OffsetDateTime value = rs.getObject(column, OffsetDateTime.class);
		return value == null ? null : value.toInstant();
	}

}
