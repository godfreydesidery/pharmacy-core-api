package tz.co.pharmacy.support;

import com.jayway.jsonpath.DocumentContext;
import com.jayway.jsonpath.JsonPath;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.function.BooleanSupplier;

/** A small HTTP client for the tests: a session token, a tenant and a branch, and JSON paths. */
public final class Api {

  private static final HttpClient CLIENT =
      HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();

  private final String base;
  private String token;
  private String tenant;
  private String branch;

  Api(String base) {
    this.base = base;
  }

  public Api as(String token) {
    Api copy = new Api(base);
    copy.token = token;
    copy.tenant = tenant;
    copy.branch = branch;
    return copy;
  }

  public Api in(String tenantUid, String branchUid) {
    Api copy = new Api(base);
    copy.token = token;
    copy.tenant = tenantUid;
    copy.branch = branchUid;
    return copy;
  }

  public Response get(String path) {
    return send("GET", path, null);
  }

  /** A GET with extra headers, given as name, value, name, value… */
  public Response get(String path, String... headers) {
    HttpRequest.Builder request = request(path);
    for (int i = 0; i + 1 < headers.length; i += 2) {
      request.header(headers[i], headers[i + 1]);
    }
    request.GET();
    return call(request);
  }

  public Response post(String path, String json) {
    return send("POST", path, json);
  }

  /** A POST with extra headers, given as name, value, name, value… */
  public Response post(String path, String json, String... headers) {
    HttpRequest.Builder request = request(path);
    for (int i = 0; i + 1 < headers.length; i += 2) {
      request.header(headers[i], headers[i + 1]);
    }
    if (json != null) {
      request.header("Content-Type", "application/json");
      request.POST(HttpRequest.BodyPublishers.ofString(json));
    } else {
      request.POST(HttpRequest.BodyPublishers.noBody());
    }
    return call(request);
  }

  /** A POST of {@code body} sent as exactly {@code contentType}, such as a hand-made multipart. */
  public Response postRaw(String path, String contentType, byte[] body) {
    HttpRequest.Builder request = request(path);
    request.header("Content-Type", contentType);
    request.POST(HttpRequest.BodyPublishers.ofByteArray(body));
    return call(request);
  }

  public Response put(String path, String json) {
    return send("PUT", path, json);
  }

  /** A PUT with extra headers, given as name, value, name, value… */
  public Response put(String path, String json, String... headers) {
    HttpRequest.Builder request = request(path);
    for (int i = 0; i + 1 < headers.length; i += 2) {
      request.header(headers[i], headers[i + 1]);
    }
    request.header("Content-Type", "application/json");
    request.PUT(HttpRequest.BodyPublishers.ofString(json == null ? "" : json));
    return call(request);
  }

  public Response delete(String path) {
    return send("DELETE", path, null);
  }

  /** Posts one file as multipart/form-data, as a browser's file input does, under {@code file}. */
  public Response upload(String path, String fileName, byte[] content) {
    return upload(path, fileName, "application/octet-stream", content);
  }

  /** As {@link #upload(String, String, byte[])} with extra headers, given as name, value… */
  public Response upload(String path, String fileName, byte[] content, String... headers) {
    return upload(path, fileName, "application/octet-stream", content, headers);
  }

  /** A multipart upload of one part named file, sent as {@code contentType}. */
  public Response upload(String path, String fileName, String contentType, byte[] content) {
    return upload(path, fileName, contentType, content, new String[0]);
  }

  private Response upload(
      String path, String fileName, String contentType, byte[] content, String[] headers) {
    String boundary = "----pharmacy" + System.nanoTime();
    String crlf = "\r\n";
    byte[] head =
        ("--"
                + boundary
                + crlf
                + "Content-Disposition: form-data; name=\"file\"; filename=\""
                + fileName
                + "\""
                + crlf
                + "Content-Type: "
                + contentType
                + crlf
                + crlf)
            .getBytes(java.nio.charset.StandardCharsets.UTF_8);
    byte[] tail =
        (crlf + "--" + boundary + "--" + crlf).getBytes(java.nio.charset.StandardCharsets.UTF_8);
    byte[] body = new byte[head.length + content.length + tail.length];
    System.arraycopy(head, 0, body, 0, head.length);
    System.arraycopy(content, 0, body, head.length, content.length);
    System.arraycopy(tail, 0, body, head.length + content.length, tail.length);
    HttpRequest.Builder request = request(path);
    for (int i = 0; i + 1 < headers.length; i += 2) {
      request.header(headers[i], headers[i + 1]);
    }
    request.header("Content-Type", "multipart/form-data; boundary=" + boundary);
    request.POST(HttpRequest.BodyPublishers.ofByteArray(body));
    return call(request);
  }

