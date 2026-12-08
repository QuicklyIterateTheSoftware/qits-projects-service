package eu.wohlben.qits.projects.ingress;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.vertx.core.http.HttpClient;
import io.vertx.core.http.HttpClientOptions;
import io.vertx.core.http.HttpClientResponse;
import io.vertx.core.http.HttpMethod;
import io.vertx.core.http.RequestOptions;
import io.vertx.core.http.UpgradeRejectedException;
import io.vertx.core.http.WebSocket;
import io.vertx.core.http.WebSocketClient;
import io.vertx.core.http.WebSocketClientOptions;
import io.vertx.core.http.WebSocketConnectOptions;
import java.net.URL;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;

/**
 * qits-projects' callers through the gate (qits-3260), on 8080 (where the edge and the wire alias
 * land) and on 443 (where they land after the cutover), each in the credential form its code sends:
 *
 * <ul>
 *   <li>Every project container's qits-projects-daemon: the control socket ({@code
 *       /projects/daemon/{projectId}}) with a minted {@code qits:system} JWT, or, on a
 *       runner-placed desk, its project {@code qits_tok_}; and the dial-back stream ({@code
 *       /projects/daemon/stream/{nonce}}) with the same bearer.
 *   <li>A person's terminal for a repository sign-in ({@code
 *       /projects/api/repositories/{id}/remote-login}): behind the edge with {@code Authorization};
 *       directly with the subprotocols {@code qits.bearer, <JWT>}.
 *   <li>The landing app: a person's JWT with CORS, the project event stream (SSE) included, and the
 *       container proxy ({@code /projects/container/…}).
 *   <li>qits-workspaces, qits-ci, qits-maintenance, qits-orchestrator, qits-artifacts' gc,
 *       qits-agents, qits-deployments, qits-system, qits-mirror's nodes and qits-bootstrap (wire
 *       alias): their client-credentials JWT ({@code qits:system}); the bootstrap's junk-bearer
 *       probe still gets its 401.
 *   <li>The {@code qits} CLI and its MCP service: a person's JWT, or a {@code qits_tok_}.
 *   <li>A signed-in browser on swagger-ui ({@code api-docs}), with the {@code qits-session} cookie.
 *   <li>The deployer's and the bootstrap's probe: health, with no credential.
 * </ul>
 */
@QuarkusTest
@TestProfile(DirectIngressProfile.class)
class IngressCallersTest extends IngressCallers {

  private static final String API = "/projects/api";

  private static final String PROJECT = "00000000-0000-4000-8000-00000000f00d";

  /** A handshake's outcome: 101 and the selected subprotocol, or the refusal's status. */
  record Upgrade(int status, String subProtocol) {}

  private Upgrade upgrade(
      boolean ssl, String path, Map<String, String> headers, List<String> subProtocols)
      throws Exception {
    WebSocketClient client =
        vertx.createWebSocketClient(
            new WebSocketClientOptions().setSsl(ssl).setTrustAll(true).setVerifyHost(false));
    try {
      URL base = ssl ? tls : plain;
      WebSocketConnectOptions options =
          new WebSocketConnectOptions()
              .setHost(base.getHost())
              .setPort(base.getPort())
              .setSsl(ssl)
              .setURI(path)
              // A machine sends no Origin; a page names its own in the headers.
              .setAllowOriginHeader(headers.containsKey("Origin"))
              .setSubProtocols(subProtocols);
      // The name the caller dials, as the Host header; the socket goes to the test server.
      options.addHeader("Host", HOST);
      headers.forEach(options::addHeader);
      try {
        WebSocket socket =
            client
                .connect(options)
                .toCompletionStage()
                .toCompletableFuture()
                .get(20, TimeUnit.SECONDS);
        String selected = socket.subProtocol();
        socket.close();
        return new Upgrade(101, selected);
      } catch (ExecutionException e) {
        if (e.getCause() instanceof UpgradeRejectedException rejected) {
          return new Upgrade(rejected.getStatus(), null);
        }
        throw e;
      }
    } finally {
      client.close();
    }
  }

