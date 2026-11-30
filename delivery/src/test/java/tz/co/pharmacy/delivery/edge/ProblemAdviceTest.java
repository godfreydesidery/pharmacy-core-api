package tz.co.pharmacy.delivery.edge;

import static org.assertj.core.api.Assertions.assertThat;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import java.io.IOException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.web.context.request.async.AsyncRequestNotUsableException;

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
}
