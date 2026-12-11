package io.contek.invoker.commons.websocket;

import io.contek.invoker.commons.actor.IActor;
import io.contek.invoker.security.ICredential;
import is.fm.util.MetricsRecorder;
import okhttp3.Response;
import okhttp3.WebSocket;
import okhttp3.WebSocketListener;
import okio.ByteString;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import javax.annotation.concurrent.GuardedBy;
import javax.annotation.concurrent.ThreadSafe;
import java.io.EOFException;
import java.io.IOException;
import java.net.SocketTimeoutException;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.Set;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static java.util.concurrent.Executors.newSingleThreadScheduledExecutor;

@ThreadSafe
public abstract class BaseWebSocketApi implements IWebSocketApi, AutoCloseable {

  private static final Logger log = LogManager.getLogger(BaseWebSocketApi.class);

  public static final boolean METRICS = false; // javac should remove the corresponding code

  private static int id = 0;

  private final int connectionId;

  private final IActor actor;
  private final IWebSocketMessageParser parser;
  private final IWebSocketAuthenticator authenticator;
  private final IWebSocketLiveKeeper liveKeeper;
  private final boolean hasAuthenticator;
  private final boolean hasLiveKeeper;

  // A virtual thread per API: a heartbeat that blocks (on a REST call of the live keeper, say) delays no other API, and
  // none takes an OS thread. It is a daemon, so an API not closed does not keep the JVM alive. Since Java 24, blocking
  // under synchronized does not pin it to its carrier.
  private final ScheduledExecutorService scheduler;

  private final AtomicReference<WebSocketSession> sessionHolder = new AtomicReference<>();
  private final Object scheduleLock = new Object();
  @GuardedBy("scheduleLock")
  private ScheduledFuture<?> schedule;
  private final WebSocketComponentManager components = new WebSocketComponentManager();
  // Detached channels that got a consumer, for the heartbeat to attach. By identity, as distinct ones may be equal.
  private final Set<BaseWebSocketChannel<?, ?, ?>> pendingChannels =
      Collections.synchronizedSet(Collections.newSetFromMap(new IdentityHashMap<>()));
  private final AtomicBoolean closed = new AtomicBoolean();

  private static final MetricsRecorder metrics = MetricsRecorder.getRecorder("e2eLatency#parseJson");
  static {
    metrics.setPrintInterval(1000);
    metrics.setPrintFullStats(true);
    metrics.setTimeMicro();
  }

  protected BaseWebSocketApi(
      IActor actor,
      IWebSocketMessageParser parser,
      IWebSocketAuthenticator authenticator,
      IWebSocketLiveKeeper liveKeeper) {
    this.actor = actor;
    this.parser = parser;
    this.authenticator = authenticator;
    this.liveKeeper = liveKeeper;
    this.hasAuthenticator = authenticator != IWebSocketAuthenticator.noOp();
    this.hasLiveKeeper = liveKeeper != IWebSocketLiveKeeper.noOp();
    this.connectionId = ++id;
    this.scheduler = newSingleThreadScheduledExecutor(Thread.ofVirtual().name("ws-heartbeat-" + connectionId).factory());
  }

  public final boolean isActive() {
    synchronized (scheduleLock) {
      return schedule != null;
    }
  }

  /**
   * @throws IllegalStateException if this API is already closed
   */
  @Override
  public final void attach(IWebSocketComponent component) {
    if (closed.get()) {
      throw new IllegalStateException("WebSocket API is closed");
    }
    synchronized (components) {
      attachComponent(component);
    }
    activate();
    log.info("Attaching subscription {} to ws connection #{}", component, connectionId);
  }

  /**
   * Leaves it to the heartbeat to attach a detached channel. Does not lock components: the caller may be a callback
   * that holds the lock on the consumers of a channel, which is taken after that one.
   *
   * @throws IllegalStateException if this API is already closed
   */
  final void attachLater(BaseWebSocketChannel<?, ?, ?> channel) {
    if (closed.get()) {
      throw new IllegalStateException("WebSocket API is closed");
    }
    pendingChannels.add(channel);
    activate();
  }

