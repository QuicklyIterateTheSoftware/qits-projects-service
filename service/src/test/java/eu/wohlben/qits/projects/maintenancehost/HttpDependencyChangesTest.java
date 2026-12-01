package eu.wohlben.qits.projects.maintenancehost;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.sun.net.httpserver.HttpServer;
import eu.wohlben.qits.http.QitsHttpClients;
import eu.wohlben.qits.projects.control.DependencyChanges;
import io.opentelemetry.api.OpenTelemetry;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * {@link HttpDependencyChanges} against a local stand-in for qits-maintenance (qits-2995): the path
 * and its repeated {@code sha}, the credential, the answer read, and every failure as an answer
 * naming why, never thrown.
 */
class HttpDependencyChangesTest {

  private record Received(String path, String query, String auth) {}

  private static final String SHA_A = "a".repeat(40);
  private static final String SHA_B = "b".repeat(40);

  private HttpServer server;
  private final List<Received> received = new CopyOnWriteArrayList<>();
  private final AtomicInteger status = new AtomicInteger(200);
  private final AtomicReference<String> body = new AtomicReference<>("{}");
  private final List<HttpDependencyChanges> ports = new CopyOnWriteArrayList<>();

  @AfterEach
  void stop() {
    ports.forEach(HttpDependencyChanges::close);
    if (server != null) {
      server.stop(0);
    }
  }

  private String start() throws IOException {
    server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    server.createContext(
        "/",
        exchange -> {
          received.add(
              new Received(
                  exchange.getRequestURI().getRawPath(),
                  exchange.getRequestURI().getRawQuery(),
                  exchange.getRequestHeaders().getFirst("Authorization")));
          byte[] bytes = body.get().getBytes(StandardCharsets.UTF_8);
          exchange.sendResponseHeaders(status.get(), bytes.length == 0 ? -1 : bytes.length);
          try (OutputStream out = exchange.getResponseBody()) {
            out.write(bytes);
          }
        });
    server.start();
    return "http://127.0.0.1:" + server.getAddress().getPort();
  }

  private HttpDependencyChanges against(String base, Optional<String> authorization) {
    HttpDependencyChanges port =
        new HttpDependencyChanges(QitsHttpClients.of(OpenTelemetry.noop(), null));
    port.maintenanceUrl = Optional.ofNullable(base);
    port.bearer = () -> authorization;
    ports.add(port);
    return port;
  }

  @Test
  void theCommitsAreAskedAboutAndTheAnswerRead() throws Exception {
    String base = start();
    body.set(
        """
        {"commits":[{"sha":"%s","bumpId":"x","repository":"r","branch":"b","dependencies":[
          {"ecosystem":"maven","manifestPath":"pom.xml","name":"a:b","from":"1","to":"3",
           "upstreamRepository":"lib","versions":[
             {"version":"2","releaseRequestQualifiedId":"lib-rr-1","tickets":["qits-1"],"ticketsRead":true},
             {"version":"3","releaseRequestQualifiedId":null,"tickets":[],"ticketsRead":false}]},
          {"ecosystem":"npm","manifestPath":"package.json","name":"x","from":"1","to":"2",
           "upstreamRepository":null,"versions":[]}]}]}
        """
            .formatted(SHA_A));

    DependencyChanges.Answer answer =
        against(base, Optional.of("Bearer machine-token")).of(List.of(SHA_A, SHA_B));

    assertEquals("/maintenance/api/dependency-changes", received.get(0).path());
    assertEquals("sha=" + SHA_A + "&sha=" + SHA_B, received.get(0).query());
    assertEquals("Bearer machine-token", received.get(0).auth());
    assertEquals(
        DependencyChanges.Answer.of(
            List.of(
                new DependencyChanges.Commit(
                    SHA_A,
                    List.of(
                        new DependencyChanges.Dependency(
                            "maven", "pom.xml", "a:b", "1", "3", "lib",
                            List.of(
                                new DependencyChanges.Version(
                                    "2", "lib-rr-1", List.of("qits-1"), true),
                                new DependencyChanges.Version("3", null, List.of(), false))),
                        new DependencyChanges.Dependency(
                            "npm", "package.json", "x", "1", "2", null, List.of()))))),
        answer);
  }

  @Test
  void withoutTheBearerItAsksNobody() throws Exception {
    String base = start();

    DependencyChanges.Answer answer = against(base, Optional.empty()).of(List.of(SHA_A));

    assertFalse(answer.answered());
    assertTrue(received.isEmpty());
  }

  @Test
  void everyFailureIsAnAnswerNamingWhy() throws Exception {
    String base = start();
    status.set(503);
    assertEquals("HTTP 503", against(base, Optional.of("Bearer t")).of(List.of(SHA_A)).failure());

    status.set(200);
    body.set("not json");
    assertFalse(against(base, Optional.of("Bearer t")).of(List.of(SHA_A)).answered());

    body.set("{}");
    assertEquals(
        "the answer carries no commits array",
        against(base, Optional.of("Bearer t")).of(List.of(SHA_A)).failure());

    assertEquals(
        "no address is configured",
        against(null, Optional.of("Bearer t")).of(List.of(SHA_A)).failure());

    server.stop(0);
    server = null;
    assertFalse(against(base, Optional.of("Bearer t")).of(List.of(SHA_A)).answered());
  }
}
