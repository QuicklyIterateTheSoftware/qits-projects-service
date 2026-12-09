package eu.wohlben.qits.projects.releasehost;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import eu.wohlben.qits.http.QitsHttpClients;
import eu.wohlben.qits.projects.control.BackingBranchMerger;
import eu.wohlben.qits.projects.control.ReleaseGitHost;
import io.opentelemetry.api.OpenTelemetry;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.ConcurrentLinkedDeque;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link HttpBackingBranchMerger} against a local server standing in for qits-githost — plain JUnit
 * over a directly-constructed bean, {@code HttpReleaseRequestAutomationsTest}'s shape.
 *
 * <p>What only a wire test can see, and the flow cannot: that a fold with nothing to decide sends
 * <b>the request it always sent</b>, byte-comparable and with no {@code resolutions} key at all, so
 * a git host that has never heard of directives cannot tell the two features apart; that a
 * directive travels as {@code {path, gitlink}}; that the 409's side fields and {@code declined},
 * and the 200's {@code resolved}, {@code resolvedVersions} and {@code resolvedGitlinks}, are
 * carried through unchanged rather than reworded.
 */
class HttpBackingBranchMergerTest {

  private static final ObjectMapper MAPPER = new ObjectMapper();

  private record Received(String method, String path, String auth, String body) {}

  private HttpServer server;
  private final List<Received> received = new CopyOnWriteArrayList<>();
  private final AtomicInteger status = new AtomicInteger(200);
  private final AtomicReference<String> responseBody =
      new AtomicReference<>("{\"outcome\":\"merged\",\"sha\":\"fold-sha\",\"parents\":[]}");

  /** Where the git host's branch read finds the targets (qits-3587); unstaged is no such branch. */
  private final RecordingReleaseGitHost heads = new RecordingReleaseGitHost();

  /** Answers queued ahead of {@link #status}/{@link #responseBody}, one per request, in order. */
  private final Deque<Object[]> queued = new ConcurrentLinkedDeque<>();

  /** Every merger a test built, shut down after it so the fork keeps no idle client threads. */
  private final List<HttpBackingBranchMerger> mergers = new CopyOnWriteArrayList<>();

  @AfterEach
  void closeClients() {
    mergers.forEach(HttpBackingBranchMerger::close);
  }

  @AfterEach
  void stopServer() {
    if (server != null) {
      server.stop(0);
    }
  }

  private String startServer() throws IOException {
    server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    server.createContext(
        "/",
        exchange -> {
          String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
          received.add(
              new Received(
                  exchange.getRequestMethod(),
                  exchange.getRequestURI().getPath(),
                  exchange.getRequestHeaders().getFirst("Authorization"),
                  body));
          Object[] next = queued.poll();
          int code = next == null ? status.get() : (Integer) next[0];
          byte[] bytes =
              (next == null ? responseBody.get() : (String) next[1]).getBytes(StandardCharsets.UTF_8);
          exchange.getResponseHeaders().add("Content-Type", "application/json");
          exchange.sendResponseHeaders(code, bytes.length == 0 ? -1 : bytes.length);
          try (OutputStream out = exchange.getResponseBody()) {
            out.write(bytes);
          }
        });
    server.start();
    return "http://127.0.0.1:" + server.getAddress().getPort();
  }

  private HttpBackingBranchMerger against(String base) {
    HttpBackingBranchMerger merger = new HttpBackingBranchMerger(QitsHttpClients.of(OpenTelemetry.noop(), null));
    merger.githostUrl = Optional.ofNullable(base);
    merger.bearer = () -> Optional.of("machine-token");
    merger.gitHost = heads;
    mergers.add(merger);
    return merger;
  }

  private static final String REPO = "repo-1";
  private static final String PROJECT = "project-1";
  private static final String NAME = "the-repo";
  private static final String TARGET = "refs/heads/release/r1";

  private static final List<String> SOURCES =
      List.of("refs/heads/main", "refs/heads/work", "refs/tags/2026.903.1");

  private static final String SHA_1 = "1".repeat(40);
  private static final String SHA_2 = "2".repeat(40);

  private static final String REF_MOVED =
      "{\"error\":\"ref-moved\",\"detail\":\"refs/heads/release/r1 is at x, not y\"}";