  protected final IWebSocketMessageParser getParser() {
    return parser;
  }

  protected final IWebSocketAuthenticator getAuthenticator() {
    return authenticator;
  }

  protected final IWebSocketLiveKeeper getLiveKeeper() {
    return liveKeeper;
  }

  /**
   * Whether the heartbeat detaches the channels without consumers, unregistering them from the parser. It attaches one
   * again once a consumer is added to it. Requires a parser that can unregister them.
   */
  protected boolean detachesUnusedChannels() {
    return false;
  }

  protected abstract WebSocketCall createCall(ICredential credential);

  protected abstract void checkErrorMessage(AnyWebSocketMessage message)
      throws WebSocketRuntimeException;

  private void forwardMessage(Handler handler, String text) {
    AnyWebSocketMessage message;
    if (METRICS) {
      long startTime = System.nanoTime();
      message = parser.parse(text);
      metrics.recordInvocation((System.nanoTime() - startTime) / 1000, true);
    } else {
      message = parser.parse(text);
    }
    forwardMessage(handler, message, text);
  }

  private void forwardMessage(Handler handler, ByteString bytes) {
    AnyWebSocketMessage message = parser.parse(bytes);
    forwardMessage(handler, message, "binary");
  }

  private void forwardMessage(Handler handler, AnyWebSocketMessage message, String stringValue) {
    try {
      checkErrorMessage(message);
      synchronized (sessionHolder) {
        WebSocketSession session = sessionHolder.get();
        if (closed.get() || session == null || session != handler.session) {
          return;
        }

        // The session lock serializes the calls to the live keeper and the authenticator, as their interfaces promise.
        if (hasLiveKeeper) {
          liveKeeper.onMessage(message, session);
        }
        if (hasAuthenticator && !authenticator.isCompleted()) {
          authenticator.onMessage(message, session);
        }
        synchronized (components) {
          components.onMessage(message, session);
        }
      }
    } catch (WebSocketRuntimeException e) {
      throw e;
    } catch (RuntimeException e) {
      throw new WebSocketIllegalMessageException(
          "Failed to handle message: " + stringValue + ".", e);
    }
  }

  private void connect() {
    synchronized (sessionHolder) {
      if (closed.get() || sessionHolder.get() != null) {
        return;
      }
      WebSocketCall call = createCall(actor.getCredential());
      Handler handler = new Handler();
      WebSocketSession session = call.submit(actor.getHttpClient(), handler);
      handler.session = session;
      // Publish before checking closed so close() cannot miss the new session.
      sessionHolder.set(session);
      if (closed.get() && sessionHolder.compareAndSet(session, null)) {
        session.close();
      }
    }
  }

  /** Called once per connection. Resets the live keeper, the authenticator and all components, even if any of them fails. */
  private void afterDisconnect() {
    synchronized (sessionHolder) {
      sessionHolder.set(null);
      if (hasLiveKeeper) {
        try {
          liveKeeper.afterDisconnect();
        } catch (RuntimeException | Error e) {
          log.error("Live keeper failed to handle the disconnect of ws #{}.", connectionId, e);
        }
      }
      if (hasAuthenticator) {
        try {
          authenticator.afterDisconnect();
        } catch (RuntimeException | Error e) {
          log.error("Authenticator failed to handle the disconnect of ws #{}.", connectionId, e);
        }
      }
      synchronized (components) {
        components.afterDisconnect(parser);
      }
    }
  }

