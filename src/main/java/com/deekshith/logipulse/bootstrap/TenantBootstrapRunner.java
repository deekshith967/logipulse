package com.deekshith.logipulse.bootstrap;

import com.deekshith.logipulse.apikey.ApiKeyService;
import com.deekshith.logipulse.apikey.IssuedApiKey;
import com.deekshith.logipulse.tenant.Tenant;
import com.deekshith.logipulse.tenant.TenantService;
import java.io.PrintStream;
import java.util.List;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * One-shot operator command that creates a tenant with its first API key. Active only with the
 * {@code bootstrap} profile, which also disables the web server (application-bootstrap.properties),
 * so the process exits once this runner finishes.
 *
 * <pre>
 * .\mvnw.cmd spring-boot:run "-Dspring-boot.run.profiles=bootstrap" "-Dspring-boot.run.arguments=--tenant-name=Acme --key-label=initial"
 * </pre>
 *
 * The plaintext key is written once to standard output for the operator to copy. It is never sent
 * to the application log. Tenant and key are created in one transaction.
 */
@Component
@Profile("bootstrap")
class TenantBootstrapRunner implements ApplicationRunner {

	static final String TENANT_NAME = "tenant-name";

	static final String KEY_LABEL = "key-label";

	private final TenantService tenants;

	private final ApiKeyService apiKeys;

	private final TransactionTemplate tx;

	TenantBootstrapRunner(TenantService tenants, ApiKeyService apiKeys, TransactionTemplate tx) {
		this.tenants = tenants;
		this.apiKeys = apiKeys;
		this.tx = tx;
	}

	@Override
	public void run(ApplicationArguments args) {
		String name = requiredSingle(args, TENANT_NAME);
		List<String> labels = args.getOptionValues(KEY_LABEL);
		String label = labels == null || labels.isEmpty() ? "bootstrap" : labels.get(0);
		print(bootstrap(name, label), System.out);
	}

	IssuedApiKey bootstrap(String tenantName, String keyLabel) {
		return tx.execute(status -> {
			Tenant tenant = tenants.create(tenantName);
			return apiKeys.issue(tenant.getId(), keyLabel);
		});
	}

	static void print(IssuedApiKey issued, PrintStream out) {
		out.println();
		out.println("Tenant created: " + issued.key().getTenantId());
		out.println("API key " + issued.key().getKeyPrefix() + " (label: " + issued.key().getLabel() + ")");
		out.println("  " + issued.plaintext());
		out.println("Store this key now. It is shown only once and cannot be recovered.");
		out.println();
	}

	private static String requiredSingle(ApplicationArguments args, String option) {
		List<String> values = args.getOptionValues(option);
		if (values == null || values.size() != 1 || values.get(0).isBlank()) {
			throw new IllegalArgumentException("Exactly one --" + option + "=<value> is required");
		}
		return values.get(0);
	}

}