  /** qits-3587: the merge names the target head the git host's branch read answered. */
  @Test
  void aMergeSendsTheTargetHeadItRead() throws Exception {
    String base = startServer();
    heads.headOf(REPO, "release/r1", SHA_1);

    against(base).merge(REPO, PROJECT, NAME, TARGET, SOURCES, "a fold");

    JsonNode body = MAPPER.readTree(received.get(0).body());
    assertEquals(SHA_1, body.get("expectedTargetSha").asText(), body.toString());
  }

  /** A target that does not exist yet — the first fold of a request — is expected at 40 zeros. */
  @Test
  void aTargetThatDoesNotExistYetIsExpectedAtTheNullSha() throws Exception {
    String base = startServer();

    against(base).merge(REPO, PROJECT, NAME, TARGET, SOURCES, "a fold");

    JsonNode body = MAPPER.readTree(received.get(0).body());
    assertEquals("0".repeat(40), body.get("expectedTargetSha").asText(), body.toString());
  }

  /** A target whose head cannot be read is not merged blind: the sweep asks again. */
  @Test
  void aTargetThatCannotBeReadIsUnreachableAndNothingIsSent() throws Exception {
    String base = startServer();
    heads.headUnreadable(
        REPO, "release/r1", ReleaseGitHost.Answer.failedRetryable("qits-githost answered 503"));

    BackingBranchMerger.Outcome outcome =
        against(base).merge(REPO, PROJECT, NAME, TARGET, SOURCES, "a fold");

    assertEquals(BackingBranchMerger.Result.UNREACHABLE, outcome.result());
    assertTrue(outcome.detail().contains("503"), outcome.detail());
    assertTrue(received.isEmpty(), received.toString());
  }

  /** A ref-moved is read again and merged again, expecting the head read the second time. */
  @Test
  void aRefMovedIsReadAgainAndRetried() throws Exception {
    String base = startServer();
    queued.add(new Object[] {409, REF_MOVED});
    // The target moves between the first read and the first merge: the second read sees it.
    Deque<String> reads = new ArrayDeque<>(List.of(SHA_1, SHA_2));
    HttpBackingBranchMerger merger = against(base);
    merger.gitHost =
        new RecordingReleaseGitHost() {
          @Override
          public Answer<String> head(String repoId, String branch) {
            return Answer.of(reads.poll());
          }
        };

    BackingBranchMerger.Outcome outcome =
        merger.merge(REPO, PROJECT, NAME, TARGET, SOURCES, "a fold");

    assertTrue(outcome.folded(), outcome.detail());
    assertEquals(2, received.size());
    assertEquals(SHA_1, MAPPER.readTree(received.get(0).body()).get("expectedTargetSha").asText());
    assertEquals(SHA_2, MAPPER.readTree(received.get(1).body()).get("expectedTargetSha").asText());
  }

  /** Three moves in a row and the merge stops: unreachable, for the sweep to fold again. */
  @Test
  void aTargetThatKeepsMovingIsUnreachableAfterThreeAttempts() throws Exception {
    String base = startServer();
    heads.headOf(REPO, "release/r1", SHA_1);
    status.set(409);
    responseBody.set(REF_MOVED);

    BackingBranchMerger.Outcome outcome =
        against(base).merge(REPO, PROJECT, NAME, TARGET, SOURCES, "a fold");

    assertEquals(BackingBranchMerger.Result.UNREACHABLE, outcome.result());
    assertTrue(outcome.detail().contains("ref-moved"), outcome.detail());
    assertEquals(3, received.size());
  }

  @Test
  void aFoldWithNothingToDecideSendsNoResolutionsKeyAtAll() throws Exception {
    String base = startServer();

    against(base).merge(REPO, PROJECT, NAME, TARGET, SOURCES, "a fold");

    JsonNode body = MAPPER.readTree(received.get(0).body());
    assertEquals("POST", received.get(0).method());
    assertEquals("/githost/api/repositories/repo-1/merges", received.get(0).path());
    assertEquals("Bearer machine-token", received.get(0).auth());
    // Absent, not empty: the far side must see the identical request it saw before directives
    // existed, so that this feature cannot change a fold it does not decide.
    assertFalse(body.has("resolutions"), body.toString());
    assertEquals("refs/heads/release/r1", body.get("target").asText());
    assertEquals(3, body.get("sources").size());
  }

