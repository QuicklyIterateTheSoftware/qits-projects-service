package eu.wohlben.qits.projects.releasehost;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.sun.net.httpserver.HttpServer;
import eu.wohlben.qits.http.QitsHttpClients;
import eu.wohlben.qits.projects.control.BackingBranchMerger;
import eu.wohlben.qits.projects.control.ReleaseGitHost;
import io.opentelemetry.api.OpenTelemetry;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * <b>A {@code 421} is answered by a fresh connection, not by the same one again</b> (qits-2790).
 * qits-githost-service-rr-217's released tree was read every thirty seconds for two hours over one
 * pooled HTTP/2 connection to the public edge, which answered every read 421 after qits-githost went
 * private and never closed the connection; a restart was the only thing that opened a new one.
 *
 * <p>The stand-in here is the edge's behaviour itself: the <b>first connection</b> it sees — keyed
 * by the client's source port, kept alive by the JDK client — answers 421 on every request for as
 * long as it lives, and any other connection answers 200. Without a fresh connection the second
 * attempt rides the same socket and is misdirected again.
 */
class MisdirectedConnectionTest {

  private HttpServer server;

  /** The source port of the connection that is misdirected; set by the first request that arrives. */
  private final AtomicReference<Integer> misdirected = new AtomicReference<>();

  /** When set, every connection is misdirected: the route is wrong whichever socket asks. */
  private final AtomicBoolean everyConnection = new AtomicBoolean();

  private final AtomicInteger requests = new AtomicInteger();
  private final AtomicInteger answered421 = new AtomicInteger();
  private final Set<Integer> connections = ConcurrentHashMap.newKeySet();

  private final AtomicReference<String> okBody = new AtomicReference<>("{\"paths\":[\"pom.xml\"]}");

  private final List<Runnable> closers = new CopyOnWriteArrayList<>();

  /** Where main stands when the finalizing merge reads it. */
  private static final String MAIN_HEAD = "1111111111111111111111111111111111111111";

  @AfterEach
  void tearDown() {
    closers.forEach(Runnable::run);
    if (server != null) {
      server.stop(0);
    }
  }

  private String startServer() throws IOException {
    server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    server.createContext(
        "/",
        exchange -> {
          exchange.getRequestBody().readAllBytes();
          requests.incrementAndGet();
          int port = exchange.getRemoteAddress().getPort();
          connections.add(port);
          misdirected.compareAndSet(null, port);
          boolean wrongRoute = everyConnection.get() || misdirected.get() == port;
          int status = wrongRoute ? 421 : 200;
          byte[] bytes =
              (wrongRoute
                      ? "{\"error\":\"misdirected\",\"detail\":\"`githost` is served only by the"
                          + " private edge\"}"
                      : okBody.get())
                  .getBytes(StandardCharsets.UTF_8);
          if (wrongRoute) {
            answered421.incrementAndGet();
          }
          exchange.getResponseHeaders().add("Content-Type", "application/json");
          exchange.sendResponseHeaders(status, bytes.length);
          try (OutputStream out = exchange.getResponseBody()) {
            out.write(bytes);
          }
        });
    server.start();
    return "http://127.0.0.1:" + server.getAddress().getPort();
  }

  private HttpReleaseGitHost gitHost(String base) {
    HttpReleaseGitHost host = new HttpReleaseGitHost(QitsHttpClients.of(OpenTelemetry.noop(), null));
    host.githostUrl = Optional.of(base);
    host.bearer = () -> Optional.of("machine-token");
    closers.add(host::close);
    return host;
  }

  private HttpBackingBranchMerger merger(String base) {
    HttpBackingBranchMerger merger =
        new HttpBackingBranchMerger(QitsHttpClients.of(OpenTelemetry.noop(), null));
    merger.githostUrl = Optional.of(base);
    merger.bearer = () -> Optional.of("machine-token");
    // The head read before the merge (qits-3587) is HttpReleaseGitHost's, whose own 421 handling
    // the tree reads above cover; stubbed here so that the merge is the first request the edge
    // sees, and so the one its misdirected connection answers.
    merger.gitHost =
        new RecordingReleaseGitHost() {
          @Override
          public Answer<String> head(String repoId, String branch) {
            return Answer.of(MAIN_HEAD);
          }
        };
    closers.add(merger::close);
    return merger;
  }

  /** rr-217's read: the tree comes back, on a second connection, and the next read stays on it. */
  @Test
  void aMisdirectedTreeReadIsAnsweredOnAFreshConnection() throws Exception {
    HttpReleaseGitHost host = gitHost(startServer());

    ReleaseGitHost.Answer<List<String>> tree = host.tree("repo-1", "refs/tags/2026.1128.141813");

    assertTrue(tree.ok(), "the retry on a fresh connection read the tree: " + tree.detail());
    assertEquals(List.of("pom.xml"), tree.value());
    assertEquals(1, answered421.get(), "the misdirected connection was asked exactly once");
    assertEquals(2, connections.size(), "the retry went out on a different connection");

    ReleaseGitHost.Answer<List<String>> again = host.tree("repo-1", "refs/tags/2026.1128.141813");
    assertTrue(again.ok(), again.detail());
    assertEquals(1, answered421.get(), "the stale connection is gone, not merely skipped once");
    assertEquals(3, requests.get());
  }

  /** A route that is wrong from every socket is retried once, then is a retryable failure. */
  @Test
  void aPersistent421IsRetriedOnceThenRetryable() throws Exception {
    everyConnection.set(true);
    HttpReleaseGitHost host = gitHost(startServer());

    ReleaseGitHost.Answer<List<String>> tree = host.tree("repo-1", "refs/tags/2026.1128.141813");

    assertFalse(tree.ok());
    assertTrue(tree.retryable(), "a 421 is about the route, so asking again can change it");
    assertTrue(tree.detail().contains("421"), tree.detail());
    assertEquals(2, requests.get(), "one retry, not a loop");
  }

  /** The merge that finalizes main takes the same fresh connection. */
  @Test
  void aMisdirectedMergeIsAnsweredOnAFreshConnection() throws Exception {
    okBody.set("{\"sha\":\"merged-sha\",\"outcome\":\"fast-forward\",\"parents\":[\"p\"]}");
    HttpBackingBranchMerger merger = merger(startServer());

    BackingBranchMerger.Outcome outcome =
        merger.merge(
            "repo-1",
            "project-1",
            "the-repo",
            "refs/heads/main",
            List.of("2642f96095624b8af49b8da3061b5754533de3cc"),
            "finalize");

    assertTrue(
        outcome.result() != BackingBranchMerger.Result.UNREACHABLE,
        "the fold went through on the fresh connection: " + outcome.detail());
    assertEquals("merged-sha", outcome.sha());
    assertEquals(1, answered421.get());
    assertEquals(2, connections.size());
  }
}
