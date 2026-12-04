package eu.wohlben.qits.projects.wiring;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.sun.net.httpserver.HttpServer;
import eu.wohlben.qits.http.QitsHttpClients;
import io.opentelemetry.api.OpenTelemetry;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/** The githost toggle reader of qits-3142 (removed with qits-3168): off is today, whatever fails. */
class HttpGitHostTogglesTest {

  private HttpServer server;
  private final List<String> received = new CopyOnWriteArrayList<>();
  private final AtomicInteger status = new AtomicInteger(200);
  private final AtomicReference<String> body = new AtomicReference<>("true");
  private final AtomicLong now = new AtomicLong(0);
  private HttpGitHostToggles toggles;

  @AfterEach
  void stop() {
    if (toggles != null) {
      toggles.close();
    }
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
              exchange.getRequestURI().getPath()
                  + " "
                  + exchange.getRequestHeaders().getFirst("Authorization"));
          byte[] bytes = body.get().getBytes(StandardCharsets.UTF_8);
          exchange.sendResponseHeaders(status.get(), bytes.length);
          try (OutputStream out = exchange.getResponseBody()) {
            out.write(bytes);
          }
        });
    server.start();
    return "http://127.0.0.1:" + server.getAddress().getPort();
  }

  private HttpGitHostToggles toggles(String url, Optional<String> token) {
    toggles = new HttpGitHostToggles(QitsHttpClients.of(OpenTelemetry.noop(), null));
    toggles.togglesUrl = Optional.ofNullable(url);
    toggles.bearer = () -> token;
    toggles.clock = now::get;
    return toggles;
  }

  @Test
  void onAsksTheToggleWithTheServiceBearer() throws IOException {
    HttpGitHostToggles reader = toggles(start() + "/", Optional.of("tok"));

    assertTrue(reader.on("githost-go-writes"));
    assertEquals(List.of("/toggles/api/toggle/githost-go-writes/boolean Bearer tok"), received);
  }

  @Test
  void falseIsOff() throws IOException {
    body.set("false");
    assertFalse(toggles(start(), Optional.of("tok")).on("githost-go-writes"));
  }

  @Test
  void aFailedCallIsOff() throws IOException {
    status.set(500);
    assertFalse(toggles(start(), Optional.of("tok")).on("githost-go-writes"));
  }

  @Test
  void anUnreachableHostIsOff() throws IOException {
    String url = start();
    server.stop(0);
    server = null;
    assertFalse(toggles(url, Optional.of("tok")).on("githost-go-writes"));
  }

  @Test
  void noBearerIsOffWithoutACall() throws IOException {
    assertFalse(toggles(start(), Optional.empty()).on("githost-go-writes"));
    assertEquals(List.of(), received);
  }

  @Test
  void unconfiguredIsOffWithoutACall() {
    assertFalse(toggles(null, Optional.of("tok")).on("githost-go-writes"));
  }

  @Test
  void anAnswerIsKeptForAFewSecondsOnly() throws IOException {
    HttpGitHostToggles reader = toggles(start(), Optional.of("tok"));

    assertTrue(reader.on("githost-go-writes"));
    body.set("false");
    assertTrue(reader.on("githost-go-writes"), "cached");
    assertEquals(1, received.size());

    now.addAndGet(HttpGitHostToggles.CACHE.toNanos() + 1);
    assertFalse(reader.on("githost-go-writes"), "a flip back is seen once the cache ends");
    assertEquals(2, received.size());
  }
}