  /**
   * qits-886: the git host announces the fold as an {@code SCMPublishCommit} and stores no names, so
   * the address pair travels in the body — and a repository with no name sends neither key rather
   * than a null the far side would have to read.
   */
  @Test
  void theAddressPairTravelsInTheBodyAndIsOmittedWhereUnknown() throws Exception {
    String base = startServer();

    against(base).merge(REPO, PROJECT, NAME, TARGET, SOURCES, "a fold");
    against(base).merge(REPO, null, null, TARGET, SOURCES, "a fold");

    JsonNode named = MAPPER.readTree(received.get(0).body());
    assertEquals("project-1", named.get("projectId").asText());
    assertEquals("the-repo", named.get("repoName").asText());
    JsonNode unnamed = MAPPER.readTree(received.get(1).body());
    assertFalse(unnamed.has("projectId"), unnamed.toString());
    assertFalse(unnamed.has("repoName"), unnamed.toString());
  }

  @Test
  void anEmptyResolutionListIsTheSameRequestAsNoneAtAll() throws Exception {
    String base = startServer();

    against(base).merge(REPO, PROJECT, NAME, TARGET, SOURCES, "a fold", List.of());

    assertFalse(MAPPER.readTree(received.get(0).body()).has("resolutions"));
  }

  @Test
  void aDirectiveTravelsAsAPathAndAGitlink() throws Exception {
    String base = startServer();

    against(base)
        .merge(
            "repo-1",
            "project-1",
            "the-repo",
            "refs/heads/release/r1",
            SOURCES,
            "a fold",
            List.of(
                new BackingBranchMerger.Resolution(
                    "components/member-a/member-a",
                    "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb")));

    JsonNode resolutions = MAPPER.readTree(received.get(0).body()).get("resolutions");
    assertEquals(1, resolutions.size());
    assertEquals("components/member-a/member-a", resolutions.get(0).get("path").asText());
    assertEquals(
        "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb",
        resolutions.get(0).get("gitlink").asText());
  }

  @Test
  void theResolvedPathsOfASuccessfulFoldAreRead() throws Exception {
    String base = startServer();
    responseBody.set(
        "{\"outcome\":\"merged\",\"sha\":\"fold-sha\",\"parents\":[\"p1\"],"
            + "\"resolved\":[\"components/member-a/member-a\"]}");

    BackingBranchMerger.Outcome outcome =
        against(base).merge(REPO, PROJECT, NAME, TARGET, SOURCES, "a fold", List.of());

    assertEquals(BackingBranchMerger.Result.MERGED, outcome.result());
    assertEquals(List.of("components/member-a/member-a"), outcome.resolved());
  }

  @Test
  void aBodyWithNoResolvedKeyIsAnEmptyListAndNotAFailure() throws Exception {
    String base = startServer();

    BackingBranchMerger.Outcome outcome =
        against(base).merge(REPO, PROJECT, NAME, TARGET, SOURCES, "a fold");

    assertTrue(outcome.folded());
    assertEquals(List.of(), outcome.resolved());
  }

  @Test
  void theConflictsSidesAndKindAreForwardedUnchanged() throws Exception {
    String base = startServer();
    status.set(409);
    responseBody.set(
        "{\"error\":\"merge-conflict\",\"target\":\"refs/heads/release/r1\",\"conflicts\":["
            + "{\"path\":\"components/member-a/member-a\",\"head\":\"refs/heads/work\","
            + "\"headSha\":\"head-sha\",\"reason\":\"content\",\"kind\":\"gitlink\","
            + "\"base\":\"base-sha\",\"ours\":\"ours-sha\",\"theirs\":\"theirs-sha\"}]}");

    BackingBranchMerger.Outcome outcome =
        against(base).merge(REPO, PROJECT, NAME, TARGET, SOURCES, "a fold", List.of());

    assertEquals(BackingBranchMerger.Result.CONFLICT, outcome.result());
    BackingBranchMerger.Conflict conflict = outcome.conflicts().get(0);
    assertEquals("components/member-a/member-a", conflict.path());
    assertEquals(BackingBranchMerger.KIND_GITLINK, conflict.kind());
    assertEquals("base-sha", conflict.base());
    assertEquals("ours-sha", conflict.ours());
    assertEquals("theirs-sha", conflict.theirs());
  }