  // Locks the components only to use them: connect(), the live keeper and the authenticator may make REST requests (for
  // a listen key, say), which attach() should not wait for. The session lock still serializes them.
  private void heartbeat() {
    try {
      synchronized (sessionHolder) {
        WebSocketSession session = sessionHolder.get();

        synchronized (components) {
          components.refresh(parser);
          detachUnused();
          attachPending();
          if (!components.hasActiveComponent()) {
            if (session != null) {
              log.info("No active components. Closing session #{}.", connectionId);
              session.close();
            } else if (!components.hasComponent()) {
              deactivateUnlessPending(); // under components, as attach() activates only after adding its component
            }
            return;
          }
        }

        if (session == null) {
          connect();
          return;
        }

        if (hasLiveKeeper) {
          try {
            liveKeeper.onHeartbeat(session);
          } catch (WebSocketSessionInactiveException e) {
            log.warn("WebSocket session #{} is inactive {}", connectionId, e.getMessage());
            // Not a graceful close: a silent peer does not answer it, so OkHttp would wait out its close timeout while
            // sends fail and the channels still report subscribed. On cancel, onFailure() resets them right away.
            session.cancel();
            return;
          }
        }

        if (hasAuthenticator) {
          if (authenticator.isPending()) {
            return;
          }
          if (!authenticator.isCompleted()) {
            authenticator.handshake(session);
            return;
          }
        }

        synchronized (components) {
          components.heartbeat(session);
        }
      }
    } catch (Throwable t) {
      log.error("Heartbeat failed for ws #{}", connectionId, t);
    }
  }

  @GuardedBy("components")
  private void attachComponent(IWebSocketComponent component) {
    if (!components.contains(component)) {
      components.attach(component);
      try {
        parser.register(component);
      } catch (RuntimeException | Error e) {
        components.remove(component); // a retry has to register it
        try {
          parser.unregister(component); // the parser may have registered it before failing
        } catch (RuntimeException | Error suppressed) {
          if (suppressed != e) { // a parser may throw the same instance again, which addSuppressed() rejects
            e.addSuppressed(suppressed);
          }
        }
        throw e;
      }
    }
    if (component instanceof BaseWebSocketChannel<?, ?, ?> channel) {
      channel.attached();
    }
  }

  @GuardedBy("components")
  private void attachPending() {
    if (pendingChannels.isEmpty()) { // as on most heartbeats: no copy to make
      return;
    }
    // Over a copy: attaching locks consumers, under which callbacks may add to the set.
    for (BaseWebSocketChannel<?, ?, ?> channel : pendingChannels.toArray(new BaseWebSocketChannel<?, ?, ?>[0])) {
      try {
        attachComponent(channel);
      } catch (RuntimeException e) {
        log.error("Failed to attach {} to ws connection #{}.", channel, connectionId, e);
        continue;
      }
      pendingChannels.remove(channel);
      log.info("Attached subscription {} to ws connection #{} again", channel, connectionId);
    }
  }

  // Only takes idle components: a channel without consumers that is unsubscribed is idle, and refresh() has just moved
  // it there.
  @GuardedBy("components")
  private void detachUnused() {
    if (detachesUnusedChannels()) {
      components.detachUnused(this, parser);
    }
  }

  private void activate() {
    synchronized (scheduleLock) {
      if (closed.get()) {
        return;
      }
      if (schedule != null && !schedule.isDone()) {
        return;
      }
      log.debug("WS connection #{} is now active", connectionId);
      schedule = scheduler.scheduleWithFixedDelay(this::heartbeat, 0, 1, TimeUnit.SECONDS);
    }
  }

  private void deactivate() {
    synchronized (scheduleLock) {
      if (schedule != null && !schedule.isDone()) {
        // Without interrupting: the heartbeat may be cancelling itself. close() interrupts it with shutdownNow().
        schedule.cancel(false);
      }
      schedule = null;
    }
    log.debug("WS connection #{} is now deactivated", connectionId);
  }

  private void deactivateUnlessPending() {
    synchronized (scheduleLock) {
      // A channel added after this check finds the API deactivated and activates it.
      if (pendingChannels.isEmpty()) {
        deactivate();
      }
    }
  }

