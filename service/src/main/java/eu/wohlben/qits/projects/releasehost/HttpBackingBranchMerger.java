package eu.wohlben.qits.projects.releasehost;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import eu.wohlben.qits.http.QitsHttpClients;
import eu.wohlben.qits.projects.control.BackingBranchMerger;
import eu.wohlben.qits.projects.control.GitHostBearer;
import eu.wohlben.qits.projects.control.ReleaseGitHost;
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
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.jboss.logging.Logger;

/**
 * The {@link BackingBranchMerger} port over qits-githost's octopus-merge primitive — {@code POST
 * /githost/api/repositories/{repoId}/merges}. Hand-rolled {@code java.net.http}, this package's
 * standing shape ({@link HttpReleaseGitHost}, {@link HttpActiveBuilds}).
 *
 * <p>{@code qits.projects.release-requests.githost-url} is <b>unset shipped</b>, the same optional
 * posture {@code …ci-url} beside it takes; a deployment names its tier's git host. Unset, every
 * fold refuses with a detail that says so — a visible stall the sweep keeps re-folding, never a
 * silent one. It is a separate key from {@code qits.githost.url} (the address the mirrors clone
 * from) on purpose while the release flow is being stood up: the flow is opt-in per tier and must be
 * switchable without touching how this service fetches git.
 *
 * <p><b>The credential is the machine bearer this service already holds for qits-githost</b> —
 * {@code wiring/IdpGitHostBearer} over the {@code GitHostBearer} port, the shared
 * {@code qits} named OIDC client, audience {@code qits-platform}. The far side guards these routes
 * with {@code qits:system}, which a forwarded {@code X-Qits-*} pair cannot carry, so there is
 * deliberately <b>no header fallback</b> here: with the client disabled the fold refuses rather
 * than sending an anonymous request the git host would answer 401 to.
 *
 * <p><b>Never throws, and every answer is classified.</b> The three success words map to the port's
 * three; a {@code 409 merge-conflict} is the conflict with its paths forwarded unchanged; a {@code
 * 404 no-such-source} is {@link BackingBranchMerger.Outcome#missingSource} with the ref the git host
 * named (qits-1221) — a source that does not exist answers the same on every knock, so it is a fact
 * about the request and not the moment; and every other answer — any other 404 ({@code
 * no-such-repository} included), a 5xx, a timeout, an unconfigured address, a {@code ref-moved}
 * that outlasted its retries — is {@link BackingBranchMerger.Outcome#unreachable}, a fact about the
 * moment that the sweep asks again about.
 *
 * <p><b>Every merge names the target head it read</b> (qits-3587, the git host's side qits-3551):
 * the target's sha is read first ({@link ReleaseGitHost#head}), or 40 zeros where the target does
 * not exist yet, and sent as {@code expectedTargetSha}, so a merge never lands on a head nobody
 * here looked at. A {@code 409 ref-moved} means a writer moved the target between the read and the
 * merge — for a fold, the release commit on the backing branch or a push by hand, since folds of
 * one request do not run concurrently; for the finalizing merge, another merge to main. Either way
 * the answer is to read again and merge again, not to stop: a fold is rebuilt from main and the
 * sources and supersedes what moved the branch, and a released tag still belongs on main. So the
 * merge re-reads and retries, at most {@link #ATTEMPTS} attempts in all (qits-release does the same,
 * qits-3586), and only then answers unreachable for the sweep to ask again.
 *
 * <p>The {@link HttpClient} is an <b>instance</b> field, not static — the native-image rule {@code
 * HttpGitHostRepositories} carries. It is wrapped with {@link QitsHttpClients}, which opens a
 * CLIENT span and stamps {@code X-Qits-Caller}.
 */
@ApplicationScoped
@DefaultBean
public class HttpBackingBranchMerger implements BackingBranchMerger {

  private static final Logger LOG = Logger.getLogger(HttpBackingBranchMerger.class);

  private static final ObjectMapper MAPPER = new ObjectMapper();

  /** A fold is JGit in-core over a bare — bounded, but a large repository is not instant. */
  private static final Duration CALL_TIMEOUT = Duration.ofSeconds(60);

