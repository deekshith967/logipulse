package com.deekshith.logipulse.event;

import com.deekshith.logipulse.event.IngestRequest.InvalidRequestException;
import com.deekshith.logipulse.tenancy.TenantContext;
import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.util.Collections;
import java.util.List;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * {@code POST /v1/events}: idempotent batch ingestion. Requires the {@value #IDEMPOTENCY_KEY} header
 * (1-255 printable ASCII characters, unique per logical request within the tenant).
 * <p>
 * The body is taken as raw bytes and parsed by {@link IngestRequest} / {@link CanonicalJson}, never
 * by the HTTP {@code JsonMapper}, so HTTP serialization settings cannot alter payloads or hashes.
 * Responses: 200 with per-event results (header {@value #REPLAYED}: true when served from the
 * idempotency record), 400 invalid request or key, 409 key reused with a different request,
 * 413 body too large.
 * <p>
 * The body is read straight from the request stream with a hard cap of {@value #MAX_BODY_BYTES} bytes:
 * a declared {@code Content-Length} above the cap is rejected without reading the body, and a body
 * without a usable length (for example chunked) is never buffered beyond the cap plus one byte.
 */
@RestController
class EventController {

	static final String IDEMPOTENCY_KEY = "Idempotency-Key";

	static final String REPLAYED = "Idempotent-Replayed";

	static final int MAX_KEY_LENGTH = 255;

	static final int MAX_BODY_BYTES = 1024 * 1024;

	private final EventIngestionService ingestion;

	EventController(EventIngestionService ingestion) {
		this.ingestion = ingestion;
	}

	@PostMapping(path = "/v1/events", consumes = MediaType.APPLICATION_JSON_VALUE)
	ResponseEntity<String> ingest(HttpServletRequest http) throws IOException {
		String key = idempotencyKey(http);
		if (http.getContentLengthLong() > MAX_BODY_BYTES) {
			return tooLarge(); // declared too large: the body is never read
		}
		byte[] body = readBounded(http);
		if (body.length > MAX_BODY_BYTES) {
			return tooLarge(); // no Content-Length (for example chunked): stopped at the cap
		}
		IngestRequest request = IngestRequest.parse(body);
		EventIngestionService.Outcome outcome = ingestion.ingest(TenantContext.requireTenantId(), key, request);
		return ResponseEntity.status(outcome.status())
			.contentType(MediaType.APPLICATION_JSON)
			.header(REPLAYED, Boolean.toString(outcome.replayed()))
			.body(outcome.body());
	}

	/** At most {@code MAX_BODY_BYTES + 1} bytes, so an oversized body is detected without buffering it. */
	static byte[] readBounded(HttpServletRequest http) throws IOException {
		return http.getInputStream().readNBytes(MAX_BODY_BYTES + 1);
	}

	private static ResponseEntity<String> tooLarge() {
		return ResponseEntity.status(HttpStatus.CONTENT_TOO_LARGE).build();
	}

	private static String idempotencyKey(HttpServletRequest http) {
		List<String> values = Collections.list(http.getHeaders(IDEMPOTENCY_KEY));
		if (values.isEmpty()) {
			throw new InvalidRequestException("The " + IDEMPOTENCY_KEY + " header is required");
		}
		if (values.size() > 1) {
			throw new InvalidRequestException("Exactly one " + IDEMPOTENCY_KEY + " header is allowed");
		}
		String key = values.get(0);
		if (key.isEmpty() || key.length() > MAX_KEY_LENGTH || !key.chars().allMatch(c -> c >= 0x21 && c <= 0x7e)) {
			throw new InvalidRequestException(IDEMPOTENCY_KEY + " must be 1-" + MAX_KEY_LENGTH + " printable ASCII characters without spaces");
		}
		return key;
	}

	@ExceptionHandler(InvalidRequestException.class)
	ProblemDetail invalid(InvalidRequestException e) {
		return ProblemDetail.forStatusAndDetail(HttpStatus.BAD_REQUEST, e.getMessage());
	}

	@ExceptionHandler(IdempotencyConflictException.class)
	ProblemDetail conflict(IdempotencyConflictException e) {
		return ProblemDetail.forStatusAndDetail(HttpStatus.CONFLICT, e.getMessage());
	}

}
