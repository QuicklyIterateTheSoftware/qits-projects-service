package eu.wohlben.qits.projects.releasehost;

import java.io.IOException;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.function.Supplier;
import org.jboss.logging.Logger;

/**
 * <b>A {@code 421 Misdirected Request} is retried once on a fresh connection</b> (qits-2790), which
 * is what RFC 9110 §15.5.20 tells a client to do with one: the answer is about the connection, not
 * the request.
 *
 * <p>{@link HttpClient} pools its connections and has no way to evict one, so a pooled HTTP/2
 * connection to the wrong edge answers 421 for as long as the process lives. That is what held
 * qits-githost-service-rr-217 for two hours: qits-githost moved to the private edge (qits-2743)
 * while this service held a connection to the public one, which answered every tree read 421 and
 * never closed it; only a restart opened a new connection. So a 421 replaces the whole client — a
 * new pool, a new DNS lookup, a new connection — and sends the request once more on it. The old
 * client is {@linkplain HttpClient#shutdown() shut down gracefully}, so a request another thread
 * already has in flight on it still completes.
 *
 * <p>A second 421 is returned as it came: the caller classifies it, and the next attempt starts on
 * the fresh client anyway.
 */
final class FreshConnectionOnMisdirected {

  private static final Logger LOG = Logger.getLogger(FreshConnectionOnMisdirected.class);

  static final int MISDIRECTED = 421;

  private final Supplier<HttpClient> factory;

  private volatile HttpClient client;

  FreshConnectionOnMisdirected(Supplier<HttpClient> factory) {
    this.factory = factory;
    this.client = factory.get();
  }

  <T> HttpResponse<T> send(HttpRequest request, HttpResponse.BodyHandler<T> handler)
      throws IOException, InterruptedException {
    HttpClient used = client;
    HttpResponse<T> response = used.send(request, handler);
    if (response.statusCode() != MISDIRECTED) {
      return response;
    }
    LOG.infof(
        "%s %s answered 421 Misdirected Request; retrying it once on a fresh connection",
        request.method(), request.uri().getPath());
    return renew(used).send(request, handler);
  }

  /** Replace {@code stale} with a fresh client, unless another thread already has. */
  private synchronized HttpClient renew(HttpClient stale) {
    if (client == stale) {
      client = factory.get();
      stale.shutdown();
    }
    return client;
  }

  /** Shut the current client down with its bean (qits-1149). */
  void shutdownNow() {
    client.shutdownNow();
  }
}