  /** How many times one merge reads the target and asks; a ref-moved past this is the sweep's. */
  static final int ATTEMPTS = 3;

  /** {@code expectedTargetSha} for a target that must not exist yet: the git host's null sha. */
  static final String NO_SHA = "0".repeat(40);

  private static final String HEADS = "refs/heads/";

  /** Pooled, and replaced whole on a 421 (qits-2790): see {@link FreshConnectionOnMisdirected}. */
  private final FreshConnectionOnMisdirected client;

  @ConfigProperty(name = "qits.projects.release-requests.githost-url")
  Optional<String> githostUrl;

  @Inject GitHostBearer bearer;

  /** Where the target stands before each attempt: the same git host, read by the same bearer. */
  @Inject ReleaseGitHost gitHost;

  @Inject
  public HttpBackingBranchMerger(QitsHttpClients clients) {
    this.client =
        new FreshConnectionOnMisdirected(
            () ->
                clients.wrap(
                    HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build()));
  }

  /** Shuts the client down with the bean: a leaked SelectorManager thread per instance (qits-1149). */
  @PreDestroy
  void close() {
    client.shutdownNow();
  }

  @Override
  public Outcome merge(
      String repoId,
      String projectId,
      String repoName,
      String target,
      List<String> sources,
      String message,
      List<Resolution> resolutions,
      boolean versionPins,
      boolean rebuild,
      boolean gitlinkPins) {
    if (githostUrl.isEmpty() || githostUrl.get().isBlank()) {
      return Outcome.unreachable(
          "qits.projects.release-requests.githost-url is not configured; nothing can fold this"
              + " request's sources");
    }
    Optional<String> token = bearer.token();
    if (token.isEmpty()) {
      return Outcome.unreachable(
          "No machine bearer is available for qits-githost; the merge door takes qits:system and"
              + " refuses an anonymous caller");
    }
    String refMoved = null;
    for (int attempt = 1; attempt <= ATTEMPTS; attempt++) {
      String expected;
      if (target.startsWith(HEADS)) {
        ReleaseGitHost.Answer<String> head = gitHost.head(repoId, target.substring(HEADS.length()));
        if (head.ok()) {
          expected = head.value();
        } else if (head.noSuchBranch()) {
          expected = NO_SHA;
        } else {
          return Outcome.unreachable(
              "Could not read where " + target + " stands before folding: " + head.detail());
        }
      } else {
        // Not a branch: nothing here can read it, so the merge goes without the check, as it
        // always did. Every caller names refs/heads/…, so this is a guard, not a path.
        expected = null;
      }
      Sent sent =
          send(
              repoId,
              projectId,
              repoName,
              target,
              sources,
              message,
              resolutions,
              versionPins,
              rebuild,
              gitlinkPins,
              token.get(),
              expected);
      if (!sent.refMoved()) {
        return sent.outcome();
      }
      refMoved = sent.outcome().detail();
      LOG.infof(
          "%s of %s moved off %s before the merge (attempt %d of %d): %s",
          target, repoId, expected, attempt, ATTEMPTS, refMoved);
    }
    return Outcome.unreachable(
        target + " moved under the merge on all " + ATTEMPTS + " attempts; last: " + refMoved);
  }

  /** One answer of the merge door, and whether it was the target moving under the merge. */
  private record Sent(Outcome outcome, boolean refMoved) {
    static Sent of(Outcome outcome) {
      return new Sent(outcome, false);
    }
  }

