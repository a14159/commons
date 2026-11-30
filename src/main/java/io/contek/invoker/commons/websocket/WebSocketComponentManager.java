package io.contek.invoker.commons.websocket;

import is.fm.util.TinyBitSet;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import javax.annotation.concurrent.NotThreadSafe;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Predicate;

import static io.contek.invoker.commons.websocket.ConsumerState.TERMINATED;

@NotThreadSafe
final class WebSocketComponentManager {

  private static final Logger log = LogManager.getLogger(WebSocketComponentManager.class);

  private static final int MAX_COMPONENTS = 63; // refresh() uses a bit set

  private final List<IWebSocketComponent> active = new ArrayList<>(16);
  private final List<IWebSocketComponent> idle = new ArrayList<>(16);


  private static final class ComponentFilterPredicate implements Predicate<IWebSocketComponent> {
    private int idx = 0;
    private long bitSet;

    public void init(long bitSet) {
      idx = 0;
      this.bitSet = bitSet;
    }

    @Override
    public boolean test(IWebSocketComponent iWebSocketComponent) {
      return TinyBitSet.isSet(bitSet, idx++);
    }
  }

  private final ComponentFilterPredicate removePredicate = new ComponentFilterPredicate();

  boolean contains(IWebSocketComponent component) {
    return contains(active, component) || contains(idle, component);
  }

  // By identity, as distinct components may be equal.
  private static boolean contains(List<IWebSocketComponent> components, IWebSocketComponent component) {
    for (int i = 0, size = components.size(); i < size; i++) {
      if (components.get(i) == component) {
        return true;
      }
    }
    return false;
  }

  boolean isFull() {
    return active.size() + idle.size() >= MAX_COMPONENTS;
  }

  void attach(IWebSocketComponent component) {
    if (isFull())
      throw new IllegalStateException("Too many components added to a ComponentManager");
    switch (component.getState()) {
      case ACTIVE -> active.add(component);
      case IDLE -> idle.add(component);
      default -> throw new IllegalStateException(component.getState().name());
    }
  }

  void remove(IWebSocketComponent component) {
    if (!active.removeIf(next -> next == component)) {
      idle.removeIf(next -> next == component);
    }
  }

  void refresh() {
    long toRemoveIdle = 0;
    boolean somethingChanged = false;
    for (int i = 0, idleSize = idle.size(); i < idleSize; i++) {
      IWebSocketComponent next = idle.get(i);
      switch (next.getState()) {
        case ACTIVE:
          active.add(next);
        case TERMINATED:
          toRemoveIdle = TinyBitSet.set(toRemoveIdle, i);
          somethingChanged = true;
      }
    }
    if (somethingChanged) {
      removePredicate.init(toRemoveIdle);
      idle.removeIf(removePredicate);
    }
    long toRemoveActive = 0;
    somethingChanged = false;
    for (int i = 0, activeSize = active.size(); i < activeSize; i++) {
      IWebSocketComponent next = active.get(i);
      switch (next.getState()) {
        case IDLE:
          idle.add(next);
        case TERMINATED:
          toRemoveActive = TinyBitSet.set(toRemoveActive, i);
          somethingChanged = true;
      }
    }
    if (somethingChanged) {
      removePredicate.init(toRemoveActive);
      active.removeIf(removePredicate);
    }
  }

  /** Removes the channels without consumers, which attach again when one is added. */
  void detachUnused(BaseWebSocketApi api, IWebSocketMessageParser parser) {
    for (int i = idle.size() - 1; i >= 0; i--) {
      if (idle.get(i) instanceof BaseWebSocketChannel<?, ?, ?> channel && channel.detach(api)) {
        idle.remove(i);
        parser.unregister(channel);
      }
    }
  }

  void heartbeat(WebSocketSession session) {
      // noinspection ALL
      for (int i = 0, activeSize = active.size(); i < activeSize; i++) {
          IWebSocketComponent c = active.get(i);
          c.heartbeat(session);
      }
  }

  boolean hasActiveComponent() {
    return !active.isEmpty();
  }

  boolean hasComponent() {
    return !active.isEmpty() || !idle.isEmpty();
  }

  void onMessage(AnyWebSocketMessage message, WebSocketSession session) {
      // noinspection ALL
      for (int i = 0, activeSize = active.size(); i < activeSize; i++) {
          IWebSocketComponent component = active.get(i);
          component.onMessage(message, session);
      }
  }

  void afterDisconnect() {
    afterDisconnect(active);
    afterDisconnect(idle);
  }

  // Every component has to hear of it, or it would not subscribe again: iterates over a copy, as callbacks may attach
  // or detach components, and goes on after a failed one.
  private static void afterDisconnect(List<IWebSocketComponent> components) {
    for (IWebSocketComponent component : List.copyOf(components)) {
      try {
        component.afterDisconnect();
        if (component.getState() == TERMINATED) {
          components.removeIf(next -> next == component);
        }
      } catch (RuntimeException | Error e) {
        log.error("Component {} failed to handle the disconnect.", component, e);
      }
    }
  }
}
