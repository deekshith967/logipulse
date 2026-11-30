package com.deekshith.logipulse.auth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.hamcrest.Matchers.containsString;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.deekshith.logipulse.apikey.ApiKeyFormat;
import com.deekshith.logipulse.apikey.ApiKeyService;
import com.deekshith.logipulse.apikey.IssuedApiKey;
import com.deekshith.logipulse.support.PostgresIntegrationTest;
import com.deekshith.logipulse.tenancy.TenantContext;
import com.deekshith.logipulse.tenant.Tenant;
import com.deekshith.logipulse.tenant.TenantService;
import java.security.SecureRandom;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;

/** HTTP-level authentication through the real servlet filter chain (MockMvc). */
class ApiKeyAuthenticationTest extends PostgresIntegrationTest {

	static final String HEADER = ApiKeyAuthenticationFilter.HEADER;

	@Autowired
	MockMvc mvc;

	@Autowired
	TenantService tenants;

	@Autowired
	ApiKeyService apiKeys;

	Tenant tenant;

	IssuedApiKey key;

	@BeforeEach
	void freshTenantAndKey() {
		tenant = tenants.create("Auth Tenant");
		key = apiKeys.issue(tenant.getId(), "auth test");
	}

	@AfterEach
	void contextNeverLeaksOutOfARequest() {
		// MockMvc runs the filter chain on this thread, so a leak would be visible here.
		assertThat(TenantContext.current()).isEmpty();
	}

	@Test
	void validKeyResolvesTheTenant() throws Exception {
		mvc.perform(get("/v1/tenant").header(HEADER, key.plaintext()))
			.andExpect(status().isOk())
			.andExpect(jsonPath("$.id").value(tenant.getId().toString()))
			.andExpect(jsonPath("$.name").value("Auth Tenant"))
			.andExpect(jsonPath("$.createdAt").value("2026-01-01T00:00:00Z"));
	}

	@Test
	void tenantContextHoldsTheAuthenticatedTenantAndKeyDuringTheRequest() throws Exception {
		mvc.perform(get("/v1/_probe/context").header(HEADER, key.plaintext()))
			.andExpect(status().isOk())
			.andExpect(jsonPath("$.tenantId").value(tenant.getId().toString()))
			.andExpect(jsonPath("$.apiKeyId").value(key.key().getId().toString()))
			.andExpect(jsonPath("$.keyPrefix").value(key.key().getKeyPrefix()));
	}

	@Test
	void tenantContextIsClearedEvenWhenTheRequestThrows() {
		assertThatThrownBy(() -> mvc.perform(get("/v1/_probe/fail").header(HEADER, key.plaintext())))
			.hasRootCauseInstanceOf(IllegalStateException.class)
			.hasRootCauseMessage("probe failure inside an authenticated request");
		assertThat(TenantContext.current()).isEmpty();
	}

	@Test
	void missingKeyIsRejected() throws Exception {
		expectUnauthorized(mvc.perform(get("/v1/tenant")));
	}

	@Test
	void malformedKeysAreRejected() throws Exception {
		expectUnauthorized(mvc.perform(get("/v1/tenant").header(HEADER, "")));
		expectUnauthorized(mvc.perform(get("/v1/tenant").header(HEADER, "not-a-key")));
		expectUnauthorized(mvc.perform(get("/v1/tenant").header(HEADER, "Bearer " + key.plaintext())));
		expectUnauthorized(mvc.perform(get("/v1/tenant").header(HEADER, key.key().getKeyPrefix())));
	}

	@Test
	void unknownKeyIsRejected() throws Exception {
		String neverIssued = ApiKeyFormat.generate(new SecureRandom()).plaintext();
		expectUnauthorized(mvc.perform(get("/v1/tenant").header(HEADER, neverIssued)));
	}

	@Test
	void revokedKeyIsRejected() throws Exception {
		mvc.perform(get("/v1/tenant").header(HEADER, key.plaintext())).andExpect(status().isOk());
		apiKeys.issue(tenant.getId(), "spare"); // the last active key cannot be revoked

		apiKeys.revoke(tenant.getId(), key.key().getId());

		expectUnauthorized(mvc.perform(get("/v1/tenant").header(HEADER, key.plaintext())));
	}

	@Test
	void duplicatedHeaderIsRejectedEvenIfOneValueIsValid() throws Exception {
		expectUnauthorized(mvc.perform(get("/v1/tenant").header(HEADER, key.plaintext(), "lp_00000000_x")));
		expectUnauthorized(mvc.perform(get("/v1/tenant").header(HEADER, key.plaintext(), key.plaintext())));
	}

	@Test
	void everyProtectedEndpointRequiresAKey() throws Exception {
		expectUnauthorized(mvc.perform(get("/v1/api-keys")));
		expectUnauthorized(mvc.perform(get("/v1/api-keys/" + key.key().getId())));
		expectUnauthorized(mvc.perform(get("/v1/does-not-exist")));
		expectUnauthorized(mvc.perform(get("/v1/_probe/context")));
	}

	@Test
	void unprotectedPathsDoNotRequireAKey() throws Exception {
		mvc.perform(get("/actuator/health")).andExpect(status().isOk()).andExpect(jsonPath("$.status").value("UP"));
	}

	@Test
	void validKeyOnUnknownProtectedPathIsNotFoundNotUnauthorized() throws Exception {
		mvc.perform(get("/v1/does-not-exist").header(HEADER, key.plaintext())).andExpect(status().isNotFound());
	}

	@Test
	void rejectionNeverEchoesThePresentedKey() throws Exception {
		String neverIssued = ApiKeyFormat.generate(new SecureRandom()).plaintext();
		String body = mvc.perform(get("/v1/tenant").header(HEADER, neverIssued))
			.andExpect(status().isUnauthorized())
			.andReturn()
			.getResponse()
			.getContentAsString();
		assertThat(body).doesNotContain(neverIssued).doesNotContain(neverIssued.substring(0, 11));
	}

	private static void expectUnauthorized(ResultActions result) throws Exception {
		result.andExpect(status().isUnauthorized())
			.andExpect(header().string("WWW-Authenticate", "ApiKey header=\"X-API-Key\""))
			.andExpect(header().string("Cache-Control", "no-store"))
			.andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
			.andExpect(jsonPath("$.status").value(401))
			.andExpect(jsonPath("$.title").value("Unauthorized"))
			.andExpect(jsonPath("$.detail", containsString("X-API-Key")));
	}

}
