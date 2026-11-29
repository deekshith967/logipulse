package com.deekshith.logipulse.bootstrap;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.deekshith.logipulse.apikey.ApiKeyService;
import com.deekshith.logipulse.apikey.IssuedApiKey;
import com.deekshith.logipulse.support.PostgresIntegrationTest;
import com.deekshith.logipulse.tenant.TenantService;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.DefaultApplicationArguments;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * The runner bean only exists under the bootstrap profile, so it is built by hand from the shared
 * context's beans instead of starting a second application context.
 */
class TenantBootstrapRunnerTest extends PostgresIntegrationTest {

	@Autowired
	TenantService tenants;

	@Autowired
	ApiKeyService apiKeys;

	@Autowired
	TransactionTemplate tx;

	@Autowired
	JdbcClient jdbc;

	TenantBootstrapRunner runner;

	@BeforeEach
	void runner() {
		runner = new TenantBootstrapRunner(tenants, apiKeys, tx);
	}

	@Test
	void createsTenantWithAWorkingFirstKey() {
		IssuedApiKey issued = runner.bootstrap("Bootstrap Co", "initial");

		assertThat(tenants.get(issued.key().getTenantId()).getName()).isEqualTo("Bootstrap Co");
		assertThat(issued.key().getLabel()).isEqualTo("initial");
		assertThat(apiKeys.authenticate(issued.plaintext())).hasValueSatisfying(
				k -> assertThat(k.getTenantId()).isEqualTo(issued.key().getTenantId()));
	}

	@Test
	void printsPlaintextOnceWithPrefixAndTenant() {
		IssuedApiKey issued = runner.bootstrap("Printed Co", "initial");
		ByteArrayOutputStream buffer = new ByteArrayOutputStream();

		TenantBootstrapRunner.print(issued, new PrintStream(buffer, true, StandardCharsets.UTF_8));

		String out = buffer.toString(StandardCharsets.UTF_8);
		assertThat(out).contains(issued.key().getTenantId().toString()).contains(issued.key().getKeyPrefix());
		assertThat(out.split(java.util.regex.Pattern.quote(issued.plaintext()), -1)).hasSize(2); // exactly once
	}

	@Test
	void failedKeyIssueRollsBackTheTenant() {
		Integer before = jdbc.sql("select count(*) from tenants where name = 'Rollback Co'").query(Integer.class).single();

		assertThatThrownBy(() -> runner.bootstrap("Rollback Co", "x".repeat(101))).isInstanceOf(IllegalArgumentException.class);

		Integer after = jdbc.sql("select count(*) from tenants where name = 'Rollback Co'").query(Integer.class).single();
		assertThat(after).isEqualTo(before);
	}

	@Test
	void tenantNameArgumentIsRequired() {
		assertThatThrownBy(() -> runner.run(new DefaultApplicationArguments())).isInstanceOf(IllegalArgumentException.class)
			.hasMessageContaining("--tenant-name");
		assertThatThrownBy(() -> runner.run(new DefaultApplicationArguments("--tenant-name=a", "--tenant-name=b")))
			.isInstanceOf(IllegalArgumentException.class);
	}

}