  @Test
  void aSideThatIsJsonNullIsNullAndNeverTheStringNull() throws Exception {
    String base = startServer();
    status.set(409);
    responseBody.set(
        "{\"error\":\"merge-conflict\",\"target\":\"refs/heads/release/r1\",\"conflicts\":["
            + "{\"path\":\"components/member-a/member-a\",\"head\":\"refs/heads/work\","
            + "\"headSha\":\"head-sha\",\"reason\":\"content\",\"kind\":\"gitlink\","
            + "\"base\":null,\"ours\":\"ours-sha\",\"theirs\":null}]}");

    BackingBranchMerger.Conflict conflict =
        against(base)
            .merge(REPO, PROJECT, NAME, TARGET, SOURCES, "a fold", List.of())
            .conflicts()
            .get(0);

    // "theirs": null is a side that deletes the submodule, and a resolver reads it as a person's
    // call. Jackson's asText(default) would have made it the four-character string "null", which
    // reads as a sha-shaped value nothing could act on.
    assertNull(conflict.theirs());
    assertNull(conflict.base());
    assertEquals("ours-sha", conflict.ours());
  }

  @Test
  void aConflictBodyWithNoKindIsReadAsAFileConflict() throws Exception {
    String base = startServer();
    status.set(409);
    responseBody.set(
        "{\"error\":\"merge-conflict\",\"target\":\"refs/heads/release/r1\",\"conflicts\":["
            + "{\"path\":\"pom.xml\",\"head\":\"refs/heads/work\",\"headSha\":\"head-sha\","
            + "\"reason\":\"content\"}]}");

    BackingBranchMerger.Conflict conflict =
        against(base)
            .merge(REPO, PROJECT, NAME, TARGET, SOURCES, "a fold", List.of())
            .conflicts()
            .get(0);

    // Fail closed: the gitlink arm is the only one anything acts on, so an answer that says nothing
    // about the kind must never fall into it.
    assertEquals(BackingBranchMerger.KIND_FILE, conflict.kind());
  }

  @Test
  void aFoldAskingForVersionPinsSaysSo() throws Exception {
    String base = startServer();

    against(base).merge(REPO, PROJECT, NAME, TARGET, SOURCES, "a fold", List.of(), true);

    JsonNode body = MAPPER.readTree(received.get(0).body());
    assertTrue(body.path("versionPins").asBoolean(false), body.toString());
    assertFalse(body.has("resolutions"), "asking for version pins directs no path");
  }

  @Test
  void aFoldNotAskingForVersionPinsSendsNoSuchKey() throws Exception {
    String base = startServer();

    against(base).merge(REPO, PROJECT, NAME, TARGET, SOURCES, "a fold");

    assertFalse(MAPPER.readTree(received.get(0).body()).has("versionPins"));
  }

  @Test
  void aRebuildAsksTheGitHostToLeaveTheTargetsTipOut() throws Exception {
    String base = startServer();

    against(base).merge(REPO, PROJECT, NAME, TARGET, SOURCES, "a fold", List.of(), true, true);

    assertTrue(MAPPER.readTree(received.get(0).body()).path("rebuild").asBoolean(false));
  }

  @Test
  void aFoldNotAskingForARebuildSendsNoSuchKey() throws Exception {
    String base = startServer();

    against(base).merge(REPO, PROJECT, NAME, TARGET, SOURCES, "a fold", List.of(), true);

    assertFalse(MAPPER.readTree(received.get(0).body()).has("rebuild"));
  }

