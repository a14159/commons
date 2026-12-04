package io.contek.invoker.commons.websocket;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import javax.annotation.concurrent.NotThreadSafe;
import java.util.ArrayList;
import java.util.List;

import static io.contek.invoker.commons.websocket.ConsumerState.*;

@NotThreadSafe
final class WebSocketComponentManager {

  private static final Logger log = LogManager.getLogger(WebSocketComponentManager.class);

  private final List<IWebSocketComponent> active = new ArrayList<>(16);
  private final List<IWebSocketComponent> idle = new ArrayList<>(16);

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

  void attach(IWebSocketComponent component) {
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

  // Moves each component to the list of its state and drops the terminated ones, in place, asking each component for
  // its state once: the ones it activates are not checked again. Unregisters the dropped ones from the parser. If a
  // component or the parser fails, keeps those not reached yet, so that none ends up in both lists and a terminated one
  // stays for the next refresh to unregister.
  void refresh(IWebSocketMessageParser parser) {
    int activeSize = active.size();

    // The leading run of components that stay needs no write. Nothing has changed yet if one of them fails.
    int idleSize = idle.size();
    int i = 0;
    ConsumerState state = null;
    while (i < idleSize && (state = idle.get(i).getState()) == IDLE) {
      i++;
    }
    int kept = i;
    try {
      while (i < idleSize) {
        IWebSocketComponent next = idle.get(i);
        switch (state) {
          case ACTIVE -> active.add(next);
          case TERMINATED -> parser.unregister(next);
          default -> idle.set(kept++, next);
        }
        if (++i < idleSize) {
          state = idle.get(i).getState();
        }
      }
    } finally {
      compact(idle, kept, i);
    }

    i = 0;
    while (i < activeSize && (state = active.get(i).getState()) == ACTIVE) {
      i++;
    }
    kept = i;
    try {
      while (i < activeSize) {
        IWebSocketComponent next = active.get(i);
        switch (state) {
          case IDLE -> idle.add(next);
          case TERMINATED -> parser.unregister(next);
          default -> active.set(kept++, next);
        }
        if (++i < activeSize) {
          state = active.get(i).getState();
        }
      }
    } finally {
      compact(active, kept, i); // also moves up the ones just activated
    }
  }

  // Keeps the first kept elements and those from index from on, in order, and drops the ones in between. Allocates
  // nothing: shrinks from the end, which moves no element. Also used by BaseWebSocketChannel for its consumers.
  static <T> void compact(List<T> elements, int kept, int from) {
    if (kept == from) {
      return;
    }
    int size = elements.size();
    for (int i = from; i < size; i++) {
      elements.set(kept++, elements.get(i));
    }
    // noinspection ListRemoveInLoop: subList(...).clear() would allocate
    for (int i = size - 1; i >= kept; i--) {
      elements.remove(i);
    }
  }

  /**
   * Removes the channels without consumers, which attach again when one is added. Removes each one once unregistered
   * from the parser: if that fails, it stays for the next heartbeat to detach again.
   */
  void detachUnused(BaseWebSocketApi api, IWebSocketMessageParser parser) {
    for (int i = idle.size() - 1; i >= 0; i--) {
      if (idle.get(i) instanceof BaseWebSocketChannel<?, ?, ?> channel && channel.detach(api)) {
        parser.unregister(channel);
        idle.remove(i);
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

  void afterDisconnect(IWebSocketMessageParser parser) {
    afterDisconnect(active, parser);
    afterDisconnect(idle, parser);
  }

  // Every component has to hear of it, or it would not subscribe again: iterates over a copy, as callbacks may attach
  // or detach components, and goes on after a failed one. Drops the terminated ones once unregistered from the parser:
  // if that fails, one stays for the next refresh to unregister.
  private static void afterDisconnect(List<IWebSocketComponent> components, IWebSocketMessageParser parser) {
    for (IWebSocketComponent component : List.copyOf(components)) {
      try {
        component.afterDisconnect();
        if (component.getState() == TERMINATED) {
          parser.unregister(component);
          components.removeIf(next -> next == component);
        }
      } catch (RuntimeException | Error e) {
        log.error("Component {} failed to handle the disconnect.", component, e);
      }
    }
  }
}
