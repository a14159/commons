package io.contek.invoker.commons.websocket;

import javax.annotation.concurrent.Immutable;
import java.util.Objects;

@Immutable
public abstract class BaseWebSocketChannelId<M extends AnyWebSocketMessage> {

  private final String value;

  protected BaseWebSocketChannelId(String value) {
    this.value = Objects.requireNonNull(value, "value");
  }

  public final String getValue() {
    return value;
  }

  public abstract boolean accepts(M message);

  /**
   * Ids are equal when they have the same class and value. A subclass must encode any state that
   * distinguishes its ids into {@code value}.
   */
  @Override
  public final boolean equals(Object o) {
    if (this == o) return true;
    if (o == null || getClass() != o.getClass()) return false;
    BaseWebSocketChannelId<?> that = (BaseWebSocketChannelId<?>) o;
    return value.equals(that.value);
  }

  @Override
  public final int hashCode() {
    return value.hashCode();
  }

  @Override
  public final String toString() {
    return getValue();
  }
}
