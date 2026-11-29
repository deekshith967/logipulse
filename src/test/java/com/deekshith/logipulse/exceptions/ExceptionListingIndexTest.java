package com.deekshith.logipulse.exceptions;

import static org.assertj.core.api.Assertions.assertThat;

import com.deekshith.logipulse.exceptions.rules.ExceptionType;
import com.deekshith.logipulse.support.PostgresIntegrationTest;
import com.deekshith.logipulse.support.QueryPlans;
import com.deekshith.logipulse.tenant.TenantService;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.PlatformTransactionManager;

/**
 * Step 12 (C5): the exception listing's default (ACTIVE), ALL and single-status queries can be served in
 * their order by an index, for exactly the SQL the repository runs: the partial
 * {@code ix_exception_records_active_opened} for ACTIVE, {@code ix_exception_records_tenant_opened} for ALL.
 */
class ExceptionListingIndexTest extends PostgresIntegrationTest {

	static final List<String> ACTIVE = List.of("OPEN", "ACKNOWLEDGED");

	static final List<String> ALL = List.of("OPEN", "ACKNOWLEDGED", "RESOLVED");

	@Autowired
	ExceptionReadRepository repository;

	@Autowired
	TenantService tenants;

	@Autowired
	JdbcClient jdbc;

	@Autowired
	PlatformTransactionManager transactionManager;

	UUID tenant;

	@BeforeEach
	void tenant() {
		tenant = tenants.create("Exception listing index").getId();
	}

	QueryPlans.Plan plan(ExceptionQuery query) {
		ExceptionReadRepository.ListStatement statement = repository.listStatement(tenant, query);
		return QueryPlans.explain(jdbc, transactionManager, statement.pageSql(), statement.params());
	}

	@Test
	void theDefaultActiveListingUsesThePartialIndex() {
		for (ExceptionQuery q : List.of(new ExceptionQuery(ACTIVE, null, null, 0, 20), new ExceptionQuery(ACTIVE, null, null, 500, 20),
				new ExceptionQuery(ACTIVE, ExceptionType.STALLED, null, 0, 20))) {
			QueryPlans.Plan plan = plan(q);
			assertThat(plan.indexNames()).as("%s", q).contains("ix_exception_records_active_opened");
			assertThat(plan.hasFullSort()).as("%s: %s", q, plan.json()).isFalse();
		}
	}

	@Test
	void allStatusesUseTheTenantOpenedIndex() {
		for (ExceptionQuery q : List.of(new ExceptionQuery(ALL, null, null, 0, 20), new ExceptionQuery(ALL, ExceptionType.LATE, null, 1000, 20))) {
			QueryPlans.Plan plan = plan(q);
			assertThat(plan.indexNames()).as("%s", q).contains("ix_exception_records_tenant_opened");
			assertThat(plan.hasFullSort()).as("%s: %s", q, plan.json()).isFalse();
		}
	}

	@Test
	void singleStatusListingsAreServedByAnIndexToo() {
		for (String status : ALL) {
			QueryPlans.Plan plan = plan(new ExceptionQuery(List.of(status), null, null, 0, 20));
			assertThat(plan.indexNames()).as(status).isNotEmpty();
			assertThat(plan.hasFullSort()).as("%s: %s", status, plan.json()).isFalse();
		}
	}

}