  /** One {@code POST …/merges}, expecting {@code target} at {@code expected} where that is known. */
  private Sent send(
      String repoId,
      String projectId,
      String repoName,
      String target,
      List<String> sources,
      String message,
      List<Resolution> resolutions,
      boolean versionPins,
      boolean rebuild,
      boolean gitlinkPins,
      String token,
      String expected) {
    String address =
        githostUrl.get() + "/githost/api/repositories/" + encode(repoId) + "/merges";
    try {
      Map<String, Object> body = new LinkedHashMap<>();
      body.put("target", target);
      body.put("sources", sources);
      body.put("message", message);
      // The author both halves or neither, the far side's rule. This service is the one folding.
      body.put("author", Map.of("name", "qits-projects", "email", "qits-projects@qits.internal"));
      // The address pair the git host stamps on the SCMPublishCommit it announces for this fold. A
      // git host that predates the announcement ignores both; a repository with no name sends none.
      putIfPresent(body, "projectId", projectId);
      putIfPresent(body, "repoName", repoName);
      if (versionPins) {
        // The git host decides version-only manifest conflicts itself and reports them back as
        // resolvedVersions. One that predates the flag ignores the unknown field — its request
        // decoding does not fail on unknown properties, as projectId/repoName already rely on — and
        // folds exactly as it always did.
        body.put("versionPins", true);
      }
      if (gitlinkPins) {
        // The git host decides submodule-pin conflicts itself (qits-958): the later release of the
        // sibling, where it contains the other. It reports them back as resolvedGitlinks, writes
        // the Resolved-Gitlink trailers into the merge commit, and marks a gitlink conflict it
        // declined with a `declined` sentence. One that predates the flag ignores it.
        body.put("gitlinkPins", true);
      }
      if (rebuild) {
        // The git host leaves the target's tip out and builds the fold from the sources alone. One
        // that predates the flag ignores it and folds onto the tip, which is the old fold.
        body.put("rebuild", true);
      }
      if (resolutions != null && !resolutions.isEmpty()) {
        // OMITTED ENTIRELY when there is nothing to direct, which is almost every fold: a git host
        // that has never heard of resolutions must see byte for byte the request it saw before this
        // existed, so that the feature cannot change the behaviour of the folds it does not decide.
        body.put(
            "resolutions",
            resolutions.stream()
                .map(
                    resolution ->
                        Map.of("path", resolution.path(), "gitlink", resolution.gitlink()))
                .toList());
      }
      if (expected != null) {
        // The head this merge was decided against (qits-3587): the git host refuses with 409
        // ref-moved, moving nothing, when the target is anywhere else.
        body.put("expectedTargetSha", expected);
      }
      HttpRequest request =
          HttpRequest.newBuilder(URI.create(address))
              .timeout(CALL_TIMEOUT)
              .header("Content-Type", "application/json")
              .header("Authorization", "Bearer " + token)
              .POST(HttpRequest.BodyPublishers.ofString(MAPPER.writeValueAsString(body)))
              .build();
      HttpResponse<String> response = client.send(request, HttpResponse.BodyHandlers.ofString());
      if (response.statusCode() == 200) {
        return Sent.of(success(response.body()));
      }
      if (response.statusCode() == 404) {
        // Only the one 404 that names a source is definitive (qits-1221). A missing repository is
        // a registration this side may yet catch up with, and a 404 with no body nothing here can
        // read — both stay facts about the moment.
        JsonNode answer = readOrNull(response.body());
        if (answer != null && "no-such-source".equals(answer.path("error").asText(""))) {
          String source = text(answer, "detail");
          return Sent.of(Outcome.missingSource(source == null ? "a source" : source));
        }
      }
      if (response.statusCode() == 409) {
        JsonNode answer = MAPPER.readTree(response.body());
        String error = answer.path("error").asText("");
        if ("merge-conflict".equals(error)) {
          return Sent.of(
              Outcome.conflict(
                  answer.path("target").asText(target), conflictsOf(answer.path("conflicts"))));
        }
        if ("ref-moved".equals(error)) {
          return new Sent(
              Outcome.unreachable("qits-githost answered 409: " + clip(response.body())), true);
        }
      }
      return Sent.of(
          Outcome.unreachable(
              "qits-githost answered " + response.statusCode() + ": " + clip(response.body())));
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      return Sent.of(Outcome.unreachable("interrupted while folding " + target));
    } catch (Exception e) {
      LOG.warnf("qits-githost could not be reached to fold %s: %s", target, e.toString());
      return Sent.of(Outcome.unreachable("qits-githost could not be reached: " + e));
    }
  }

