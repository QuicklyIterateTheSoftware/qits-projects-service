package eu.wohlben.qits.projects.idphost;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import eu.wohlben.qits.http.ClosableQitsHttpClients;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** The principal-to-username resolver (qits-2952): people looked up and kept, the rest unchanged. */
class IdpUserNamesTest {

  private static final String ANNA = "0e6b4f39-6f0e-4a55-9a1e-0c3a1e7c2a11";

  private final ClosableQitsHttpClients clients = new ClosableQitsHttpClients();

  private final MovableClock clock = new MovableClock();

  private final List<String> calls = new ArrayList<>();

  private HttpServer idp;

  private volatile int status = 200;

  private volatile String body = "[]";

  @BeforeEach
  void start() throws IOException {
    idp = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    idp.createContext(
        "/idp/api/user-subjects",
        exchange -> {
          calls.add(exchange.getRequestHeaders().getFirst("Authorization"));
          byte[] answer = body.getBytes(StandardCharsets.UTF_8);
          exchange.sendResponseHeaders(status, answer.length);
          exchange.getResponseBody().write(answer);
          exchange.close();
        });
    idp.start();
  }

  @AfterEach
  void stop() {
    idp.stop(0);
    clients.close();
  }

  private IdpUserNames names(Optional<String> bearer) {
    IdpUserNames names = new IdpUserNames(clients);
    names.objectMapper = new ObjectMapper();
    names.bearer = () -> bearer;
    names.authServerUrl = "http://127.0.0.1:" + idp.getAddress().getPort() + "/idp";
    names.clock = clock;
    return names;
  }

  private void people(String subject, String username) {
    body = "[{\"subject\":\"" + subject + "\",\"username\":\"" + username + "\"}]";
  }

  @Test
  void aPersonIsNamedByTheirUsernameWithThisServicesBearer() {
    people(ANNA, "anna");
    assertEquals(Optional.of("anna"), names(Optional.of("Bearer t")).of(ANNA));
    assertEquals(List.of("Bearer t"), calls);
  }

  @Test
  void anAgentsOrAServicesNamePassesThroughUnasked() {
    IdpUserNames names = names(Optional.of("Bearer t"));
    assertEquals(Optional.of("tok-workspace-agent-x"), names.of("tok-workspace-agent-x"));
    assertEquals(Optional.of("qits-projects"), names.of("qits-projects"));
    assertEquals(Optional.empty(), names.of(null));
    assertEquals(Optional.empty(), names.of(" "));
    assertEquals(List.of(), calls);
  }

  @Test
  void aFreshListIsKeptAndAStaleOneReread() {
    people(ANNA, "anna");
    IdpUserNames names = names(Optional.of("Bearer t"));
    names.of(ANNA);
    clock.advance(IdpUserNames.FRESH.minusSeconds(1));
    assertEquals(Optional.of("anna"), names.of(ANNA));
    assertEquals(1, calls.size());
    people(ANNA, "anna-renamed");
    clock.advance(Duration.ofSeconds(2));
    assertEquals(Optional.of("anna-renamed"), names.of(ANNA));
    assertEquals(2, calls.size());
  }

  @Test
  void anUnknownPersonIsLeftOutAndAskedAgainOnlyAfterTheRetryPause() {
    IdpUserNames names = names(Optional.of("Bearer t"));
    assertEquals(Optional.empty(), names.of(ANNA));
    assertEquals(Optional.empty(), names.of(ANNA));
    assertEquals(1, calls.size());
    people(ANNA, "anna");
    clock.advance(IdpUserNames.RETRY_AFTER);
    assertEquals(Optional.of("anna"), names.of(ANNA));
  }

  @Test
  void aRefusalLeavesTheNameOutOrKeepsTheLastOneRead() {
    status = 403;
    IdpUserNames names = names(Optional.of("Bearer t"));
    assertEquals(Optional.empty(), names.of(ANNA));
    status = 200;
    people(ANNA, "anna");
    clock.advance(IdpUserNames.RETRY_AFTER);
    assertEquals(Optional.of("anna"), names.of(ANNA));
    idp.stop(0);
    clock.advance(IdpUserNames.FRESH);
    assertEquals(Optional.of("anna"), names.of(ANNA), "an outage keeps the last list read");
  }

  @Test
  void withoutABearerIdpIsNotAsked() {
    people(ANNA, "anna");
    assertEquals(Optional.empty(), names(Optional.empty()).of(ANNA));
    assertEquals(List.of(), calls);
  }

  private static final class MovableClock extends Clock {
    private Instant now = Instant.parse("2026-12-03T12:00:00Z");

    void advance(Duration by) {
      now = now.plus(by);
    }

    @Override
    public Instant instant() {
      return now;
    }

    @Override
    public ZoneId getZone() {
      return ZoneOffset.UTC;
    }

    @Override
    public Clock withZone(ZoneId zone) {
      return this;
    }
  }
}
