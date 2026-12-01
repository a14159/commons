package io.contek.invoker.commons.actor.http;

import okhttp3.Dispatcher;
import okhttp3.OkHttpClient;

import javax.annotation.concurrent.Immutable;
import java.net.InetAddress;
import java.time.Duration;

import static java.net.InetAddress.getLoopbackAddress;

@Immutable
public final class HttpClientFactory implements IHttpClientFactory {

  public static boolean USE_LOGGING = false;

  public static boolean NO_NAGLE_KEEP_ALIVE = true;

  private static final InetAddress LOCAL_HOST = getLoopbackAddress();

  // Every WebSocket of every client holds a request for its lifetime. Further ones wait, without an error.
  private static final int MAX_REQUESTS = 128; // OkHttp: 64

  private final OkHttpClient baseClient;
  private final OkHttpClient tcpBaseClient;

  private HttpClientFactory() {
    Dispatcher dispatcher = new Dispatcher();
    dispatcher.setMaxRequests(MAX_REQUESTS);
    baseClient =
        new OkHttpClient.Builder()
            .dispatcher(dispatcher)
            // A dead peer never answers a close frame; the default 60s wait would delay the reconnect.
            .webSocketCloseTimeout(Duration.ofSeconds(2))
            .build();
    // Deriving this template preserves the base client's dispatcher and connection pool.
    tcpBaseClient =
        baseClient
            .newBuilder()
            .socketFactory(new TcpSocketFactory())
            .sslSocketFactory(
                new TcpSSLSocketFactory(), TcpSSLSocketFactory.getDefaultTrustManager())
            .build();
  }

  public static HttpClientFactory getInstance() {
    return InstanceHolder.INSTANCE;
  }

  @Override
  public IHttpClient create(IHttpContext context) {
    return create(context, USE_LOGGING, NO_NAGLE_KEEP_ALIVE);
  }

  IHttpClient create(IHttpContext context, boolean useLogging, boolean noNagleKeepAlive) {
    OkHttpClient.Builder builder;

    if (useLogging) {
      builder =
          baseClient
              .newBuilder()
              .addInterceptor(
                  HttpLoggingInterceptor.newBuilder()
                      .setLogHeader(context.getLogHeaders())
                      .setLogPayload(context.getLogPayload())
                      .setLogTimestamps(context.getLogTimestamps())
                      .build());
    } else if (noNagleKeepAlive) {
      builder = tcpBaseClient.newBuilder();
    } else {
      builder = baseClient.newBuilder();
    }

    Duration connectionTimeout = context.getConnectionTimeout();
    if (connectionTimeout != null) {
      builder.connectTimeout(connectionTimeout);
    }

    Duration readTimeout = context.getReadTimeout();
    if (readTimeout != null) {
      builder.readTimeout(readTimeout);
    }

    Duration writeTimeout = context.getWriteTimeout();
    if (writeTimeout != null) {
      builder.writeTimeout(writeTimeout);
    }

    Duration pingInterval = context.getPingInterval();
    if (pingInterval != null) {
      builder.pingInterval(pingInterval);
    }

    return new SimpleHttpClient(builder.build(), LOCAL_HOST);
  }

  @Immutable
  private static final class InstanceHolder {

    private static final HttpClientFactory INSTANCE = new HttpClientFactory();
  }
}
