package io.contek.invoker.commons.rest;

import okhttp3.Headers;
import okhttp3.Request;
import okhttp3.RequestBody;

import javax.annotation.Nullable;
import javax.annotation.concurrent.Immutable;

@Immutable
public enum RestMethod {
  GET,
  POST,
  PUT,
  DELETE;

  Request createRequest(String url, Headers headers, @Nullable RequestBody body) {
    Request.Builder builder =
        switch (this) {
          case GET -> {
            if (body != null) {
              throw new IllegalArgumentException("GET request must not have a body");
            }
            yield new Request.Builder().get();
          }
          case POST -> new Request.Builder().post(requireBody(body));
          case PUT -> new Request.Builder().put(requireBody(body));
          case DELETE -> new Request.Builder().delete(body);
        };
    return builder.url(url).headers(headers).build();
  }

  private RequestBody requireBody(@Nullable RequestBody body) {
    if (body == null) {
      throw new IllegalArgumentException(this + " request must have a body");
    }
    return body;
  }
}
