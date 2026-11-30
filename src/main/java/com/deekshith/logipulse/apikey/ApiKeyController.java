package com.deekshith.logipulse.apikey;

import com.deekshith.logipulse.tenancy.TenantContext;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import java.net.URI;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * Self-service key management for the authenticated tenant: list, inspect, issue (rotation) and
 * revoke. The tenant always comes from {@link TenantContext}; ids of other tenants' keys behave
 * exactly like ids that do not exist (404).
 */
@RestController
@RequestMapping("/v1/api-keys")
class ApiKeyController {

	private final ApiKeyService apiKeys;

	ApiKeyController(ApiKeyService apiKeys) {
		this.apiKeys = apiKeys;
	}

	@GetMapping
	List<ApiKeyResponse> list() {
		return apiKeys.list(TenantContext.requireTenantId()).stream().map(ApiKeyResponse::of).toList();
	}

	@GetMapping("/{id}")
	ApiKeyResponse get(@PathVariable UUID id) {
		return ApiKeyResponse.of(apiKeys.get(TenantContext.requireTenantId(), id));
	}

	/** The only response that ever contains a plaintext key; it is not cacheable. */
	@PostMapping
	ResponseEntity<CreatedApiKeyResponse> create(@Valid @RequestBody CreateApiKeyRequest request) {
		IssuedApiKey issued = apiKeys.issue(TenantContext.requireTenantId(), request.label());
		ApiKey key = issued.key();
		return ResponseEntity.created(URI.create("/v1/api-keys/" + key.getId()))
			.cacheControl(CacheControl.noStore())
			.body(new CreatedApiKeyResponse(key.getId(), key.getKeyPrefix(), key.getLabel(), key.getCreatedAt(),
					issued.plaintext()));
	}

	/**
	 * Revokes (never deletes) the key: 204, also when it was already revoked (idempotent). A tenant may revoke the key
	 * it is calling with, but never its last active key (409), even under concurrent requests.
	 */
	@DeleteMapping("/{id}")
	ResponseEntity<Void> revoke(@PathVariable UUID id) {
		apiKeys.revoke(TenantContext.requireTenantId(), id);
		return ResponseEntity.noContent().build();
	}

	@ExceptionHandler(ApiKeyNotFoundException.class)
	ProblemDetail notFound() {
		return ProblemDetail.forStatusAndDetail(HttpStatus.NOT_FOUND, "API key not found.");
	}

	@ExceptionHandler(LastActiveApiKeyException.class)
	ProblemDetail lastActiveKey() {
		return ProblemDetail.forStatusAndDetail(HttpStatus.CONFLICT,
				"This is the tenant's last active API key. Create another key before revoking it.");
	}

	record CreateApiKeyRequest(@NotBlank @Size(max = ApiKey.MAX_LABEL_LENGTH) String label) {
	}

	record ApiKeyResponse(UUID id, String keyPrefix, String label, Instant createdAt, Instant revokedAt,
			boolean active) {

		static ApiKeyResponse of(ApiKey key) {
			return new ApiKeyResponse(key.getId(), key.getKeyPrefix(), key.getLabel(), key.getCreatedAt(),
					key.getRevokedAt(), key.isActive());
		}

	}

	record CreatedApiKeyResponse(UUID id, String keyPrefix, String label, Instant createdAt, String apiKey) {

		@Override
		public String toString() {
			return "CreatedApiKeyResponse[id=" + id + ", keyPrefix=" + keyPrefix + ", apiKey=<redacted>]";
		}

	}

}