  /**
   * The 200 body: {@code target}, {@code sha}, {@code outcome}, {@code parents}, {@code skipped},
   * and — on a fold that carried directives, {@code versionPins} or {@code gitlinkPins} — {@code
   * resolved}, the paths the far side decided, {@code resolvedVersions}, the version pins among them
   * ({@code path}, 1-based {@code line}, {@code ours}, {@code theirs}, {@code chosen}), and {@code
   * resolvedGitlinks}, the submodule pins among them ({@code path}, {@code name}, {@code from},
   * {@code to}, {@code tag}). An absent list is an empty list and not a failure: it is what every
   * fold that asked for nothing answers, and what a git host that predates the flag answers.
   */
  private static Outcome success(String body) throws Exception {
    JsonNode answer = MAPPER.readTree(body);
    String sha = answer.path("sha").asText(null);
    if (sha == null || sha.isBlank()) {
      return Outcome.unreachable("qits-githost answered 200 with no sha: " + clip(body));
    }
    List<String> parents = new ArrayList<>();
    answer.path("parents").forEach(node -> parents.add(node.asText()));
    List<String> resolved = new ArrayList<>();
    answer.path("resolved").forEach(node -> resolved.add(node.asText()));
    List<ResolvedVersion> resolvedVersions = new ArrayList<>();
    answer
        .path("resolvedVersions")
        .forEach(
            node ->
                resolvedVersions.add(
                    new ResolvedVersion(
                        text(node, "path"),
                        node.path("line").asInt(0),
                        text(node, "ours"),
                        text(node, "theirs"),
                        text(node, "chosen"))));
    List<ResolvedGitlink> resolvedGitlinks = new ArrayList<>();
    answer
        .path("resolvedGitlinks")
        .forEach(
            node ->
                resolvedGitlinks.add(
                    new ResolvedGitlink(
                        text(node, "path"),
                        text(node, "name"),
                        text(node, "from"),
                        text(node, "to"),
                        text(node, "tag"))));
    return switch (answer.path("outcome").asText("")) {
      case "merged" -> Outcome.merged(sha, parents, resolved, resolvedVersions, resolvedGitlinks);
      case "fast-forward" -> Outcome.fastForward(sha, parents, resolved);
      case "unchanged" -> Outcome.unchanged(sha);
      default ->
          Outcome.unreachable(
              "qits-githost answered 200 with an outcome nothing here knows: " + clip(body));
    };
  }

  /**
   * One conflict per path and head, forwarded unchanged. {@code kind} is never null on the wire; a
   * body that omits it is read as {@code file}, which is the answer that decides nothing — the
   * gitlink arm is the only one anything acts on, so an unknown kind must never fall into it.
   * {@code base}, {@code ours} and {@code theirs} stay null where the side does not have the path,
   * and {@code declined} stays null where the git host's gitlink rule said nothing about it.
   */
  private static List<Conflict> conflictsOf(JsonNode conflicts) {
    List<Conflict> paths = new ArrayList<>();
    conflicts.forEach(
        node ->
            paths.add(
                new Conflict(
                    text(node, "path"),
                    text(node, "head"),
                    text(node, "headSha"),
                    text(node, "reason"),
                    text(node, "kind") == null
                        ? BackingBranchMerger.KIND_FILE
                        : text(node, "kind"),
                    text(node, "base"),
                    text(node, "ours"),
                    text(node, "theirs"),
                    text(node, "declined"))));
    return paths;
  }

  /**
   * A string field, or null where it is absent <b>or JSON null</b>. Jackson's {@code
   * asText(default)} answers the literal {@code "null"} for the second, which would turn "this side
   * does not have the path" into a sha-shaped string nothing could act on sensibly.
   */
  private static String text(JsonNode node, String field) {
    JsonNode value = node.path(field);
    return value.isMissingNode() || value.isNull() ? null : value.asText();
  }

  /** A body that is JSON, or null — a 404 from a proxy in front of the git host need not be. */
  private static JsonNode readOrNull(String body) {
    try {
      return body == null || body.isBlank() ? null : MAPPER.readTree(body);
    } catch (Exception e) {
      return null;
    }
  }

  private static void putIfPresent(Map<String, Object> body, String key, String value) {
    if (value != null && !value.isBlank()) {
      body.put(key, value);
    }
  }

  private static String encode(String value) {
    return URLEncoder.encode(value, StandardCharsets.UTF_8);
  }

  private static String clip(String body) {
    if (body == null) {
      return "";
    }
    return body.length() <= 300 ? body : body.substring(0, 300) + "…";
  }
}
