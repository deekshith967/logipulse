package com.deekshith.logipulse.support.jsonb;

import static org.assertj.core.api.Assertions.assertThat;

import com.deekshith.logipulse.persistence.Jackson3JsonFormatMapper;
import com.deekshith.logipulse.support.PostgresIntegrationTest;
import com.deekshith.logipulse.support.jsonb.ProbeDocument.Location;
import jakarta.persistence.EntityManager;
import jakarta.persistence.EntityManagerFactory;
import jakarta.persistence.PersistenceContext;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.hibernate.engine.spi.SessionFactoryImplementor;
import org.hibernate.type.format.FormatMapper;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.annotation.Transactional;

/**
 * Verifies Hibernate {@code @JdbcTypeCode(SqlTypes.JSON)} against real PostgreSQL jsonb.
 * <p>
 * Each test writes through Hibernate, flushes, clears the persistence context (so reads hit the
 * database, not the first-level cache), then checks both the entity read-back and the raw column
 * through SQL. Runs in a rolled-back transaction; JdbcClient shares its connection.
 */
@Transactional
class JsonbMappingTest extends PostgresIntegrationTest {

	private static final BigDecimal BIG_AMOUNT = new BigDecimal("12345678901234567890.123456789");

	private static final Instant OCCURRED_AT = Instant.parse("2026-11-22T10:15:30.123456789Z");

	@PersistenceContext
	EntityManager em;

	@Autowired
	EntityManagerFactory emf;

	@Autowired
	JdbcClient jdbc;

	@Test
	void hibernateUsesJackson3FormatMapper() {
		FormatMapper mapper = emf.unwrap(SessionFactoryImplementor.class).getSessionFactoryOptions().getJsonFormatMapper();
		// Without our customizer Hibernate silently picks its Jackson 2 mapper via Flyway's databind.
		assertThat(mapper).isInstanceOf(Jackson3JsonFormatMapper.class);
	}

	@Test
	void instantIsStoredAsIso8601StringWithNanos() {
		// Jackson 3 supports java.time natively and writes ISO-8601 by default; this is behavioural
		// proof that the Jackson 3 mapper (not Hibernate's Jackson 2 one) performed the write.
		UUID id = persistAndClear(new JsonbProbe(UUID.randomUUID(), sampleDocument(), null));

		Map<String, Object> row = jdbc
			.sql("select jsonb_typeof(doc -> 'occurredAt') as kind, doc ->> 'occurredAt' as value from jsonb_probe where id = :id")
			.param("id", id)
			.query()
			.singleRow();
		assertThat(row).containsEntry("kind", "string").containsEntry("value", OCCURRED_AT.toString());
		assertThat(em.find(JsonbProbe.class, id).getDoc().occurredAt()).isEqualTo(OCCURRED_AT);
	}

	@Test
	void typedDocumentRoundTripsExactly() {
		ProbeDocument doc = sampleDocument();
		UUID id = persistAndClear(new JsonbProbe(UUID.randomUUID(), doc, null));

		JsonbProbe loaded = em.find(JsonbProbe.class, id);

		assertThat(loaded.getDoc()).isEqualTo(doc);
		assertThat(loaded.getDoc().amount()).isEqualByComparingTo(BIG_AMOUNT);
		assertThat(loaded.getDoc().amount().scale()).isEqualTo(9);
		assertThat(loaded.getDoc().bigCount()).isEqualTo(Long.MAX_VALUE);
		assertThat(loaded.getDoc().ratio()).isEqualTo(0.1);
		assertThat(loaded.getDoc().missing()).isNull();
		assertThat(loaded.getDoc().optionalCount()).isNull();
		assertThat(loaded.getDoc().stops()).extracting(Location::code).containsExactly("BLR", "HYD", "MAA");
	}

	@Test
	void untypedMapRoundTripsNestedArraysNullsAndNumbers() {
		Map<String, Object> attrs = sampleAttributes();
		UUID id = persistAndClear(new JsonbProbe(UUID.randomUUID(), null, attrs));

		Map<String, Object> loaded = em.find(JsonbProbe.class, id).getAttributes();

		assertThat(loaded).containsKey("nothing");
		assertThat(loaded.get("nothing")).isNull();
		assertThat(loaded.get("small")).isEqualTo(42);
		assertThat(loaded.get("large")).isEqualTo(3_000_000_000L);
		assertThat(loaded.get("negative")).isEqualTo(-7);
		assertThat(loaded.get("fraction")).isEqualTo(19.99);
		assertThat(loaded.get("flag")).isEqualTo(true);
		assertThat(loaded.get("mixed")).isEqualTo(Arrays.asList(1, "two", null, 3.5, false));
		assertThat(loaded.get("nested")).isEqualTo(Map.of("level", 2, "deeper", Map.of("items", List.of("a", "b"))));
		assertThat(loaded.get("emptyObject")).isEqualTo(Map.of());
		assertThat(loaded.get("emptyArray")).isEqualTo(List.of());
		assertThat(loaded).isEqualTo(attrs);
	}

	@Test
	void columnsAreDeclaredJsonb() {
		List<String> types = jdbc
			.sql("select data_type from information_schema.columns where table_name = 'jsonb_probe' and column_name in ('doc', 'attributes')")
			.query(String.class)
			.list();
		assertThat(types).containsOnly("jsonb").hasSize(2);
	}

