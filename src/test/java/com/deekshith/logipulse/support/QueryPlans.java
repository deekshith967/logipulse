package com.deekshith.logipulse.support;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Step 12: checks that an index CAN serve a query's filter and order, independent of table size. Test
 * tables are tiny, so the planner rightly prefers sequential scans and sorts there; with sequential scans,
 * bitmap scans and explicit sorts disabled (SET LOCAL, this transaction only), a plan without a full Sort
 * node exists only if an index provides the order. Incremental sorts (tie-breakers) stay allowed.
 */
public final class QueryPlans {

	/** Node types and index names of a plan, depth first. */
	public record Plan(List<String> nodeTypes, List<String> indexNames, String json) {

		public boolean hasFullSort() {
			return nodeTypes.contains("Sort");
		}

	}

	private QueryPlans() {
	}

	public static Plan explain(JdbcClient jdbc, PlatformTransactionManager transactionManager, String sql, Map<String, Object> params) {
		return new TransactionTemplate(transactionManager).execute(status -> {
			jdbc.sql("set local enable_seqscan = off").update();
			jdbc.sql("set local enable_bitmapscan = off").update();
			jdbc.sql("set local enable_sort = off").update();
			String json = jdbc.sql("explain (format json) " + sql).params(params).query(String.class).single();
			List<String> types = new ArrayList<>();
			List<String> indexes = new ArrayList<>();
			walk(JsonMapper.builder().build().readTree(json).get(0).get("Plan"), types, indexes);
			status.setRollbackOnly();
			return new Plan(types, indexes, json);
		});
	}

	private static void walk(JsonNode node, List<String> types, List<String> indexes) {
		types.add(node.get("Node Type").asString());
		if (node.has("Index Name")) {
			indexes.add(node.get("Index Name").asString());
		}
		if (node.has("Plans")) {
			for (JsonNode child : node.get("Plans")) {
				walk(child, types, indexes);
			}
		}
	}

}
