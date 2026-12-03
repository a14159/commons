package io.contek.invoker.commons.websocket;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import javax.annotation.Nullable;
import javax.annotation.concurrent.GuardedBy;
import javax.annotation.concurrent.ThreadSafe;
import java.util.ArrayList;
import java.util.List;

import static io.contek.invoker.commons.websocket.ConsumerState.*;
import static io.contek.invoker.commons.websocket.SubscriptionState.*;

@ThreadSafe
public abstract class BaseWebSocketChannel<
        Id extends BaseWebSocketChannelId<Message>, Message extends AnyWebSocketMessage, Data>
    implements IWebSocketComponent, IWebSocketChannel<Data> {

  private static final Logger log = LogManager.getLogger(BaseWebSocketChannel.class);

  private final Id id;

  @GuardedBy("consumers")
  private SubscriptionState state = UNSUBSCRIBED;
  // Its lock also guards the state, which every consumer hears of while it holds that lock.
  private final List<ISubscribingConsumer<Data>> consumers = new ArrayList<>();
  // The API that attaches this channel again when a consumer is added; null while attached.
  @GuardedBy("consumers")
  private BaseWebSocketApi detachedFrom;

  protected BaseWebSocketChannel(Id id) {
    this.id = id;
  }

  public final Id getId() {
    return id;
  }

  @Override
  public final void addConsumer(ISubscribingConsumer<Data> consumer) {
    BaseWebSocketApi api;
    synchronized (consumers) {
      consumer.onStateChange(state);
      consumers.add(consumer);
      api = detachedFrom;
    }
    if (api == null) {
      return;
    }
    // Not attached here: the caller may be a callback that holds the lock on the consumers of another channel, which
    // the API takes while holding the one on its components.
    try {
      api.attachLater(this);
    } catch (RuntimeException e) {
      synchronized (consumers) {
        consumers.remove(consumer);
      }
      throw e;
    }
  }

  /** Called by the API, which then drops this channel if the result is true. */
  final boolean detach(BaseWebSocketApi api) {
    synchronized (consumers) {
      getChildConsumerState(); // drops the terminated consumers
      if (!consumers.isEmpty() || state != UNSUBSCRIBED) {
        return false;
      }
      reset(); // a detached channel does not hear of disconnects
      detachedFrom = api;
      return true;
    }
  }

  final void attached() {
    synchronized (consumers) {
      detachedFrom = null;
    }
  }

  @Override
  public final void heartbeat(WebSocketSession session) {
    synchronized (consumers) {
      ConsumerState childConsumerState = getChildConsumerState();

      SubscriptionState currentState = state;
      SubscriptionState newState = null;
      if (currentState == SUBSCRIBED && childConsumerState == IDLE) {
        log.debug("Unsubscribing channel {}.", id);
        newState = unsubscribe(session);
        if (newState == SUBSCRIBED || newState == SUBSCRIBING) {
          log.error("Channel {} has invalid state after unsubscribe: {}.", id, newState);
        }
      } else if (currentState == UNSUBSCRIBED && childConsumerState == ACTIVE) {
        log.debug("Subscribing channel {}.", id);
        newState = subscribe(session);
        if (newState == UNSUBSCRIBED || newState == UNSUBSCRIBING) {
          log.error("Channel {} has invalid state after subscribe: {}.", id, newState);
        }
      }

      if (newState != null) {
        setState(newState);
      }
    }
  }

  @Override
  public final ConsumerState getState() {
    synchronized (consumers) {
      // The consumers first, as that also drops the terminated ones.
      return getChildConsumerState() == ACTIVE || state != UNSUBSCRIBED ? ACTIVE : IDLE;
    }
  }

  @Override
  public final void onMessage(AnyWebSocketMessage message, WebSocketSession session) {
    Message casted = tryCast(message);
    if (casted != null) {
      // Not checking for consumers first, under the lock: that measured 13-23% slower with 4 to 16 consumers.
      Data data = getData(casted);
      synchronized (consumers) {
        // noinspection ALL
        for (int i = 0, cSize = consumers.size(); i < cSize; i++) {
          ISubscribingConsumer<Data> consumer = consumers.get(i);
          consumer.onNext(data);
        }
      }
    }

    // Subscription confirmations need not have the channel's data-message type.
    SubscriptionState newState = getState(message);
    if (newState != null) {
      log.info("Channel {} is now {}.", id, newState);
      setState(newState);
    }
  }

  @Override
  public final void afterDisconnect() {
    reset();
    setState(UNSUBSCRIBED);
  }

  public abstract Class<Message> getMessageType();

  protected abstract Data getData(Message message);

  protected abstract SubscriptionState subscribe(WebSocketSession session);

  protected abstract SubscriptionState unsubscribe(WebSocketSession session);

  @Nullable
  protected abstract SubscriptionState getState(AnyWebSocketMessage message);

  protected abstract void reset();

  // Drops the terminated consumers, in place, and returns ACTIVE if any other one is, asking each consumer for its state
  // once. Unlike removeIf(), allocates nothing when it drops some. If a consumer fails, keeps those not reached yet, so
  // that none ends up in the list twice. Measured up to twice as fast as removeIf() and a second scan when it drops
  // nothing, but 13-14% slower when dropping some of 16 consumers, which happens about once per consumer.
  @GuardedBy("consumers")
  private ConsumerState getChildConsumerState() {
    int size = consumers.size();
    ConsumerState childState = IDLE;

    // The leading run of consumers that stay needs no write. Nothing has changed yet if one of them fails.
    int i = 0;
    ConsumerState consumerState = null;
    while (i < size && (consumerState = consumers.get(i).getState()) != TERMINATED) {
      if (consumerState == ACTIVE) {
        childState = ACTIVE;
      }
      i++;
    }
    int kept = i;
    try {
      while (i < size) {
        ISubscribingConsumer<Data> next = consumers.get(i);
        if (consumerState != TERMINATED) {
          if (consumerState == ACTIVE) {
            childState = ACTIVE;
          }
          consumers.set(kept++, next);
        }
        if (++i < size) {
          consumerState = consumers.get(i).getState();
        }
      }
    } finally {
      WebSocketComponentManager.compact(consumers, kept, i);
    }
    return childState;
  }

  @Nullable
  private Message tryCast(AnyWebSocketMessage message) {
    Class<Message> messageType = getMessageType();
    if (!messageType.isInstance(message)) {
      return null;
    }
    Message casted = messageType.cast(message);
    return id.accepts(casted) ? casted : null;
  }

  private void setState(SubscriptionState state) {
    synchronized (consumers) {
      this.state = state; // first, so that it also holds if a consumer throws
      // noinspection ALL
      for (int i = 0, consumersSize = consumers.size(); i < consumersSize; i++) {
        ISubscribingConsumer<Data> consumer = consumers.get(i);
        consumer.onStateChange(state);
      }
    }
  }
}