  @Test
  void theVersionPinsTheGitHostDecidedAreRead() throws Exception {
    String base = startServer();
    responseBody.set(
        "{\"outcome\":\"merged\",\"sha\":\"fold-sha\",\"parents\":[\"p1\",\"p2\"],"
            + "\"resolved\":[\"pom.xml\"],\"resolvedVersions\":[{\"path\":\"pom.xml\",\"line\":57,"
            + "\"ours\":\"2026.1006.55511\",\"theirs\":\"2026.1006.64435\","
            + "\"chosen\":\"2026.1006.64435\"}]}");

    BackingBranchMerger.Outcome outcome =
        against(base).merge(REPO, PROJECT, NAME, TARGET, SOURCES, "a fold", List.of(), true);

    assertEquals(BackingBranchMerger.Result.MERGED, outcome.result());
    assertEquals(List.of("pom.xml"), outcome.resolved());
    assertEquals(
        List.of(
            new BackingBranchMerger.ResolvedVersion(
                "pom.xml", 57, "2026.1006.55511", "2026.1006.64435", "2026.1006.64435")),
        outcome.resolvedVersions());
    assertEquals(
        "Resolved-Version: pom.xml:57 ours=2026.1006.55511 theirs=2026.1006.64435"
            + " -> 2026.1006.64435",
        outcome.resolvedVersions().get(0).trailer());
  }

  @Test
  void aBodyWithNoResolvedVersionsKeyIsAnEmptyList() throws Exception {
    String base = startServer();

    BackingBranchMerger.Outcome outcome =
        against(base).merge(REPO, PROJECT, NAME, TARGET, SOURCES, "a fold", List.of(), true);

    assertTrue(outcome.folded());
    assertEquals(List.of(), outcome.resolvedVersions());
  }

  /** qits-958: submodule pins are the git host's to decide, asked for exactly like version pins. */
  @Test
  void aFoldAskingForGitlinkPinsSaysSo() throws Exception {
    String base = startServer();

    against(base)
        .merge(REPO, PROJECT, NAME, TARGET, SOURCES, "a fold", List.of(), true, true, true);

    JsonNode body = MAPPER.readTree(received.get(0).body());
    assertTrue(body.path("gitlinkPins").asBoolean(false), body.toString());
    assertTrue(body.path("versionPins").asBoolean(false), body.toString());
    assertFalse(body.has("resolutions"), "asking for gitlink pins directs no path");
  }

  @Test
  void aFoldNotAskingForGitlinkPinsSendsNoSuchKey() throws Exception {
    String base = startServer();

    against(base).merge(REPO, PROJECT, NAME, TARGET, SOURCES, "a fold", List.of(), true, true);

    assertFalse(MAPPER.readTree(received.get(0).body()).has("gitlinkPins"));
  }

  @Test
  void theGitlinkPinsTheGitHostDecidedAreRead() throws Exception {
    String base = startServer();
    String from = "a".repeat(40);
    String to = "b".repeat(40);
    responseBody.set(
        "{\"outcome\":\"merged\",\"sha\":\"fold-sha\",\"parents\":[\"p1\",\"p2\"],"
            + "\"resolved\":[\"components/member-a/member-a\"],\"resolvedVersions\":[],"
            + "\"resolvedGitlinks\":[{\"path\":\"components/member-a/member-a\","
            + "\"name\":\"member-a\",\"from\":\""
            + from
            + "\",\"to\":\""
            + to
            + "\",\"tag\":\"2026.902.2\"}]}");

    BackingBranchMerger.Outcome outcome =
        against(base)
            .merge(REPO, PROJECT, NAME, TARGET, SOURCES, "a fold", List.of(), true, true, true);

    assertEquals(BackingBranchMerger.Result.MERGED, outcome.result());
    assertEquals(List.of("components/member-a/member-a"), outcome.resolved());
    assertEquals(
        List.of(
            new BackingBranchMerger.ResolvedGitlink(
                "components/member-a/member-a", "member-a", from, to, "2026.902.2")),
        outcome.resolvedGitlinks());
    assertEquals(
        "Resolved-Gitlink: components/member-a/member-a " + from + " -> " + to
            + " (member-a 2026.902.2)",
        outcome.resolvedGitlinks().get(0).trailer());
  }

  @Test
  void aBodyWithNoResolvedGitlinksKeyIsAnEmptyList() throws Exception {
    String base = startServer();

    BackingBranchMerger.Outcome outcome =
        against(base)
            .merge(REPO, PROJECT, NAME, TARGET, SOURCES, "a fold", List.of(), true, true, true);

    assertTrue(outcome.folded());
    assertEquals(List.of(), outcome.resolvedGitlinks());
  }