  @Override
  public final void close() {
    if (!closed.compareAndSet(false, true)) {
      return;
    }
    deactivate();
    // Interrupts a running heartbeat, which on a virtual thread also aborts a blocking socket read or write.
    scheduler.shutdownNow();
    WebSocketSession session = sessionHolder.getAndSet(null);
    if (session != null) {
      session.close();
    }
    afterClose();
  }

  /**
   * Called once, at the end of {@link #close()}. An API that routes some of its channels through other APIs closes
   * them here: otherwise their heartbeat threads outlive it.
   */
  protected void afterClose() {}

  /** Serves one connection. */
  @ThreadSafe
  private final class Handler extends WebSocketListener {

    @GuardedBy("sessionHolder")
    private WebSocketSession session;
    @GuardedBy("sessionHolder")
    private boolean disconnected;

    @Override
    public void onClosing(WebSocket ws, int code, String reason) {
      // Not the received code: 1005 stands for a close frame without one, and sending it is rejected.
      ws.close(1000, null);
    }

    @Override
    public void onClosed(WebSocket ws, int code, String reason) {
      log.info("Session #{} is closed: {} {}.", connectionId, code, reason);
      try {
        disconnect();
      } catch (Throwable t) {
        log.error("Failed to handle closed session.", t);
      }
    }

    @Override
    public void onFailure(WebSocket ws, Throwable t, Response response) {
        switch (t) {
            case SocketTimeoutException _ ->
                    log.warn("Shutting down inactive session #{}: SocketTimeoutException {}", connectionId, t.getMessage());
            case EOFException _ ->
                    log.warn("Server closed connection  #{} EOFException: {} ", connectionId, t.getMessage());
            case IOException _ ->
                    log.warn("Connection #{} interrupted {} IOException", connectionId, t.getMessage());
            case WebSocketServerRestartException _ ->
                    log.warn("Server requires restart for #{}: WebSocketServerRestartException {}", connectionId, t.getMessage());
            case WebSocketSessionExpiredException _ ->
                    log.warn("Session #{} expired WebSocketSessionExpiredException {}", connectionId, t.getMessage());
            case WebSocketSessionInactiveException _ ->
                    log.warn("Session #{} is inactive WebSocketSessionInactiveException {}", connectionId, t.getMessage());
            case WebSocketIllegalSequenceException _ ->
                    log.warn("Received out of order message for #{} WebSocketIllegalSequenceException: {}", connectionId, t.getMessage());
            case WebSocketIllegalStateException _ ->
                    log.warn("Channel #{} has invalid state {} WebSocketIllegalStateException", connectionId, t.getMessage());
            default -> log.error("Encountered unknown error for ws #{}: {}", connectionId, response, t);
        }

      cleanupAfterFailure(ws);
    }

    @Override
    public void onMessage(WebSocket ws, String text) {
      if (closed.get()) {
        return;
      }
      try {
        forwardMessage(this, text);
      } catch (RuntimeException | Error e) {
        cleanupAfterFailure(ws);
        throw e;
      }
    }

    @Override
    public void onMessage(WebSocket ws, ByteString bytes) {
      if (closed.get()) {
        return;
      }
      try {
        forwardMessage(this, bytes);
      } catch (RuntimeException | Error e) {
        cleanupAfterFailure(ws);
        throw e;
      }
    }

    @Override
    public void onOpen(WebSocket ws, Response response) {
      log.info("WS {} connection #{} is open: {}.", actor.getCredential().isAnonymous() ? "public" : "private", connectionId, response);
    }

    private void cleanupAfterFailure(WebSocket ws) {
      try {
        log.info("Closing connection #{}.", connectionId);
        ws.cancel();
        disconnect();
        log.debug("Component states reset.");
      } catch (Throwable t) {
        log.error("Failed to handle failure.", t);
      }
    }

    // Only once, as several callbacks may report the end of a connection and the API can connect again after the first.
    private void disconnect() {
      synchronized (sessionHolder) {
        if (disconnected) {
          return;
        }
        disconnected = true;
        afterDisconnect();
      }
    }
  }
}
