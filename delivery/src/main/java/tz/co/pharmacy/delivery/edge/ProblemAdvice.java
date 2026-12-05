package tz.co.pharmacy.delivery.edge;

import java.net.URI;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.dao.OptimisticLockingFailureException;
import org.springframework.dao.PessimisticLockingFailureException;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.HttpMediaTypeNotSupportedException;
import org.springframework.web.HttpRequestMethodNotSupportedException;
import org.springframework.web.bind.MissingRequestHeaderException;
import org.springframework.web.bind.MissingServletRequestParameterException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;
import org.springframework.web.servlet.resource.NoResourceFoundException;
import tz.co.pharmacy.platform.kernel.ExecutionContext;
import tz.co.pharmacy.platform.kernel.Refusal;

/** Turns every failure of a handler into an RFC 9457 problem with a stable {@code reason}. */
@RestControllerAdvice
public class ProblemAdvice {

  private static final Logger log = LoggerFactory.getLogger(ProblemAdvice.class);

  /** The same members as a refusal answered at the edge ({@link Problems#members}). */
  @ExceptionHandler(Refusal.class)
  ResponseEntity<ProblemDetail> refusal(Refusal refusal) {
    int status = refusal.kind().status();
    ProblemDetail problem =
        ProblemDetail.forStatusAndDetail(HttpStatus.valueOf(status), refusal.getMessage());
    problem.setType(URI.create(Problems.TYPE_PREFIX + refusal.reason()));
    problem.setTitle(Problems.title(status));
    Problems.members(refusal, ExecutionContext.correlationId().orElse(null), problem::setProperty);
    ResponseEntity.BodyBuilder answer =
        ResponseEntity.status(status).contentType(MediaType.APPLICATION_PROBLEM_JSON);
    if (status == 401) {
      answer.header(Problems.WWW_AUTHENTICATE, Problems.challenge(refusal.reason()));
    }
    if (refusal.retryAfterSeconds() != null) {
      answer.header("Retry-After", String.valueOf(refusal.retryAfterSeconds()));
    }
    return answer.body(problem);
  }

  @ExceptionHandler(HttpMessageNotReadableException.class)
  ResponseEntity<ProblemDetail> unreadable(HttpMessageNotReadableException exception) {
    return problem(
        400, "malformed_request", "The request body is not valid JSON for this route.", null);
  }

  @ExceptionHandler(MethodArgumentTypeMismatchException.class)
  ResponseEntity<ProblemDetail> mismatch(MethodArgumentTypeMismatchException exception) {
    return problem(
        422,
        "invalid_" + exception.getName(),
        exception.getName() + " is not a valid value.",
        exception.getName());
  }

  @ExceptionHandler({
    MissingServletRequestParameterException.class,
    MissingRequestHeaderException.class
  })
  ResponseEntity<ProblemDetail> missing(Exception exception) {
    return problem(422, "missing_input", exception.getMessage(), null);
  }

  @ExceptionHandler(NoResourceFoundException.class)
  ResponseEntity<ProblemDetail> noRoute(NoResourceFoundException exception) {
    return problem(404, "route_not_found", "No such route.", null);
  }

  @ExceptionHandler(HttpRequestMethodNotSupportedException.class)
  ResponseEntity<ProblemDetail> method(HttpRequestMethodNotSupportedException exception) {
    ResponseEntity<ProblemDetail> problem =
        problem(405, "method_not_allowed", exception.getMessage(), null);
    // RFC 9110 §15.5.6: a 405 names the methods the resource does support (QA-API-1).
    java.util.Set<org.springframework.http.HttpMethod> allowed =
        exception.getSupportedHttpMethods();
    if (allowed == null || allowed.isEmpty()) {
      return problem;
    }
    return ResponseEntity.status(problem.getStatusCode())
        .headers(problem.getHeaders())
        .allow(allowed.toArray(org.springframework.http.HttpMethod[]::new))
        .body(problem.getBody());
  }

  /** An upload over the size limit (QA-FILES-1): 413, never a 500 logged as an error. */
  @ExceptionHandler(org.springframework.web.multipart.MaxUploadSizeExceededException.class)
  ResponseEntity<ProblemDetail> tooLarge(
      org.springframework.web.multipart.MaxUploadSizeExceededException exception) {
    return problem(
        413, "file_too_large", "The file is too large: a file may be up to 10 MB.", "file");
  }

  @ExceptionHandler(HttpMediaTypeNotSupportedException.class)
  ResponseEntity<ProblemDetail> mediaType(HttpMediaTypeNotSupportedException exception) {
    return problem(415, "unsupported_media_type", "Send application/json.", null);
  }

