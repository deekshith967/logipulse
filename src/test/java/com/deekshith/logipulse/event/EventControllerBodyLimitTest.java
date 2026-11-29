package com.deekshith.logipulse.event;

import static org.assertj.core.api.Assertions.assertThat;

import jakarta.servlet.ReadListener;
import jakarta.servlet.ServletInputStream;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.mock.web.MockHttpServletRequest;

/**
 * The 1 MiB cap is enforced while reading, not after buffering. These cases cannot be expressed through
 * MockMvc, which always derives Content-Length from the content it is given.
 */
class EventControllerBodyLimitTest {

	/** The ingestion service is never reached: every case is rejected before parsing. */
	private final EventController controller = new EventController(null);

	/** An endless body that counts how many bytes were pulled from it. */
	static final class EndlessBody extends ServletInputStream {

		final AtomicLong read = new AtomicLong();

		@Override
		public int read() {
			read.incrementAndGet();
			return ' ';
		}

		@Override
		public boolean isFinished() {
			return false;
		}

		@Override
		public boolean isReady() {
			return true;
		}

		@Override
		public void setReadListener(ReadListener listener) {
			throw new UnsupportedOperationException();
		}

	}

	/** A request whose body is {@code body} and whose declared length is {@code contentLength} (-1: none). */
	static MockHttpServletRequest request(long contentLength, ServletInputStream body) {
		MockHttpServletRequest request = new MockHttpServletRequest("POST", "/v1/events") {

			@Override
			public int getContentLength() {
				return contentLength > Integer.MAX_VALUE ? -1 : (int) contentLength;
			}

			@Override
			public long getContentLengthLong() {
				return contentLength;
			}

			@Override
			public ServletInputStream getInputStream() {
				return body;
			}

		};
		request.setContentType("application/json");
		request.addHeader(EventController.IDEMPOTENCY_KEY, "limit-1");
		return request;
	}

	@Test
	void declaredOversizedBodyIsRejectedWithoutReadingIt() throws Exception {
		EndlessBody body = new EndlessBody();

		var response = controller.ingest(request(10L * 1024 * 1024 * 1024, body));

		assertThat(response.getStatusCode()).isEqualTo(HttpStatus.CONTENT_TOO_LARGE);
		assertThat(body.read).hasValue(0);
	}

	@Test
	void declaredLengthJustOverTheCapIsRejectedWithoutReadingIt() throws Exception {
		EndlessBody body = new EndlessBody();

		var response = controller.ingest(request(EventController.MAX_BODY_BYTES + 1L, body));

		assertThat(response.getStatusCode()).isEqualTo(HttpStatus.CONTENT_TOO_LARGE);
		assertThat(body.read).hasValue(0);
	}

	@Test
	void bodyWithoutContentLengthIsCutOffJustPastTheCap() throws Exception {
		EndlessBody body = new EndlessBody(); // e.g. chunked transfer encoding: no declared length

		var response = controller.ingest(request(-1, body));

		assertThat(response.getStatusCode()).isEqualTo(HttpStatus.CONTENT_TOO_LARGE);
		assertThat(body.read.get()).isEqualTo(EventController.MAX_BODY_BYTES + 1L);
	}

}
