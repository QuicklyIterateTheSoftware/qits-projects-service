package eu.wohlben.qits.projects.maintenancehost;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import eu.wohlben.qits.http.QitsHttpClients;
import eu.wohlben.qits.projects.control.DependencyChanges;
import io.quarkus.arc.DefaultBean;
import jakarta.annotation.PreDestroy;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.stream.Collectors;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.jboss.logging.Logger;

/**
 * The shipped {@link DependencyChanges}: one GET against qits-maintenance (qits-2995, epic
 * qits-2913), on the address and the credential {@link HttpReleaseRequestAutomations} uses — {@code
 * qits.projects.release-requests.maintenance-url} and the {@link MaintenanceBearer} alone, failing
 * closed with no bearer.
 *
 * <pre>
 *   GET {maintenance-url}/maintenance/api/dependency-changes?sha=&lt;sha&gt;&amp;sha=&lt;sha&gt;
 *   -&gt; 200 {"commits": [{"sha", "dependencies": [{"ecosystem", "manifestPath", "name", "from",
 *            "to", "upstreamRepository", "versions": [{"version", "releaseRequestQualifiedId",
 *            "tickets": [], "ticketsRead"}]}]}]}
 * </pre>
 *
 * <p>A person's page waits on it, so the bounds are short. Every failure — no address, no bearer,
 * an unreachable or refusing far side, a timeout, a body that will not parse — is one WARN and an
 * {@link DependencyChanges.Answer#failed} naming the reason; nothing here throws. {@code readTree},
 * never a bound record, and an instance {@link HttpClient}, for {@link HttpDownstreamComponents}'
 * native-image reasons.
 */
@ApplicationScoped
@DefaultBean
public class HttpDependencyChanges implements DependencyChanges {

  private static final Logger LOG = Logger.getLogger(HttpDependencyChanges.class);

  private static final ObjectMapper MAPPER = new ObjectMapper();

  static final String PATH = "/maintenance/api/dependency-changes";

  private static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(2);

  /** The bound on one exchange; a person's release-request page waits on it. */
  private static final Duration REQUEST_TIMEOUT = Duration.ofSeconds(5);

  private final HttpClient client;

  @ConfigProperty(name = "qits.projects.release-requests.maintenance-url")
  Optional<String> maintenanceUrl;

  @Inject MaintenanceBearer bearer;

  @Inject
  public HttpDependencyChanges(QitsHttpClients clients) {
    this.client = clients.wrap(HttpClient.newBuilder().connectTimeout(CONNECT_TIMEOUT).build());
  }

  @PreDestroy
  void close() {
    client.shutdownNow();
  }

  @Override
  public Answer of(List<String> shas) {
    if (shas == null || shas.isEmpty()) {
      return Answer.of(List.of());
    }
    if (maintenanceUrl.isEmpty() || maintenanceUrl.get().isBlank()) {
      return failed("no address is configured");
    }
    JsonNode body;
    try {
      String query =
          shas.stream()
              .map(sha -> "sha=" + URLEncoder.encode(sha, StandardCharsets.UTF_8))
              .collect(Collectors.joining("&"));
      HttpRequest.Builder builder =
          HttpRequest.newBuilder(URI.create(maintenanceUrl.get() + PATH + "?" + query))
              .timeout(REQUEST_TIMEOUT)
              .header("Accept", "application/json")
              .GET();
      Optional<String> authorization = bearer.authorization();
      if (authorization.isEmpty()) {
        LOG.warnf("Could not read the dependency changes: %s", MaintenanceBearer.MISSING);
        return Answer.failed("no machine bearer to present");
      }
      builder.header("Authorization", authorization.get());
      HttpResponse<String> response =
          client.send(builder.build(), HttpResponse.BodyHandlers.ofString());
      if (response.statusCode() / 100 != 2) {
        return failed("HTTP " + response.statusCode());
      }
      body = MAPPER.readTree(response.body());
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      return failed("interrupted");
    } catch (Exception e) {
      return failed(e.toString());
    }
    JsonNode commits = body == null ? null : body.get("commits");
    if (commits == null || !commits.isArray()) {
      return failed("the answer carries no commits array");
    }
    List<Commit> out = new ArrayList<>();
    for (JsonNode commit : commits) {
      String sha = text(commit, "sha");
      if (sha == null) {
        return failed("a commit names no sha");
      }
      List<Dependency> dependencies = new ArrayList<>();
      for (JsonNode dependency : array(commit, "dependencies")) {
        List<Version> versions = new ArrayList<>();
        for (JsonNode version : array(dependency, "versions")) {
          List<String> tickets = new ArrayList<>();
          for (JsonNode ticket : array(version, "tickets")) {
            if (ticket.isTextual() && !ticket.asText().isBlank()) {
              tickets.add(ticket.asText());
            }
          }
          JsonNode read = version.get("ticketsRead");
          versions.add(
              new Version(
                  text(version, "version"),
                  text(version, "releaseRequestQualifiedId"),
                  tickets,
                  read != null && read.asBoolean(false)));
        }
        dependencies.add(
            new Dependency(
                text(dependency, "ecosystem"),
                text(dependency, "manifestPath"),
                text(dependency, "name"),
                text(dependency, "from"),
                text(dependency, "to"),
                text(dependency, "upstreamRepository"),
                versions));
      }
      out.add(new Commit(sha, dependencies));
    }
    return Answer.of(out);
  }

  private static Iterable<JsonNode> array(JsonNode node, String field) {
    JsonNode value = node == null ? null : node.get(field);
    return value != null && value.isArray() ? value : List.of();
  }

  private static String text(JsonNode node, String field) {
    JsonNode value = node == null ? null : node.get(field);
    return value != null && value.isTextual() && !value.asText().isBlank() ? value.asText() : null;
  }

  private static Answer failed(String reason) {
    LOG.warnf("Could not read the dependency changes from qits-maintenance: %s", reason);
    return Answer.failed(reason);
  }
}
