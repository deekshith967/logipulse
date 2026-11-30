package com.deekshith.logipulse.apikey;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.hasItem;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.deekshith.logipulse.auth.ApiKeyAuthenticationFilter;
import com.deekshith.logipulse.support.PostgresIntegrationTest;
import com.deekshith.logipulse.tenant.TenantService;
import com.jayway.jsonpath.JsonPath;
import java.time.Duration;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.web.servlet.MockMvc;

/**
 * Tenant A and tenant B each hold a key. Everything A does over HTTP must be confined to A's data,
 * whatever ids or tenant hints A puts in the request.
 */
class TenantIsolationTest extends PostgresIntegrationTest {

	static final String HEADER = ApiKeyAuthenticationFilter.HEADER;

	@Autowired
	MockMvc mvc;

	@Autowired
	TenantService tenants;

	@Autowired
	ApiKeyService apiKeys;

	@Autowired
	JdbcClient jdbc;

	UUID tenantA;

	UUID tenantB;

	IssuedApiKey keyA;

	IssuedApiKey keyB;

	@BeforeEach
	void twoTenants() {
		tenantA = tenants.create("Tenant A").getId();
		tenantB = tenants.create("Tenant B").getId();
		keyA = apiKeys.issue(tenantA, "a");
		keyB = apiKeys.issue(tenantB, "b");
	}

	@Test
	void eachKeySeesOnlyItsOwnTenant() throws Exception {
		mvc.perform(get("/v1/tenant").header(HEADER, keyA.plaintext())).andExpect(jsonPath("$.id").value(tenantA.toString()));
		mvc.perform(get("/v1/tenant").header(HEADER, keyB.plaintext())).andExpect(jsonPath("$.id").value(tenantB.toString()));
	}

	@Test
	void clientSuppliedTenantHintsAreIgnored() throws Exception {
		mvc.perform(get("/v1/tenant").header(HEADER, keyA.plaintext())
			.header("X-Tenant-Id", tenantB.toString())
			.queryParam("tenantId", tenantB.toString())
			.queryParam("tenant_id", tenantB.toString()))
			.andExpect(status().isOk())
			.andExpect(jsonPath("$.id").value(tenantA.toString()));

		mvc.perform(get("/v1/api-keys").header(HEADER, keyA.plaintext()).queryParam("tenantId", tenantB.toString()))
			.andExpect(jsonPath("$[*].id", not(hasItem(keyB.key().getId().toString()))));
	}

	@Test
	void listingShowsOnlyOwnKeysWithoutSecrets() throws Exception {
		String body = mvc.perform(get("/v1/api-keys").header(HEADER, keyA.plaintext()))
			.andExpect(status().isOk())
			.andExpect(jsonPath("$", hasSize(1)))
			.andExpect(jsonPath("$[0].id").value(keyA.key().getId().toString()))
			.andExpect(jsonPath("$[0].keyPrefix").value(keyA.key().getKeyPrefix()))
			.andExpect(jsonPath("$[0].active").value(true))
			.andExpect(jsonPath("$[0].apiKey").doesNotExist())
			.andReturn()
			.getResponse()
			.getContentAsString();
		assertThat(body).doesNotContain(keyA.plaintext().substring(12)).doesNotContain(keyB.key().getKeyPrefix());
	}

	@Test
	void cannotReadAnotherTenantsKeyAndCannotTellItExists() throws Exception {
		String bId = keyB.key().getId().toString();
		String randomId = UUID.randomUUID().toString();
		String otherTenants = mvc.perform(get("/v1/api-keys/" + bId).header(HEADER, keyA.plaintext()))
			.andExpect(status().isNotFound())
			.andReturn().getResponse().getContentAsString();
		String nonexistent = mvc.perform(get("/v1/api-keys/" + randomId).header(HEADER, keyA.plaintext()))
			.andExpect(status().isNotFound())
			.andReturn().getResponse().getContentAsString();

		// Identical apart from "instance", which only echoes the path the caller requested.
		assertThat(otherTenants.replace(bId, "{id}")).isEqualTo(nonexistent.replace(randomId, "{id}"));
		assertThat(otherTenants).doesNotContain(tenantB.toString()).doesNotContain(keyB.key().getKeyPrefix());
	}

	@Test
	void cannotRevokeAnotherTenantsKey() throws Exception {
		mvc.perform(delete("/v1/api-keys/" + keyB.key().getId()).header(HEADER, keyA.plaintext()))
			.andExpect(status().isNotFound());

		assertThat(apiKeys.get(tenantB, keyB.key().getId()).isActive()).isTrue();
		mvc.perform(get("/v1/tenant").header(HEADER, keyB.plaintext())).andExpect(status().isOk());
	}