  /**
   * A file route (an import, an upload) sent something other than multipart/form-data, such as JSON
   * (QA-API-3): 415, never a 500. A multipart body that cannot be parsed is 400. A client's
   * mistake, so logged at DEBUG.
   */
  @ExceptionHandler(org.springframework.web.multipart.MultipartException.class)
  ResponseEntity<ProblemDetail> notMultipart(
      org.springframework.web.multipart.MultipartException exception,
      jakarta.servlet.http.HttpServletRequest request) {
    log.debug("Not a usable multipart request: {}", exception.toString());
    String contentType = request.getContentType();
    if (contentType == null
        || !contentType.toLowerCase(java.util.Locale.ROOT).startsWith("multipart/")) {
      return problem(415, "unsupported_media_type", "Send the file as multipart/form-data.", null);
    }
    return problem(400, "malformed_request", "The multipart body could not be read.", null);
  }

  /** A multipart request without the part the route needs, such as {@code file}: 400. */
  @ExceptionHandler(
      org.springframework.web.multipart.support.MissingServletRequestPartException.class)
  ResponseEntity<ProblemDetail> missingPart(
      org.springframework.web.multipart.support.MissingServletRequestPartException exception) {
    String part = exception.getRequestPartName();
    return problem(400, "missing_part", "Send the " + part + " part.", part);
  }

  /**
   * The Accept header names no type the route produces, such as the live notification stream
   * (text/event-stream) asked for as application/json (QA-API-3): 406, logged at DEBUG. The
   * problem's content type is set on the answer, so writing it never negotiates again against the
   * Accept header that was just refused.
   */
  @ExceptionHandler(org.springframework.web.HttpMediaTypeNotAcceptableException.class)
  ResponseEntity<ProblemDetail> notAcceptable(
      org.springframework.web.HttpMediaTypeNotAcceptableException exception) {
    log.debug("Not acceptable: {}", exception.getMessage());
    java.util.List<MediaType> supported = exception.getSupportedMediaTypes();
    String detail =
        supported == null || supported.isEmpty()
            ? "This route cannot answer in a type the Accept header allows."
            : "This route answers in "
                + supported.stream()
                    .map(MediaType::toString)
                    .collect(java.util.stream.Collectors.joining(" or "))
                + ".";
    return problem(406, "not_acceptable", detail, null);
  }

  @ExceptionHandler(OptimisticLockingFailureException.class)
  ResponseEntity<ProblemDetail> stale(OptimisticLockingFailureException exception) {
    return problem(
        409, "stale_version", "Someone changed this record meanwhile; reload and retry.", null);
  }

  /** Seconds a client waits before retrying a request that lost a lock to another one. */
  static final long BUSY_RETRY_SECONDS = 1;

  /**
   * Another request held what this one needed: a lock wait that timed out, a deadlock the database
   * broke by refusing this transaction (SQLState 40P01), or a serialization failure (40001).
   * Nothing was written; the same request sent again succeeds. 409 busy_try_again, Retry-After.
   */
  @ExceptionHandler(PessimisticLockingFailureException.class)
  ResponseEntity<ProblemDetail> busy(PessimisticLockingFailureException exception) {
    log.info("Lost a lock to another request: {}", exception.getMostSpecificCause().getMessage());
    return busy();
  }

  private static ResponseEntity<ProblemDetail> busy() {
    ResponseEntity<ProblemDetail> problem =
        problem(
            409,
            "busy_try_again",
            "Another till was using the same stock or account; send it again.",
            null);
    problem.getBody().setProperty("retryAfterSeconds", BUSY_RETRY_SECONDS);
    return ResponseEntity.status(409)
        .contentType(MediaType.APPLICATION_PROBLEM_JSON)
        .header("Retry-After", String.valueOf(BUSY_RETRY_SECONDS))
        .body(problem.getBody());
  }

  /** Whether a failure is, somewhere in its causes, a lock lost to another transaction. */
  static boolean lostLock(Throwable failure) {
    for (Throwable t = failure; t != null; t = t.getCause() == t ? null : t.getCause()) {
      if (t instanceof PessimisticLockingFailureException) {
        return true;
      }
      if (t instanceof java.sql.SQLException sql) {
        String state = sql.getSQLState();
        if ("40P01".equals(state) || "40001".equals(state) || "55P03".equals(state)) {
          return true;
        }
      }
    }
    return false;
  }

  /** The SQLState of the first SQL exception among a failure's causes, or null. */
  static String sqlState(Throwable failure) {
    for (Throwable t = failure; t != null; t = t.getCause() == t ? null : t.getCause()) {
      if (t instanceof java.sql.SQLException sql && sql.getSQLState() != null) {
        return sql.getSQLState();
      }
    }
    return null;
  }

  /** Seconds a client waits before retrying a request the database was too busy for. */
  static final long DATABASE_BUSY_RETRY_SECONDS = 2;

  /**
   * The database was too busy for this request: no pooled connection became free in time ({@code
   * spring.datasource.hikari.connection-timeout}), or a statement ran past its {@code
   * statement_timeout} (SQLState 57014). Nothing was written; the same request may succeed in a
   * moment. 503 database_busy, Retry-After (adversarial review PERF-2).
   */
  static boolean databaseBusy(Throwable failure) {
    for (Throwable t = failure; t != null; t = t.getCause() == t ? null : t.getCause()) {
      if (t instanceof org.springframework.dao.QueryTimeoutException
          || t instanceof java.sql.SQLTransientConnectionException) {
        return true;
      }
      if (t instanceof java.sql.SQLException sql && "57014".equals(sql.getSQLState())) {
        return true;
      }
    }
    return false;
  }