  @Test
  void aConflictTheGitHostDeclinedSaysWhyAndOneItDidNotSaysNothing() throws Exception {
    String base = startServer();
    status.set(409);
    responseBody.set(
        "{\"error\":\"merge-conflict\",\"target\":\"refs/heads/release/r1\",\"conflicts\":["
            + "{\"path\":\"components/member-a/member-a\",\"head\":\"refs/heads/work\","
            + "\"headSha\":\"head-sha\",\"reason\":\"content\",\"kind\":\"gitlink\","
            + "\"base\":\"base-sha\",\"ours\":\"ours-sha\",\"theirs\":\"theirs-sha\","
            + "\"declined\":\"the conflict at components/member-a/member-a is not one this"
            + " service can decide: neither release contains the other\"},"
            + "{\"path\":\"pom.xml\",\"head\":\"refs/heads/work\",\"headSha\":\"head-sha\","
            + "\"reason\":\"content\",\"kind\":\"file\",\"declined\":null},"
            + "{\"path\":\"README.md\",\"head\":\"refs/heads/work\",\"headSha\":\"head-sha\","
            + "\"reason\":\"content\",\"kind\":\"file\"}]}");

    List<BackingBranchMerger.Conflict> conflicts =
        against(base)
            .merge(REPO, PROJECT, NAME, TARGET, SOURCES, "a fold", List.of(), true, true, true)
            .conflicts();

    assertEquals(
        "the conflict at components/member-a/member-a is not one this service can decide:"
            + " neither release contains the other",
        conflicts.get(0).declined());
    assertNull(conflicts.get(1).declined(), "JSON null is null, never the string \"null\"");
    assertNull(conflicts.get(2).declined(), "an absent key is null");
  }

  /**
   * qits-1221: the git host's {@code 404 no-such-source} is a source that does not exist — a fact
   * about the request, carried as MISSING_SOURCE with the ref the git host named — and not a fact
   * about the moment.
   */
  @Test
  void aMissingSourceIsMissingSourceNamingTheRef() throws Exception {
    String base = startServer();
    status.set(404);
    responseBody.set("{\"error\":\"no-such-source\",\"detail\":\"refs/heads/ticket/qits-1199\"}");

    BackingBranchMerger.Outcome outcome =
        against(base).merge(REPO, PROJECT, NAME, TARGET, SOURCES, "a fold");

    assertEquals(BackingBranchMerger.Result.MISSING_SOURCE, outcome.result());
    assertEquals("refs/heads/ticket/qits-1199", outcome.detail());
    assertFalse(outcome.folded());
  }

  /** Every other 404 — a missing repository, a body nothing here can read — stays transient. */
  @Test
  void anyOther404IsStillUnreachable() throws Exception {
    String base = startServer();
    status.set(404);
    responseBody.set("{\"error\":\"no-such-repository\",\"detail\":\"repo-1\"}");

    BackingBranchMerger.Outcome repository =
        against(base).merge(REPO, PROJECT, NAME, TARGET, SOURCES, "a fold");
    assertEquals(BackingBranchMerger.Result.UNREACHABLE, repository.result());
    assertTrue(repository.detail().contains("no-such-repository"), repository.detail());

    responseBody.set("<html>not found</html>");
    BackingBranchMerger.Outcome unreadable =
        against(base).merge(REPO, PROJECT, NAME, TARGET, SOURCES, "a fold");
    assertEquals(BackingBranchMerger.Result.UNREACHABLE, unreadable.result());
  }

  @Test
  void aServerErrorIsStillUnreachable() throws Exception {
    String base = startServer();
    status.set(503);
    responseBody.set("{\"error\":\"no-such-source\",\"detail\":\"refs/heads/work\"}");

    BackingBranchMerger.Outcome outcome =
        against(base).merge(REPO, PROJECT, NAME, TARGET, SOURCES, "a fold");

    assertEquals(BackingBranchMerger.Result.UNREACHABLE, outcome.result(), "only a 404 says so");
  }
}