  /** An SSE request's status and content type; the stream is closed once the head arrives. */
  private String[] streamHead(boolean ssl, String path, Map<String, String> headers)
      throws Exception {
    HttpClient client =
        vertx.createHttpClient(
            new HttpClientOptions().setSsl(ssl).setTrustAll(true).setVerifyHost(false));
    try {
      URL base = ssl ? tls : plain;
      RequestOptions options =
          new RequestOptions()
              .setMethod(HttpMethod.GET)
              .setHost(base.getHost())
              .setPort(base.getPort())
              .setURI(path)
              .putHeader("Host", HOST)
              .putHeader("Accept", "text/event-stream");
      headers.forEach(options::putHeader);
      HttpClientResponse response =
          client
              .request(options)
              .compose(request -> request.send())
              .toCompletionStage()
              .toCompletableFuture()
              .get(20, TimeUnit.SECONDS);
      String type = response.getHeader("Content-Type");
      response.request().connection().close();
      return new String[] {String.valueOf(response.statusCode()), type};
    } finally {
      client.close();
    }
  }

  private static void routeAnswered(int status, boolean ssl, String what) {
    assertNotEquals(401, status, port(ssl) + " " + what);
    assertNotEquals(403, status, port(ssl) + " " + what);
  }

  @Test
  void aProjectDaemonOpensItsControlSocket() throws Exception {
    stubIntrospection("qits:agent");
    String socket = "/projects/daemon/" + PROJECT;
    for (boolean ssl : PORTS) {
      // A project container's daemon: the qits:system JWT its own client mints.
      assertEquals(101, upgrade(ssl, socket, bearer(jwt("qits:system")), List.of()).status());
      // A runner-placed desk: its project qits_tok_, introspected by the gate. The socket's own
      // check then holds a tok- subject to the project's bound desk (403), never the gate (401).
      int desk = upgrade(ssl, socket, bearer("qits_tok_desk-0001"), List.of()).status();
      assertTrue(Set.of(101, 403).contains(desk), port(ssl) + ": " + desk);
      assertEquals(401, upgrade(ssl, socket, Map.of(), List.of()).status(), port(ssl));
    }
  }

  @Test
  void aDaemonsDialBackReachesTheStreamRoute() throws Exception {
    String stream = "/projects/daemon/stream/no-such-nonce";
    for (boolean ssl : PORTS) {
      // An unknown nonce: the route's own bare 404, so the bearer passed the gate.
      assertEquals(
          404, upgrade(ssl, stream, bearer(jwt("qits:system")), List.of()).status(), port(ssl));
    }
  }

  @Test
  void theSignInTerminalOpensBehindTheEdgeAndDirectly() throws Exception {
    String terminal = API + "/repositories/no-such-repo/remote-login";
    for (boolean ssl : PORTS) {
      Upgrade edge =
          upgrade(ssl, terminal, with(bearer(jwt("qits:admin")), "Origin", LANDING), List.of());
      assertEquals(101, edge.status(), port(ssl));
      Upgrade direct =
          upgrade(
              ssl, terminal, headers("Origin", LANDING), List.of("qits.bearer", jwt("qits:admin")));
      assertEquals(101, direct.status(), port(ssl));
      assertEquals("qits.bearer", direct.subProtocol(), port(ssl));
      // A machine may not push as a person: the role check still refuses it.
      assertEquals(
          403, upgrade(ssl, terminal, bearer(jwt("qits:system")), List.of()).status(), port(ssl));
      assertEquals(401, upgrade(ssl, terminal, Map.of(), List.of()).status(), port(ssl));
    }
  }

