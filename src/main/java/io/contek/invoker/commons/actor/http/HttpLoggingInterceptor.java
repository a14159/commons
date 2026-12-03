package io.contek.invoker.commons.actor.http;

import okhttp3.*;
import okio.Buffer;
import okio.BufferedSource;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import javax.annotation.Nullable;
import javax.annotation.concurrent.NotThreadSafe;
import javax.annotation.concurrent.ThreadSafe;
import java.io.IOException;
import java.nio.charset.Charset;
import java.util.concurrent.atomic.AtomicInteger;

import static java.nio.charset.StandardCharsets.UTF_8;


@ThreadSafe
public final class HttpLoggingInterceptor implements Interceptor {

  private static final Logger log = LogManager.getLogger(HttpLoggingInterceptor.class);

  // Cap payload buffering/decoding to avoid unbounded memory use on large or streaming bodies.
  private static final int MAX_LOGGED_BODY_BYTES = 1024 * 1024;
  private static final String TRUNCATED_SUFFIX = "... (truncated)";

  private final boolean logHeader;
  private final boolean logPayload;
  private final boolean logTimestamps;

  private final AtomicInteger count = new AtomicInteger(0);

  private HttpLoggingInterceptor(boolean logHeader, boolean logPayload, boolean logTimestamps) {
    this.logHeader = logHeader;
    this.logPayload = logPayload;
    this.logTimestamps = logTimestamps;
  }

  public static Builder newBuilder() {
    return new Builder();
  }

  @Override
  public Response intercept(Chain chain) throws IOException {
    Request request = chain.request();
    if (!log.isInfoEnabled()) {
      return chain.proceed(request);
    }

    int id = count.incrementAndGet();
    logRequest(request, id);
    Response response = chain.proceed(request);
    logResponse(response, id);

    if (logTimestamps) {
      log.info(
          "Request #{} life cycle started at {}ms and completed at {}ms.",
          id,
          response.sentRequestAtMillis(),
          response.receivedResponseAtMillis());
    }
    return response;
  }

  private void logRequest(Request request, int id) throws IOException {
    RequestBody body = request.body();
    if (!logPayload || body == null) {
      if (logHeader) {
        log.info(
            "Sending {} request #{} to {} with headers {}.",
            request.method(),
            id,
            request.url(),
            formatHeaders(request.headers()));
      } else {
        log.info("Sending {} request #{} to {}.", request.method(), id, request.url());
      }
    } else {
      String bodyString = readString(body);
      if (logHeader) {
        log.info(
            "Sending {} request #{} to {} with headers {} and payload {}.",
            request.method(),
            id,
            request.url(),
            formatHeaders(request.headers()),
            bodyString);
      } else {
        log.info(
            "Sending {} request #{} to {} with payload {}.",
            request.method(),
            id,
            request.url(),
            bodyString);
      }
    }
  }

  private void logResponse(Response response, int id) throws IOException {
    ResponseBody body = response.body();
    if (!logPayload || body == null) {
      if (logHeader) {
        log.info(
            "Received response #{} with headers {}.", id, formatHeaders(response.headers()));
      } else {
        log.info("Received response #{}.", id);
      }
    } else {
      String bodyString = readString(body);
      if (logHeader) {
        log.info(
            "Received response #{} with headers {} and payload {}.",
            id,
            formatHeaders(response.headers()),
            bodyString);
      } else {
        log.info("Received response #{} with payload {}.", id, bodyString);
      }
    }
  }

  private static String readString(RequestBody body) throws IOException {
    Buffer buffer = new Buffer();
    body.writeTo(buffer);
    long size = buffer.size();
    if (size == 0) {
      return "";
    }
    Charset charset = resolveCharset(body.contentType());
    if (size <= MAX_LOGGED_BODY_BYTES) {
      return buffer.readString(charset);
    }
    return buffer.readString(MAX_LOGGED_BODY_BYTES, charset) + TRUNCATED_SUFFIX;
  }

  private static String readString(ResponseBody body) throws IOException {
    BufferedSource source = body.source();
    boolean truncated = source.request(MAX_LOGGED_BODY_BYTES + 1L);
    Buffer buffer = source.getBuffer();
    if (buffer.size() == 0) {
      return "";
    }
    Charset charset = resolveCharset(body.contentType());
    if (!truncated) {
      return buffer.clone().readString(charset);
    }
    Buffer copy = new Buffer();
    buffer.copyTo(copy, 0, MAX_LOGGED_BODY_BYTES);
    return copy.readString(charset) + TRUNCATED_SUFFIX;
  }

  private static Charset resolveCharset(@Nullable MediaType contentType) {
    if (contentType == null) {
      return UTF_8;
    }
    Charset charset = contentType.charset(UTF_8);
    return charset != null ? charset : UTF_8;
  }

  private static String formatHeaders(Headers headers) {
    int size = headers.size();
    if (size == 0) {
      return "";
    }
    int capacity = size * 5 - 1;
    for (int i = 0; i < size; i++) {
      capacity += headers.name(i).length() + headers.value(i).length();
    }
    StringBuilder sb = new StringBuilder(capacity);
    for (int i = 0; i < size; i++) {
      if (i > 0) {
        sb.append(',');
      }
      sb.append('(').append(headers.name(i)).append(", ").append(headers.value(i)).append(')');
    }
    return sb.toString();
  }

  @NotThreadSafe
  public static final class Builder {

    private boolean logHeader;
    private boolean logPayload;
    private boolean logTimestamps;

    public Builder setLogHeader(boolean logHeader) {
      this.logHeader = logHeader;
      return this;
    }

    public Builder setLogPayload(boolean logPayload) {
      this.logPayload = logPayload;
      return this;
    }

    public Builder setLogTimestamps(boolean logTimestamps) {
      this.logTimestamps = logTimestamps;
      return this;
    }

    public HttpLoggingInterceptor build() {
      return new HttpLoggingInterceptor(logHeader, logPayload, logTimestamps);
    }

    private Builder() {}
  }
}
