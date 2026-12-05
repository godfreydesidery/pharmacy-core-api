package tz.co.pharmacy.delivery.edge;

import static org.assertj.core.api.Assertions.assertThat;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import java.io.IOException;
import java.sql.SQLException;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.MediaType;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.web.HttpMediaTypeNotAcceptableException;
import org.springframework.web.context.request.async.AsyncRequestNotUsableException;
import org.springframework.web.multipart.MultipartException;
import org.springframework.web.multipart.support.MissingServletRequestPartException;

/** api #90: a client that goes away is not an error; a real failure still is. */
class ProblemAdviceTest {

  private final ProblemAdvice advice = new ProblemAdvice();
  private final Logger logger = (Logger) LoggerFactory.getLogger(ProblemAdvice.class);
  private final ListAppender<ILoggingEvent> logged = new ListAppender<>();

  @BeforeEach
  void listen() {
    logged.start();
    logger.addAppender(logged);
  }

  @AfterEach
  void stop() {
    logger.detachAppender(logged);
  }

  private long errors() {
    return logged.list.stream().filter(e -> e.getLevel() == Level.ERROR).count();
  }

  @Test
  @DisplayName("api #90: a closed stream or a broken pipe writes nothing and logs no ERROR")
  void clientGoneIsQuiet() {
    assertThat(
            advice.unexpected(
                new AsyncRequestNotUsableException(
                    "Servlet container error notification for disconnected client")))
        .isNull();
    assertThat(advice.clientGone(new AsyncRequestNotUsableException("disconnected"))).isNull();
    assertThat(
            advice.unexpected(
                new IllegalStateException("write failed", new IOException("Broken pipe"))))
        .isNull();
    assertThat(
            advice.unexpected(
                new IOException(
                    "An established connection was aborted by the software in your host machine")))
        .isNull();
    assertThat(errors()).isZero();
  }

  @Test
  @DisplayName("api #90: a real failure is still a 500 logged at ERROR")
  void realFailureIsAnError() {
    ResponseEntity<ProblemDetail> answer = advice.unexpected(new IllegalStateException("boom"));
    assertThat(answer).isNotNull();
    assertThat(answer.getStatusCode().value()).isEqualTo(500);
    assertThat(errors()).isEqualTo(1);
  }

  private static String reason(ResponseEntity<ProblemDetail> answer) {
    return String.valueOf(answer.getBody().getProperties().get("reason"));
  }

  @Test
  @DisplayName("QA-API-3: a JSON body sent to a file route is 415; a broken multipart is 400")
  void notMultipart() {
    MockHttpServletRequest json = new MockHttpServletRequest("POST", "/api/v1/products/import");
    json.setContentType("application/json");
    ResponseEntity<ProblemDetail> answer =
        advice.notMultipart(
            new MultipartException("Current request is not a multipart request"), json);
    assertThat(answer.getStatusCode().value()).isEqualTo(415);
    assertThat(reason(answer)).isEqualTo("unsupported_media_type");

    MockHttpServletRequest broken = new MockHttpServletRequest("POST", "/api/v1/products/import");
    broken.setContentType("multipart/form-data; boundary=x");
    answer = advice.notMultipart(new MultipartException("Failed to parse"), broken);
    assertThat(answer.getStatusCode().value()).isEqualTo(400);
    assertThat(reason(answer)).isEqualTo("malformed_request");

    answer = advice.missingPart(new MissingServletRequestPartException("file"));
    assertThat(answer.getStatusCode().value()).isEqualTo(400);
    assertThat(reason(answer)).isEqualTo("missing_part");
    assertThat(answer.getBody().getProperties()).containsEntry("field", "file");
    assertThat(errors()).isZero();
  }

  @Test
  @DisplayName("QA-API-3: a refused Accept header is 406 problem+json, logged below ERROR")
  void notAcceptable() {
    ResponseEntity<ProblemDetail> answer =
        advice.notAcceptable(
            new HttpMediaTypeNotAcceptableException(List.of(MediaType.TEXT_EVENT_STREAM)));
    assertThat(answer.getStatusCode().value()).isEqualTo(406);
    assertThat(reason(answer)).isEqualTo("not_acceptable");
    assertThat(answer.getHeaders().getContentType()).isEqualTo(MediaType.APPLICATION_PROBLEM_JSON);
    assertThat(errors()).isZero();
  }

  private static DataIntegrityViolationException refused(String state, String message) {
    return new DataIntegrityViolationException(
        "could not execute statement", new SQLException(message, state));
  }

  @Test
  @DisplayName("QA-API-3: a data exception (SQLState 22) is 422; a duplicate is still 409")
  void dataExceptionIsNotAConflict() {
    ResponseEntity<ProblemDetail> nul =
        advice.integrity(refused("22021", "invalid byte sequence for encoding \"UTF8\": 0x00"));
    assertThat(nul.getStatusCode().value()).isEqualTo(422);
    assertThat(reason(nul)).isEqualTo("invalid_text");

    ResponseEntity<ProblemDetail> other =
        advice.integrity(refused("22P02", "invalid input syntax for type uuid"));
    assertThat(other.getStatusCode().value()).isEqualTo(422);
    assertThat(reason(other)).isEqualTo("invalid_value");

    ResponseEntity<ProblemDetail> overflow =
        advice.integrity(refused("22003", "numeric field overflow"));
    assertThat(overflow.getStatusCode().value()).isEqualTo(422);
    assertThat(reason(overflow)).isEqualTo("value_out_of_range");

    ResponseEntity<ProblemDetail> duplicate =
        advice.integrity(refused("23505", "duplicate key value violates unique constraint"));
    assertThat(duplicate.getStatusCode().value()).isEqualTo(409);
    assertThat(reason(duplicate)).isEqualTo("conflict");
    assertThat(errors()).isZero();
  }
}
