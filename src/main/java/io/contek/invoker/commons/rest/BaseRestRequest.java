package io.contek.invoker.commons.rest;

import io.contek.invoker.commons.actor.IActor;
import io.contek.invoker.commons.actor.RequestContext;
import io.contek.invoker.commons.actor.http.AnyHttpException;
import io.contek.invoker.commons.actor.http.HttpInterruptedException;
import io.contek.invoker.security.ICredential;

import javax.annotation.concurrent.NotThreadSafe;

@NotThreadSafe
public abstract class BaseRestRequest<R> {

  private final String requestName = getClass().getSimpleName();
  private final IActor actor;

  protected BaseRestRequest(IActor actor) {
    this.actor = actor;
  }

  public final R submit() throws AnyHttpException {
    RestCall call = createCall(actor.getCredential());

    try (RequestContext context = actor.getRequestContext(requestName)) {
      RestResponse response = call.submit(context.getClient());
      Class<R> responseType = getResponseType();
      R result = response.getAs(responseType);
      if (result == null) {
        throw new RestParsingException(
            response.getCode(),
            response,
            responseType,
            new IllegalStateException("REST response body is empty or null"));
      }
      checkResult(result, response);
      return result;
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new HttpInterruptedException(e);
    }
  }

  protected abstract RestCall createCall(ICredential credential);

  protected abstract Class<R> getResponseType();

  protected abstract void checkResult(R result, RestResponse response) throws AnyHttpException;
}
