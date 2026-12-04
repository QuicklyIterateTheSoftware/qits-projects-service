package eu.wohlben.qits.projects.wiring;

import eu.wohlben.qits.http.QitsHttpClients;
import eu.wohlben.qits.projects.control.GitHostBearer;
import eu.wohlben.qits.projects.control.GitHostToggles;
import jakarta.annotation.PreDestroy;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongSupplier;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.jboss.logging.Logger;

/**
 * The shipped {@link GitHostToggles}: {@code GET <qits.toggles.url>/toggles/api/toggle/<slug>/boolean}
 * with the service's {@code qits} bearer, the one it already sends qits-githost (qits-3142).
 *
 * <p>Off is today: an unset {@code qits.toggles.url}, a missing bearer, a non-200, a body other
 * than {@code true}, or a call that fails or takes longer than {@link #TIMEOUT} all answer false. A
 * failure logs at WARN, at most once a minute. An answer is kept for {@link #CACHE} only, so a flip
 * back takes effect at once.
 *
 * <p>Temporary: goes with the githost toggles, qits-3168.
 */
@ApplicationScoped
public class HttpGitHostToggles implements GitHostToggles {

  private static final Logger LOG = Logger.getLogger(HttpGitHostToggles.class);

  static final Duration TIMEOUT = Duration.ofSeconds(2);
  static final Duration CACHE = Duration.ofSeconds(5);
  private static final long WARN_EVERY_NANOS = Duration.ofMinutes(1).toNanos();

  private record Cached(boolean value, long until) {}

  private final HttpClient client;
  private final Map<String, Cached> cache = new ConcurrentHashMap<>();
  private final AtomicLong lastWarn = new AtomicLong(Long.MIN_VALUE);
  LongSupplier clock = System::nanoTime;

  /** qits-toggles: scheme, host and port, no path. Unset (dev, test) reads every toggle as off. */
  @ConfigProperty(name = "qits.toggles.url")
  Optional<String> togglesUrl = Optional.empty();

  @Inject GitHostBearer bearer;

  @Inject
  public HttpGitHostToggles(QitsHttpClients clients) {
    this.client = clients.wrap(HttpClient.newBuilder().connectTimeout(TIMEOUT).build());
  }

  @PreDestroy
  void close() {
    client.shutdownNow();
  }

  @Override
  public boolean on(String slug) {
    Optional<String> base = togglesUrl.map(String::trim).filter(url -> !url.isEmpty());
    if (base.isEmpty()) {
      return false;
    }
    long now = clock.getAsLong();
    Cached cached = cache.get(slug);
    if (cached != null && now - cached.until() < 0) {
      return cached.value();
    }
    boolean value = ask(base.get(), slug);
    cache.put(slug, new Cached(value, now + CACHE.toNanos()));
    return value;
  }

  private boolean ask(String base, String slug) {
    Optional<String> token = bearer == null ? Optional.empty() : bearer.token();
    if (token.isEmpty()) {
      warn(slug, "no machine bearer");
      return false;
    }
    String root = base.endsWith("/") ? base.substring(0, base.length() - 1) : base;
    try {
      HttpResponse<String> response =
          client.send(
              HttpRequest.newBuilder(
                      URI.create(root + "/toggles/api/toggle/" + slug + "/boolean"))
                  .timeout(TIMEOUT)
                  .header("Accept", "application/json")
                  .header("Authorization", "Bearer " + token.get())
                  .GET()
                  .build(),
              HttpResponse.BodyHandlers.ofString());
      if (response.statusCode() != 200) {
        warn(slug, "qits-toggles answered " + response.statusCode());
        return false;
      }
      return "true".equals(response.body() == null ? "" : response.body().trim());
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      warn(slug, "interrupted");
      return false;
    } catch (Exception e) {
      warn(slug, e.toString());
      return false;
    }
  }

  private void warn(String slug, String why) {
    long now = clock.getAsLong();
    long last = lastWarn.get();
    if (last != Long.MIN_VALUE && now - last < WARN_EVERY_NANOS) {
      return;
    }
    if (lastWarn.compareAndSet(last, now)) {
      LOG.warnf("Could not read toggle %s (%s); using the Java githost", slug, why);
    }
  }
}