  private static ResponseEntity<ProblemDetail> databaseBusy() {
    ResponseEntity<ProblemDetail> problem =
        problem(503, "database_busy", "The server is busy; retry in a moment.", null);
    problem.getBody().setProperty("retryAfterSeconds", DATABASE_BUSY_RETRY_SECONDS);
    return ResponseEntity.status(503)
        .contentType(MediaType.APPLICATION_PROBLEM_JSON)
        .header("Retry-After", String.valueOf(DATABASE_BUSY_RETRY_SECONDS))
        .body(problem.getBody());
  }

  @ExceptionHandler(DataIntegrityViolationException.class)
  ResponseEntity<ProblemDetail> integrity(DataIntegrityViolationException exception) {
    String cause = String.valueOf(exception.getMostSpecificCause().getMessage());
    String state = sqlState(exception);
    if (cause.contains("numeric field overflow")
        || cause.contains("value too long")
        || "22001".equals(state)
        || "22003".equals(state)) {
      // A number or a text bigger than the column holds is a bad input, not a conflict
      // (QA-FILES-1).
      log.info("Value out of range: {}", cause);
      return problem(422, "value_out_of_range", "A number or a text is too large.", null);
    }
    if ("22021".equals(state) || "22P05".equals(state)) {
      // A character the database cannot store, such as a NUL byte (QA-API-3): a bad input.
      log.info("Text the database cannot store: {}", cause);
      return problem(422, "invalid_text", "A text holds a character that cannot be stored.", null);
    }
    if (state != null && state.startsWith("22")) {
      // Any other data exception (SQLState class 22) is a value the database refused, never a
      // conflict with another record (QA-API-3).
      log.info("Value refused by the database: {}", cause);
      return problem(422, "invalid_value", "A value is not valid.", null);
    }
    log.warn("Integrity violation: {}", cause);
    return problem(409, "conflict", "This conflicts with an existing record.", null);
  }

  /**
   * The client went away (api #90): a browser closed its live notification stream, a tab was shut
   * mid-download. Normal, so logged at DEBUG, and nothing is written to the closed response.
   */
  @ExceptionHandler(
      org.springframework.web.context.request.async.AsyncRequestNotUsableException.class)
  ResponseEntity<ProblemDetail> clientGone(Exception exception) {
    log.debug("The client went away before the answer: {}", exception.toString());
    return null;
  }

  /** Whether {@code failure} (or a cause of it) is the client closing the connection. */
  static boolean disconnected(Throwable failure) {
    for (Throwable t = failure; t != null; t = t.getCause() == t ? null : t.getCause()) {
      if (t instanceof org.springframework.web.context.request.async.AsyncRequestNotUsableException
          || "org.apache.catalina.connector.ClientAbortException".equals(t.getClass().getName())) {
        return true;
      }
      String message =
          t.getMessage() == null ? "" : t.getMessage().toLowerCase(java.util.Locale.ROOT);
      if (t instanceof java.io.IOException
          && (message.contains("broken pipe")
              || message.contains("connection reset by peer")
              || message.contains("an established connection was aborted"))) {
        return true;
      }
    }
    return false;
  }

  @ExceptionHandler(Exception.class)
  ResponseEntity<ProblemDetail> unexpected(Exception exception) {
    if (disconnected(exception)) {
      return clientGone(exception);
    }
    if (lostLock(exception)) {
      // A deadlock or lock timeout surfaced wrapped (at commit, through JPA): still a retry.
      log.info("Lost a lock to another request: {}", exception.toString());
      return busy();
    }
    if (databaseBusy(exception)) {
      log.warn("The database was too busy for a request: {}", exception.toString());
      return databaseBusy();
    }
    log.error("Unexpected failure", exception);
    return problem(500, "internal_error", "Something went wrong; it has been logged.", null);
  }

  static ResponseEntity<ProblemDetail> problem(
      int status, String reason, String detail, String field) {
    ProblemDetail problem = ProblemDetail.forStatusAndDetail(HttpStatus.valueOf(status), detail);
    problem.setType(URI.create(Problems.TYPE_PREFIX + reason));
    problem.setTitle(Problems.title(status));
    problem.setProperty("reason", reason);
    if (field != null) {
      problem.setProperty("field", field);
    }
    problem.setProperty("correlationId", ExecutionContext.correlationId().orElse(null));
    ResponseEntity.BodyBuilder answer =
        ResponseEntity.status(status).contentType(MediaType.APPLICATION_PROBLEM_JSON);
    if (status == 401) {
      answer.header(Problems.WWW_AUTHENTICATE, Problems.challenge(reason));
    }
    return answer.body(problem);
  }
}
