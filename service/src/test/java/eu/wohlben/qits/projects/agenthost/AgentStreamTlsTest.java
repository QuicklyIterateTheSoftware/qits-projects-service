package eu.wohlben.qits.projects.agenthost;

import static org.junit.jupiter.api.Assertions.assertTrue;

import io.vertx.core.Context;
import io.vertx.core.Future;
import io.vertx.core.Vertx;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.http.ServerWebSocket;
import java.time.Duration;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * The two agent pipes with a slow reader over TLS and a busy event loop (qits-3605): {@link
 * DaemonStreamRoute#pipe}, the proxy's bytes to a daemon's dial-back, and {@link UpgradePipe}, the
 * daemon's bytes to a browser. Each reads slower than its source writes.
 */
class AgentStreamTlsTest {

  /**
   * What a pipe may hold between its source and the reader: its own {@link BoundedPump#IN_FLIGHT}
   * and one read, plus the small kernel buffers on both sockets, with room to spare. Without the
   * bound a pipe holds tens of megabytes here.
   */
  private static final long BOUND = 4L << 20;

  @Test
  @DisplayName("DaemonStreamRoute: a slow reader over TLS behind a busy loop holds a bounded amount")
  void theDaemonStreamHoldsABound() throws Exception {
    try (SlowTlsPipe pipe = new SlowTlsPipe()) {
      CompletableFuture<Void> piped = new CompletableFuture<>();
      int port =
          pipe.listenWebSocket(
              (ServerWebSocket remote) ->
                  pipe.connectSource(
                      (local, go) -> {
                        DaemonStreamRoute.pipe(
                            remote, new AgentTunnels.Parked("qits", local, -1, Buffer.buffer()));
                        go.run();
                        piped.complete(null);
                      }));
      assertBounded("the daemon stream", piped, () -> pipe.readSlowly(port, true, duration()));
    }
  }

  @Test
  @DisplayName("UpgradePipe: a slow browser over TLS behind a busy loop holds a bounded amount")
  void theUpgradePipeHoldsABound() throws Exception {
    try (SlowTlsPipe pipe = new SlowTlsPipe()) {
      CompletableFuture<Void> piped = new CompletableFuture<>();
      int port =
          pipe.listenTls(
              browser -> {
                Context browserContext = Vertx.currentContext();
                pipe.connectSource(
                    (daemon, go) -> {
                      UpgradePipe.marry(daemon, browserContext, () -> Future.succeededFuture(browser));
                      go.run();
                      piped.complete(null);
                    });
              });
      assertBounded("the upgrade pipe", piped, () -> pipe.readSlowly(port, false, duration()));
    }
  }

  private static Duration duration() {
    return Duration.ofSeconds(3);
  }

  private static void assertBounded(
      String what, CompletableFuture<Void> piped, Callable<SlowTlsPipe.Read> reader)
      throws Exception {
    CompletableFuture<SlowTlsPipe.Read> read =
        CompletableFuture.supplyAsync(
            () -> {
              try {
                return reader.call();
              } catch (Exception e) {
                throw new IllegalStateException(e);
              }
            });
    piped.get(10, TimeUnit.SECONDS);
    SlowTlsPipe.Read result = read.get(20, TimeUnit.SECONDS);
    assertTrue(result.received() > 1L << 20, "the reader got only " + result.received() + " bytes");
    assertTrue(
        result.maxHeld() < BOUND,
        what + " held " + result.maxHeld() + " bytes for a slow reader, over " + BOUND);
  }
}