  /** The body of a GET as bytes, such as a workbook; fails unless it answers 200. */
  public byte[] download(String path) {
    try {
      HttpResponse<byte[]> response =
          CLIENT.send(request(path).GET().build(), HttpResponse.BodyHandlers.ofByteArray());
      if (response.statusCode() != 200) {
        throw new AssertionError(
            "expected 200 but was " + response.statusCode() + ": " + new String(response.body()));
      }
      return response.body();
    } catch (IOException exception) {
      throw new IllegalStateException(exception);
    } catch (InterruptedException exception) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException(exception);
    }
  }

  /** The body of a POST as bytes, such as a ZIP; fails unless it answers 200. */
  public byte[] downloadPost(String path, String json) {
    try {
      HttpResponse<byte[]> response =
          CLIENT.send(
              request(path)
                  .header("Content-Type", "application/json")
                  .POST(HttpRequest.BodyPublishers.ofString(json == null ? "" : json))
                  .build(),
              HttpResponse.BodyHandlers.ofByteArray());
      if (response.statusCode() != 200) {
        throw new AssertionError(
            "expected 200 but was " + response.statusCode() + ": " + new String(response.body()));
      }
      return response.body();
    } catch (IOException exception) {
      throw new IllegalStateException(exception);
    } catch (InterruptedException exception) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException(exception);
    }
  }

  /** Signs in and returns the session token. */
  public String signIn(String email, String password) {
    Response response =
        post(
            "/api/v1/auth/sign-in",
            "{\"email\":\"" + email + "\",\"password\":\"" + password + "\"}");
    response.expect(201);
    return response.string("$.data.token");
  }

  private HttpRequest.Builder request(String path) {
    HttpRequest.Builder request =
        HttpRequest.newBuilder(URI.create(base + path)).timeout(Duration.ofSeconds(120));
    if (token != null) {
      request.header("Authorization", "Bearer " + token);
    }
    if (tenant != null) {
      request.header("X-Tenant-Id", tenant);
    }
    if (branch != null) {
      request.header("X-Branch-Id", branch);
    }
    return request;
  }

  private Response send(String method, String path, String json) {
    HttpRequest.Builder request = request(path);
    if (json != null) {
      request.header("Content-Type", "application/json");
      request.method(method, HttpRequest.BodyPublishers.ofString(json));
    } else {
      request.method(method, HttpRequest.BodyPublishers.noBody());
    }
    return call(request);
  }

  private static Response call(HttpRequest.Builder request) {
    try {
      HttpResponse<String> response =
          CLIENT.send(request.build(), HttpResponse.BodyHandlers.ofString());
      return new Response(response.statusCode(), response.body(), response.headers().map());
    } catch (IOException exception) {
      throw new IllegalStateException(exception);
    } catch (InterruptedException exception) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException(exception);
    }
  }

  /**
   * A full export through its background job (QA-PERF-2): starts it at {@code startPath} (202),
   * polls {@code startPath/{uid}} until READY and follows the signed link.
   */
  public byte[] fullExport(String startPath) {
    String job = post(startPath, "{}").expect(202).string("$.data.uid");
    String link =
        eventuallyValue(
            () -> {
              Response status = get(startPath + "/" + job).expect(200);
              return "READY".equals(status.string("$.data.status"))
                  ? status.string("$.data.downloadUrl")
                  : null;
            });
    return download(link);
  }

  /** Polls until {@code value} gives something other than null, and returns it. */
  public static <T> T eventuallyValue(java.util.function.Supplier<T> value) {
    return eventuallyValue(Duration.ofSeconds(15), value);
  }

  /**
   * {@link #eventuallyValue(java.util.function.Supplier)} waiting up to {@code limit}: for work a
   * background worker does one job at a time, behind what other tests queued (a slow CI runner).
   */
  public static <T> T eventuallyValue(Duration limit, java.util.function.Supplier<T> value) {
    java.util.concurrent.atomic.AtomicReference<T> found =
        new java.util.concurrent.atomic.AtomicReference<>();
    eventually(
        limit,
        () -> {
          found.set(value.get());
          return found.get() != null;
        });
    return found.get();
  }

  /** Polls until the condition holds: event listeners run after commit, on their own threads. */
  public static void eventually(BooleanSupplier condition) {
    eventually(Duration.ofSeconds(15), condition);
  }

  /** {@link #eventually(BooleanSupplier)} waiting up to {@code limit}. */
  public static void eventually(Duration limit, BooleanSupplier condition) {
    long deadline = System.currentTimeMillis() + limit.toMillis();
    while (System.currentTimeMillis() < deadline) {
      if (condition.getAsBoolean()) {
        return;
      }
      try {
        Thread.sleep(200);
      } catch (InterruptedException exception) {
        Thread.currentThread().interrupt();
        return;
      }
    }
    throw new AssertionError("condition not met within " + limit.toSeconds() + " seconds");
  }

  public record Response(
      int status, String body, java.util.Map<String, java.util.List<String>> headers) {

    public Response(int status, String body) {
      this(status, body, java.util.Map.of());
    }

    /** The first value of a response header, or null. */
    public String header(String name) {
      return headers.entrySet().stream()
          .filter(entry -> entry.getKey().equalsIgnoreCase(name))
          .flatMap(entry -> entry.getValue().stream())
          .findFirst()
          .orElse(null);
    }

    public Response expect(int expected) {
      if (status != expected) {
        throw new AssertionError("expected HTTP " + expected + " but was " + status + ": " + body);
      }
      return this;
    }

    public DocumentContext json() {
      return JsonPath.parse(body);
    }

    public String string(String path) {
      return json().read(path, String.class);
    }

    /** The value at {@code path} as text, or null when the body has none there. */
    public String optional(String path) {
      try {
        Object value = json().read(path);
        return value == null ? null : value.toString();
      } catch (com.jayway.jsonpath.PathNotFoundException absent) {
        return null;
      }
    }

    public <T> T read(String path, Class<T> type) {
      return json().read(path, type);
    }
  }
}