	@Test
	void valuesAreStoredAsStructuredJsonbNotText() {
		UUID id = persistAndClear(new JsonbProbe(UUID.randomUUID(), sampleDocument(), sampleAttributes()));

		Map<String, Object> row = jdbc.sql("""
				select pg_typeof(doc)::text                  as col_type,
				       jsonb_typeof(doc)                     as root,
				       jsonb_typeof(doc -> 'location')       as location,
				       jsonb_typeof(doc -> 'tags')           as tags,
				       jsonb_typeof(doc -> 'missing')        as missing,
				       jsonb_typeof(doc -> 'amount')         as amount,
				       doc #>> '{stops,1,code}'              as second_stop,
				       jsonb_array_length(doc -> 'stops')    as stop_count,
				       jsonb_typeof(attributes -> 'nothing') as attr_null,
				       jsonb_typeof(attributes -> 'mixed')   as attr_mixed
				from jsonb_probe where id = :id
				""").param("id", id).query().singleRow();

		assertThat(row).containsEntry("col_type", "jsonb")
			.containsEntry("root", "object") // a double-encoded value would be "string"
			.containsEntry("location", "object")
			.containsEntry("tags", "array")
			.containsEntry("missing", "null")
			.containsEntry("amount", "number")
			.containsEntry("second_stop", "HYD")
			.containsEntry("stop_count", 3)
			.containsEntry("attr_null", "null")
			.containsEntry("attr_mixed", "array");
	}

	@Test
	void numbersAreStoredAsExactJsonbNumerics() {
		UUID id = persistAndClear(new JsonbProbe(UUID.randomUUID(), sampleDocument(), sampleAttributes()));

		Map<String, Object> row = jdbc.sql("""
				select (doc ->> 'amount')::numeric   as amount,
				       (doc ->> 'bigCount')::numeric as big_count,
				       (attributes ->> 'large')::bigint as large
				from jsonb_probe where id = :id
				""").param("id", id).query().singleRow();

		assertThat((BigDecimal) row.get("amount")).isEqualByComparingTo(BIG_AMOUNT);
		assertThat((BigDecimal) row.get("big_count")).isEqualByComparingTo(BigDecimal.valueOf(Long.MAX_VALUE));
		assertThat(row.get("large")).isEqualTo(3_000_000_000L);
	}

	@Test
	void jsonbOperatorsAndContainmentWork() {
		UUID id = persistAndClear(new JsonbProbe(UUID.randomUUID(), sampleDocument(), sampleAttributes()));

		Integer matches = jdbc.sql("""
				select count(*) from jsonb_probe
				where id = :id
				  and doc @> '{"location": {"code": "BLR"}, "tags": ["express"]}'::jsonb
				  and 'nothing' in (select jsonb_object_keys(attributes)) -- "?" would clash with JDBC placeholders
				""").param("id", id).query(Integer.class).single();
		assertThat(matches).isEqualTo(1);

		Integer misses = jdbc.sql("select count(*) from jsonb_probe where id = :id and doc @> '{\"location\": {\"code\": \"DEL\"}}'::jsonb")
			.param("id", id)
			.query(Integer.class)
			.single();
		assertThat(misses).isZero();
	}

	@Test
	void nullJavaValueIsSqlNullNotJsonNull() {
		UUID id = persistAndClear(new JsonbProbe(UUID.randomUUID(), null, null));

		Map<String, Object> row = jdbc.sql("select doc is null as doc_null, attributes is null as attr_null from jsonb_probe where id = :id")
			.param("id", id)
			.query()
			.singleRow();
		assertThat(row).containsEntry("doc_null", true).containsEntry("attr_null", true);
		assertThat(em.find(JsonbProbe.class, id).getDoc()).isNull();
	}

	@Test
	void updatedJsonIsWrittenOnFlush() {
		UUID id = persistAndClear(new JsonbProbe(UUID.randomUUID(), null, Map.of("status", "CREATED")));

		em.find(JsonbProbe.class, id).replaceAttributes(Map.of("status", "IN_TRANSIT", "hops", 2));
		em.flush();
		em.clear();

		String status = jdbc.sql("select attributes ->> 'status' from jsonb_probe where id = :id").param("id", id).query(String.class).single();
		assertThat(status).isEqualTo("IN_TRANSIT");
		assertThat(em.find(JsonbProbe.class, id).getAttributes()).containsEntry("hops", 2);
	}

	private UUID persistAndClear(JsonbProbe probe) {
		em.persist(probe);
		em.flush();
		em.clear();
		return probe.getId();
	}

	private static ProbeDocument sampleDocument() {
		return new ProbeDocument("Unicode ✓ “quotes” \\ and \"escapes\"", new Location("BLR", 12.9716, 77.5946),
				List.of("express", "fragile"),
				List.of(new Location("BLR", 12.9716, 77.5946), new Location("HYD", 17.385, 78.4867),
						new Location("MAA", 13.0827, 80.2707)),
				null, BIG_AMOUNT, Long.MAX_VALUE, 0.1, null, OCCURRED_AT);
	}

	private static Map<String, Object> sampleAttributes() {
		Map<String, Object> m = new LinkedHashMap<>();
		m.put("nothing", null);
		m.put("small", 42);
		m.put("large", 3_000_000_000L);
		m.put("negative", -7);
		m.put("fraction", 19.99);
		m.put("flag", true);
		m.put("mixed", Arrays.asList(1, "two", null, 3.5, false));
		m.put("nested", Map.of("level", 2, "deeper", Map.of("items", List.of("a", "b"))));
		m.put("emptyObject", new HashMap<>());
		m.put("emptyArray", List.of());
		return m;
	}

}
