package eu.wohlben.qits.projects.idphost;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import eu.wohlben.qits.http.QitsHttpClients;
import eu.wohlben.qits.projects.bus.UserNames;
import eu.wohlben.qits.projects.targethost.SystemBearer;
import jakarta.annotation.PreDestroy;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.jboss.logging.Logger;

/**
 * Principal to username, the epic qits-2909 resolver (qits-2952): one small copy in each publisher
 * rather than a shared library, so each keeps its own pact against qits-idp.
 *
 * <ul>
 *   <li><b>A person</b> (a UUID principal, their account id) is looked up in qits-idp's {@code
 *       listUserSubjects}, {@code GET /idp/api/user-subjects}, with this service's own {@code
 *       qits:system} bearer ({@link SystemBearer}; qits-2999 admits it). The whole list is kept for
 *       {@link #FRESH}: a rename shows within minutes, and an announcement costs no call while the
 *       list is fresh.
 *   <li><b>Anything else</b> ({@code tok-…}, a service's own name) is already readable and is
 *       answered unchanged; qits-idp has no account for it.
 *   <li><b>On failure</b> (qits-idp unreachable or refusing, no bearer) the last list read is used
 *       if there is one, else the name is empty and the event goes out without it. qits-idp is
 *       asked at most once per {@link #RETRY_AFTER} on a miss, so an unknown principal or an outage
 *       does not turn every announcement into a call.
 * </ul>
 */
@ApplicationScoped
public class IdpUserNames implements UserNames {

  static final Duration FRESH = Duration.ofMinutes(10);

  static final Duration RETRY_AFTER = Duration.ofSeconds(30);

  private static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(2);

  private static final Duration REQUEST_TIMEOUT = Duration.ofSeconds(5);

  private static final Logger LOG = Logger.getLogger(IdpUserNames.class);

  private final HttpClient client;

  @Inject ObjectMapper objectMapper;

  @Inject SystemBearer bearer;

  @ConfigProperty(name = "quarkus.oidc-client.qits.auth-server-url")
  String authServerUrl;

  Clock clock = Clock.systemUTC();

  private volatile Map<String, String> names = Map.of();

  private volatile Instant readAt;

  private Instant askedAt;

  @Inject
  public IdpUserNames(QitsHttpClients clients) {
    this.client = clients.wrap(HttpClient.newBuilder().connectTimeout(CONNECT_TIMEOUT).build());
  }

  @PreDestroy
  void close() {
    client.shutdownNow();
  }

  @Override
  public Optional<String> of(String principal) {
    if (principal == null || principal.isBlank()) {
      return Optional.empty();
    }
    if (!isUuid(principal)) {
      return Optional.of(principal);
    }
    String known = names.get(principal);
    if (known == null || !fresh()) {
      refresh();
      known = names.get(principal);
    }
    return Optional.ofNullable(known);
  }

  private boolean fresh() {
    Instant at = readAt;
    return at != null && clock.instant().isBefore(at.plus(FRESH));
  }

  private synchronized void refresh() {
    Instant now = clock.instant();
    if (askedAt != null && now.isBefore(askedAt.plus(RETRY_AFTER))) {
      return;
    }
    askedAt = now;
    try {
      Optional<String> authorization = bearer.authorization();
      if (authorization.isEmpty()) {
        LOG.debug("no qits bearer (the client is off): people's names are left out of events");
        return;
      }
      HttpResponse<String> response =
          client.send(
              HttpRequest.newBuilder(URI.create(stripSlash(authServerUrl) + "/api/user-subjects"))
                  .header("Authorization", authorization.get())
                  .header("Accept", "application/json")
                  .timeout(REQUEST_TIMEOUT)
                  .GET()
                  .build(),
              HttpResponse.BodyHandlers.ofString());
      if (response.statusCode() != 200) {
        LOG.warnf(
            "qits-idp answered %d listing user subjects; people's names are left out of events",
            response.statusCode());
        return;
      }
      Map<String, String> read = new HashMap<>();
      JsonNode listed = objectMapper.readTree(response.body());
      if (listed != null && listed.isArray()) {
        for (JsonNode subject : listed) {
          String id = subject.path("subject").asText(null);
          String username = subject.path("username").asText(null);
          if (id != null && username != null) {
            read.put(id, username);
          }
        }
      }
      names = Map.copyOf(read);
      readAt = now;
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
    } catch (Exception failed) {
      LOG.warnf(
          "qits-idp's user subjects could not be read; people's names are left out of events: %s",
          failed.toString());
    }
  }

  private static String stripSlash(String url) {
    return url.endsWith("/") ? url.substring(0, url.length() - 1) : url;
  }

  private static boolean isUuid(String principal) {
    if (principal.length() != 36) {
      return false;
    }
    try {
      UUID.fromString(principal);
      return true;
    } catch (IllegalArgumentException notOne) {
      return false;
    }
  }
}