  @Test
  void theLandingPageFollowsAProjectsEventStream() throws Exception {
    String events = API + "/projects/" + PROJECT + "/events";
    for (boolean ssl : PORTS) {
      String[] head = streamHead(ssl, events, with(bearer(jwt("qits:admin")), "Origin", LANDING));
      routeAnswered(Integer.parseInt(head[0]), ssl, "events");
      if ("200".equals(head[0])) {
        assertTrue(head[1].startsWith("text/event-stream"), head[1]);
      }
      assertEquals("401", streamHead(ssl, events, Map.of())[0], port(ssl));
    }
  }

  @Test
  void theContainerProxyReachesItsRoute() throws Exception {
    String proxy = "/projects/container/" + PROJECT + "/";
    for (boolean ssl : PORTS) {
      Answer answer = send(ssl, HttpMethod.GET, proxy, bearer(jwt("qits:admin")));
      routeAnswered(answer.status(), ssl, answer.text());
      assertEquals(401, send(ssl, HttpMethod.GET, proxy, Map.of()).status(), port(ssl));
    }
  }

  @Test
  void thePeerServicesReadWithTheirJwts() throws Exception {
    Map<String, String> peer = bearer(jwt("qits:system"));
    for (boolean ssl : PORTS) {
      for (String path : new String[] {"/projects", "/repositories", "/pins"}) {
        Answer answer = send(ssl, HttpMethod.GET, API + path, peer);
        assertEquals(200, answer.status(), port(ssl) + " " + path + ": " + answer.text());
      }
      assertEquals(
          401,
          send(ssl, HttpMethod.GET, API + "/projects", bearer("not-a-token")).status(),
          port(ssl));
    }
  }

  @Test
  void theLandingPageReadsWithAPersonsJwt() throws Exception {
    for (boolean ssl : PORTS) {
      Answer preflight =
          send(
              ssl,
              HttpMethod.OPTIONS,
              API + "/projects",
              headers(
                  "Origin", LANDING,
                  "Access-Control-Request-Method", "GET",
                  "Access-Control-Request-Headers", "authorization"));
      assertEquals(204, preflight.status(), port(ssl));
      Answer read =
          send(
              ssl,
              HttpMethod.GET,
              API + "/projects",
              with(bearer(jwt("qits:admin")), "Origin", LANDING));
      assertEquals(200, read.status(), port(ssl) + ": " + read.text());
      assertEquals(LANDING, read.headers().get("Access-Control-Allow-Origin"), port(ssl));
    }
  }

  @Test
  void theCliReadsWithACommissionedToken() throws Exception {
    stubIntrospection("qits:agent");
    for (boolean ssl : PORTS) {
      Answer read = send(ssl, HttpMethod.GET, API + "/projects", bearer("qits_tok_agent-0001"));
      assertEquals(200, read.status(), port(ssl) + ": " + read.text());
    }
  }

  @Test
  void aSignedInBrowserReadsSwaggerWithItsCookie() throws Exception {
    stubSession();
    for (boolean ssl : PORTS) {
      Map<String, String> cookie = headers("Cookie", SESSION);
      assertEquals(200, send(ssl, HttpMethod.GET, "/projects/q/openapi", cookie).status());
      assertEquals(200, send(ssl, HttpMethod.GET, "/projects/q/swagger-ui/", cookie).status());
      assertEquals(401, send(ssl, HttpMethod.GET, API + "/projects", cookie).status(), port(ssl));
    }
  }

  @Test
  void onlyHealthIsAnonymous() throws Exception {
    for (boolean ssl : PORTS) {
      assertEquals(
          200, send(ssl, HttpMethod.GET, "/projects/q/health/ready", Map.of()).status(), port(ssl));
      assertEquals(401, send(ssl, HttpMethod.GET, API + "/projects", Map.of()).status(), port(ssl));
    }
  }

  @Test
  void aTlsRequestForAnotherNameIs421() throws Exception {
    assertEquals(
        421,
        send(
                true,
                HttpMethod.GET,
                "/projects/q/health/ready",
                Map.of(),
                null,
                "mirror.qits.example.test")
            .status());
  }
}