	@Test
	void issuedKeyBelongsToTheCallerAndIsShownOnlyOnce() throws Exception {
		clock.advance(Duration.ofMinutes(1));
		String created = mvc.perform(post("/v1/api-keys").header(HEADER, keyA.plaintext())
			.contentType(MediaType.APPLICATION_JSON)
			.content("{\"label\":\"rotation\",\"tenantId\":\"" + tenantB + "\"}"))
			.andExpect(status().isCreated())
			.andExpect(header().string("Cache-Control", "no-store"))
			.andExpect(header().exists("Location"))
			.andExpect(jsonPath("$.label").value("rotation"))
			.andExpect(jsonPath("$.createdAt").value("2026-01-01T00:01:00Z"))
			.andReturn().getResponse().getContentAsString();
		String newKey = JsonPath.read(created, "$.apiKey");
		String newId = JsonPath.read(created, "$.id");

		// It authenticates as A (the body's tenantId was ignored) ...
		mvc.perform(get("/v1/tenant").header(HEADER, newKey)).andExpect(jsonPath("$.id").value(tenantA.toString()));
		UUID ownerInDb = jdbc.sql("select tenant_id from api_keys where id = :id").param("id", UUID.fromString(newId)).query(UUID.class).single();
		assertThat(ownerInDb).isEqualTo(tenantA);
		// ... and is never shown again.
		mvc.perform(get("/v1/api-keys/" + newId).header(HEADER, keyA.plaintext()))
			.andExpect(status().isOk())
			.andExpect(jsonPath("$.apiKey").doesNotExist());
		assertThat(mvc.perform(get("/v1/api-keys").header(HEADER, keyA.plaintext())).andReturn().getResponse().getContentAsString())
			.doesNotContain(newKey);
	}

	@Test
	void ownKeyCanBeRevokedAndThenStopsWorking() throws Exception {
		IssuedApiKey second = apiKeys.issue(tenantA, "second");

		mvc.perform(delete("/v1/api-keys/" + second.key().getId()).header(HEADER, keyA.plaintext()))
			.andExpect(status().isNoContent());
		mvc.perform(delete("/v1/api-keys/" + second.key().getId()).header(HEADER, keyA.plaintext()))
			.andExpect(status().isNoContent()); // idempotent

		mvc.perform(get("/v1/tenant").header(HEADER, second.plaintext())).andExpect(status().isUnauthorized());
		mvc.perform(get("/v1/tenant").header(HEADER, keyA.plaintext())).andExpect(status().isOk());
		mvc.perform(get("/v1/api-keys/" + second.key().getId()).header(HEADER, keyA.plaintext()))
			.andExpect(jsonPath("$.active").value(false))
			.andExpect(jsonPath("$.revokedAt").value("2026-01-01T00:00:00Z"));
	}

	@Test
	void lastActiveKeyCannotBeRevokedAndKeepsWorking() throws Exception {
		mvc.perform(delete("/v1/api-keys/" + keyA.key().getId()).header(HEADER, keyA.plaintext()))
			.andExpect(status().isConflict())
			.andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
			.andExpect(jsonPath("$.status").value(409))
			.andExpect(jsonPath("$.detail")
				.value("This is the tenant's last active API key. Create another key before revoking it."))
			.andExpect(jsonPath("$.instance").value("/v1/api-keys/" + keyA.key().getId()));

		mvc.perform(get("/v1/tenant").header(HEADER, keyA.plaintext())).andExpect(status().isOk());
		mvc.perform(get("/v1/api-keys/" + keyA.key().getId()).header(HEADER, keyA.plaintext()))
			.andExpect(jsonPath("$.active").value(true))
			.andExpect(jsonPath("$.revokedAt").doesNotExist());
	}

	@Test
	void callingKeyCanRevokeItselfWhileAnotherKeyIsActive() throws Exception {
		IssuedApiKey second = apiKeys.issue(tenantA, "second");

		mvc.perform(delete("/v1/api-keys/" + keyA.key().getId()).header(HEADER, keyA.plaintext()))
			.andExpect(status().isNoContent());

		mvc.perform(get("/v1/tenant").header(HEADER, keyA.plaintext())).andExpect(status().isUnauthorized());
		mvc.perform(get("/v1/tenant").header(HEADER, second.plaintext())).andExpect(status().isOk());
		// The remaining key is now the last one.
		mvc.perform(delete("/v1/api-keys/" + second.key().getId()).header(HEADER, second.plaintext()))
			.andExpect(status().isConflict());
	}

	@Test
	void revokingWithoutAKeyIsUnauthorizedAndChangesNothing() throws Exception {
		apiKeys.issue(tenantA, "second");

		mvc.perform(delete("/v1/api-keys/" + keyA.key().getId())).andExpect(status().isUnauthorized());

		assertThat(apiKeys.get(tenantA, keyA.key().getId()).isActive()).isTrue();
	}

	@Test
	void unknownKeyIsNotFoundEvenForALoneKey() throws Exception {
		mvc.perform(delete("/v1/api-keys/" + UUID.randomUUID()).header(HEADER, keyA.plaintext()))
			.andExpect(status().isNotFound())
			.andExpect(jsonPath("$.detail").value("API key not found."));
	}

	@Test
	void invalidRequestsAreRejectedAsProblemDetails() throws Exception {
		mvc.perform(post("/v1/api-keys").header(HEADER, keyA.plaintext()).contentType(MediaType.APPLICATION_JSON).content("{\"label\":\"  \"}"))
			.andExpect(status().isBadRequest());
		mvc.perform(post("/v1/api-keys").header(HEADER, keyA.plaintext()).contentType(MediaType.APPLICATION_JSON).content("{\"label\":\"" + "x".repeat(101) + "\"}"))
			.andExpect(status().isBadRequest());
		mvc.perform(get("/v1/api-keys/not-a-uuid").header(HEADER, keyA.plaintext()))
			.andExpect(status().isBadRequest());
		assertThat(apiKeys.list(tenantA)).hasSize(1);
	}

}
