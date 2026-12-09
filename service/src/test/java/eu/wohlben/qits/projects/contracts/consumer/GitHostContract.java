package eu.wohlben.qits.projects.contracts.consumer;

import com.fasterxml.jackson.databind.ObjectMapper;
import eu.wohlben.qits.projects.contracts.consumer.ConsumerRow.Trigger;
import eu.wohlben.qits.projects.control.BackingBranchMerger;
import eu.wohlben.qits.projects.control.ConfiguredGitHostAddress;
import eu.wohlben.qits.projects.control.GitHostBearer;
import eu.wohlben.qits.projects.control.GitHostRepositories;
import eu.wohlben.qits.projects.control.ReleaseGitHost;
import eu.wohlben.qits.projects.releasehost.HttpBackingBranchMerger;
import eu.wohlben.qits.projects.releasehost.HttpReleaseGitHost;
import eu.wohlben.qits.projects.releasehost.RecordingReleaseGitHost;
import eu.wohlben.qits.projects.wiring.HttpGitHostRepositories;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import static eu.wohlben.qits.projects.contracts.consumer.ConsumerRow.json;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * <b>What qits-projects asks qits-githost</b> (ticket qits-1149): the repository lifecycle on
 * {@code /git/{repositoryId}} ({@link HttpGitHostRepositories}), the release primitives under
 * {@code /githost/api/repositories/{repositoryId}} ({@link HttpReleaseGitHost}, {@link
 * HttpBackingBranchMerger}) and the by-name tree read under {@code /git/{projectId}/{repoName}}.
 *
 * <p>The name push ({@code PUT /git/{repositoryId}/names}, qits-1215) is bound to the states
 * qits-githost records it in — {@code a repository exists} and {@code no repository with the given
 * id}, its {@code putRepositoryNames} operation — and stays pending until a golden-masters release
 * carrying them is pinned here.
 *
 * <p>The merges name the target head they read (qits-3587): each merge row's client reads it from
 * a stand-in answering the state's {@code targetSha}, because one row is one interaction, and the
 * read itself, {@code ReleaseGitHost.head} ({@code GET .../branches/{name}}), has rows of its own.
 */
final class GitHostContract {

  static final String PROVIDER = "qits-githost-goservice";
  static final String APP = "qits-githost";

  private static final GitHostBearer BEARER = () -> Optional.of("machine-token");

  /**
   * The name push's body, with the literal coordinates qits-githost records it under (its state
   * hands back a repository id and nothing else). The member order is {@code HttpGitHostRepositories}'
   * own.
   */
  private static final String NAMES_BODY =
      "{\"projectId\":\"contract-project\",\"projectSlug\":\"contract\","
          + "\"names\":[\"contract-service\"],\"revision\":1}";

  private GitHostContract() {}

  private static HttpGitHostRepositories repositories(String base) {
    ConfiguredGitHostAddress address = Fields.with(new ConfiguredGitHostAddress(), "gitHostUrl", base);
    return Fields.with(
        new HttpGitHostRepositories(RowClients.clients()),
        "gitHost", address,
        "gitHostBearer", BEARER,
        "objectMapper", new ObjectMapper(),
        "networkTimeoutMs", 5_000L);
  }

  private static HttpReleaseGitHost releaseHost(String base) {
    return Fields.with(new HttpReleaseGitHost(RowClients.clients()), "githostUrl", Optional.of(base), "bearer", BEARER);
  }

  /**
   * The merger as a fold runs it, with the target's head read answered by {@code targetSha}: the
   * state's main, where the recording expects the merge to find it.
   */
  private static HttpBackingBranchMerger merger(String base, Map<String, String> p) {
    RecordingReleaseGitHost heads = new RecordingReleaseGitHost();
    heads.headOf(
        p.get("repositoryId"), p.get("target").substring("refs/heads/".length()), p.get("targetSha"));
    return Fields.with(
        new HttpBackingBranchMerger(RowClients.clients()),
        "githostUrl", Optional.of(base),
        "bearer", BEARER,
        "gitHost", heads);
  }

  /** What every fold row sends; {@code expectedTargetSha} is the head the merger read (qits-3587). */
  private static final String FOLD_BODY =
      "{\"target\":\"{target}\",\"sources\":[\"{source}\"],"
          + "\"message\":\"fold the branch\","
          + "\"author\":{\"name\":\"qits-projects\",\"email\":\"qits-projects@qits.internal\"},"
          + "\"projectId\":\"{projectId}\",\"repoName\":\"{repoName}\","
          + "\"versionPins\":true,\"gitlinkPins\":true,\"expectedTargetSha\":\"{targetSha}\"}";

  private static BackingBranchMerger.Outcome fold(String base, Map<String, String> p) {
    return merger(base, p)
        .merge(
            p.get("repositoryId"),
            p.get("projectId"),
            p.get("repoName"),
            p.get("target"),
            List.of(p.get("source")),
            "fold the branch",
            List.of(),
            true,
            false,
            true);
  }

  private static ConsumerRow row(
      String operationId,
      String state,
      String method,
      String path,
      Map<String, String> query,
      String body,
      List<String> consumes,
      int status,
      Trigger trigger,
      ConsumerRow.Call call,
      String needs) {
    return new ConsumerRow(
        PROVIDER, APP, operationId, state, method, path, query, body == null ? null : json(body),
        consumes, status, trigger, call, needs);
  }

  static final List<ConsumerRow> ROWS =
      List.of(
          row(
              "createRepository",
              "no repository with the given id",
              "PUT",
              "/git/{repositoryId}",
              Map.of(),
              "{\"defaultBranch\":\"main\"}",
              List.of(),
              201,
              Trigger.operation("ProjectController.createRepository"),
              (base, p) -> assertTrue(repositories(base).ensure(p.get("repositoryId"), "main")),
              "PUT /git/{repositoryId} with {defaultBranch: main} answering 201 for an id it does not"
                  + " hold"),
          row(
              "describeRepository",
              "a repository exists",
              "GET",
              "/git/{repositoryId}",
              Map.of(),
              null,
              List.of("$.defaultBranch"),
              200,
              Trigger.operation("listCommitChanges"),
              (base, p) ->
                  assertNotNull(
                      repositories(base).find(p.get("repositoryId")).orElseThrow().defaultBranch()),
              "GET /git/{repositoryId} answering 200 with defaultBranch"),
          row(
              "deleteRepository",
              "a repository exists",
              "DELETE",
              "/git/{repositoryId}",
              Map.of(),
              null,
              List.of(),
              204,
              Trigger.operation("RepositoryController.delete"),
              (base, p) -> assertTrue(repositories(base).delete(p.get("repositoryId"))),
              "DELETE /git/{repositoryId} answering 204"),
          row(
              "putRepositoryNames",
              "a repository exists",
              "PUT",
              "/git/{repositoryId}/names",
              Map.of(),
              NAMES_BODY,
              List.of("$.applied"),
              200,
              Trigger.operation("RepositoryController.rename"),
              (base, p) ->
                  assertEquals(
                      GitHostRepositories.NamesOutcome.APPLIED,
                      repositories(base)
                          .putNames(
                              p.get("repositoryId"),
                              "contract-project",
                              "contract",
                              List.of("contract-service"),
                              1)),
              "PUT /git/{repositoryId}/names answering 200 with applied for a repository it stores"),
          row(
              "putRepositoryNames",
              "no repository with the given id",
              "PUT",
              "/git/{repositoryId}/names",
              Map.of(),
              NAMES_BODY,
              List.of(),
              404,
              Trigger.schedule("GitHostNameReconcile.reconcile"),
              (base, p) ->
                  assertEquals(
                      GitHostRepositories.NamesOutcome.NOT_STORED,
                      repositories(base)
                          .putNames(
                              p.get("repositoryId"),
                              "contract-project",
                              "contract",
                              List.of("contract-service"),
                              1)),
              "PUT /git/{repositoryId}/names answering 404 for an id it does not store"),
          row(
              "getRepositoryTree",
              "a repository with files on main",
              "GET",
              "/githost/api/repositories/{repositoryId}/tree",
              Map.of("rev", "{rev}"),
              null,
              List.of("$.paths[*]"),
              200,
              Trigger.schedule("GitHostReleaseExecutor.announce"),
              (base, p) -> {
                ReleaseGitHost.Answer<List<String>> answer =
                    releaseHost(base).tree(p.get("repositoryId"), p.get("rev"));
                assertTrue(answer.ok(), answer.detail());
                assertFalse(answer.value().isEmpty());
              },
              "GET .../tree?rev={rev} answering 200 with paths[] of at least one file"),
          row(
              "getRepositoryFile",
              "a repository with files on main",
              "GET",
              "/githost/api/repositories/{repositoryId}/file",
              Map.of("rev", "{rev}", "path", "{path}"),
              null,
              List.of("$.binary", "$.content"),
              200,
              Trigger.schedule("GitHostReleaseExecutor.announce"),
              (base, p) -> {
                ReleaseGitHost.Answer<String> answer =
                    releaseHost(base).file(p.get("repositoryId"), p.get("rev"), p.get("path"));
                assertTrue(answer.ok(), answer.detail());
              },
              "GET .../file?rev={rev}&path={path} answering 200 with binary=false and content for a"
                  + " text file"),
          row(
              "getTree",
              "a wrapper repository with a submodule",
              "GET",
              "/git/{projectId}/{repoName}/tree/{rev}/{directory}",
              Map.of(),
              null,
              List.of("$.entries[*].name", "$.entries[*].sha", "$.entries[*].mode"),
              200,
              Trigger.schedule("GitHostReleaseExecutor.unresolvablePin"),
              (base, p) -> {
                ReleaseGitHost.Answer<String> answer =
                    releaseHost(base)
                        .gitlinkAt(
                            p.get("projectId"),
                            p.get("repoName"),
                            p.get("rev"),
                            p.get("directory") + "/" + p.get("submodule"));
                assertTrue(answer.ok(), answer.detail());
                assertNotNull(answer.value(), "the recorded directory holds the submodule's gitlink");
              },
              "GET /git/{projectId}/{repoName}/tree/{rev}/{directory} answering 200 with entries[]"
                  + " holding a mode 160000 entry named {submodule}"),
          row(
              "getRootTree",
              "a repository with files on main",
              "GET",
              "/git/{projectId}/{repoName}/tree/{sha}",
              Map.of(),
              null,
              List.of(),
              200,
              Trigger.schedule("GitHostReleaseExecutor.unresolvablePin (resolves)"),
              (base, p) -> {
                ReleaseGitHost.Answer<Boolean> answer =
                    releaseHost(base).resolves(p.get("projectId"), p.get("repoName"), p.get("sha"));
                assertTrue(answer.ok(), answer.detail());
                assertTrue(answer.value());
              },
              "GET /git/{projectId}/{repoName}/tree/{sha} answering 200 for a commit it holds"),
          row(
              "containsCommit",
              "a repository whose main contains a commit",
              "GET",
              "/githost/api/repositories/{repositoryId}/contains",
              Map.of("commit", "{commit}", "in", "{in}"),
              null,
              List.of("$.contains"),
              200,
              Trigger.schedule("ReleaseRequests.settleTagsOnMain"),
              (base, p) -> {
                ReleaseGitHost.Answer<Boolean> answer =
                    releaseHost(base).contains(p.get("repositoryId"), p.get("commit"), p.get("in"));
                assertTrue(answer.ok(), answer.detail());
              },
              "GET .../contains?commit={commit}&in={in} answering 200 with contains"),
          row(
              "containsCommit",
              "a repository whose main contains a commit",
              "GET",
              "/githost/api/repositories/{repositoryId}/contains",
              Map.of("commit", "{commit}", "in", "{in}"),
              null,
              List.of("$.contains", "$.commit"),
              200,
              Trigger.schedule("ReleaseRequests.execute"),
              (base, p) -> {
                ReleaseGitHost.Answer<ReleaseGitHost.Containment> answer =
                    releaseHost(base)
                        .containment(p.get("repositoryId"), p.get("commit"), p.get("in"));
                assertTrue(answer.ok(), answer.detail());
              },
              "GET .../contains?commit={commit}&in={in} answering 200 with contains and the"
                  + " resolved commit"),
          row(
              "commitFiles",
              "a repository with files on main",
              "POST",
              "/githost/api/repositories/{repositoryId}/commits",
              Map.of(),
              "{\"ref\":\"refs/heads/main\","
                  + "\"message\":\"release(2026.101.120000): stamp the version\","
                  + "\"files\":{\"pom.xml\":\"<project>\\n  <version>2026.101.120000</version>\\n</project>\\n\"},"
                  + "\"author\":{\"name\":\"qits-projects\",\"email\":\"qits-projects@qits.internal\"},"
                  + "\"projectId\":\"{projectId}\",\"repoName\":\"{repoName}\","
                  + "\"parent\":\"{sha}\",\"expectedOld\":\"{sha}\"}",
              List.of("$.sha"),
              200,
              Trigger.schedule("GitHostReleaseExecutor.release"),
              (base, p) -> {
                ReleaseGitHost.Answer<String> answer =
                    releaseHost(base)
                        .commit(
                            p.get("repositoryId"),
                            p.get("projectId"),
                            p.get("repoName"),
                            "refs/heads/main",
                            p.get("sha"),
                            p.get("sha"),
                            "release(2026.101.120000): stamp the version",
                            Map.of("pom.xml", "<project>\n  <version>2026.101.120000</version>\n</project>\n"),
                            Map.of());
                assertTrue(answer.ok(), answer.detail());
              },
              "POST .../commits answering 200 with the new commit's sha"),
          row(
              "createTag",
              "a repository with files on main",
              "POST",
              "/githost/api/repositories/{repositoryId}/tags",
              Map.of(),
              "{\"name\":\"2026.101.120000\",\"sha\":\"{sha}\","
                  + "\"message\":\"release 2026.101.120000\","
                  + "\"author\":{\"name\":\"qits-projects\",\"email\":\"qits-projects@qits.internal\"},"
                  + "\"projectId\":\"{projectId}\",\"repoName\":\"{repoName}\"}",
              List.of("$.sha"),
              201,
              Trigger.schedule("GitHostReleaseExecutor.release"),
              (base, p) -> {
                ReleaseGitHost.TagAnswer answer =
                    releaseHost(base)
                        .tag(
                            p.get("repositoryId"),
                            p.get("projectId"),
                            p.get("repoName"),
                            "2026.101.120000",
                            p.get("sha"),
                            "release 2026.101.120000");
                assertEquals(ReleaseGitHost.TagResult.CREATED, answer.result(), answer.detail());
              },
              "POST .../tags answering 201 with the tag's sha"),
          row(
              "deleteBranch",
              "a repository with a side branch",
              "DELETE",
              "/githost/api/repositories/{repositoryId}/branches/{branch}",
              Map.of("projectId", "{projectId}", "repoName", "{repoName}"),
              null,
              List.of(),
              204,
              Trigger.schedule("GitHostReleaseExecutor.deleteConsumedBranches"),
              (base, p) ->
                  releaseHost(base)
                      .deleteBranch(
                          p.get("repositoryId"), p.get("projectId"), p.get("repoName"), p.get("branch")),
              "DELETE .../branches/{branch}?projectId&repoName answering 204"),
          row(
              "mergeBranches",
              "a repository with a branch to fold",
              "POST",
              "/githost/api/repositories/{repositoryId}/merges",
              Map.of(),
              FOLD_BODY,
              List.of(
                  "$.outcome",
                  "$.sha",
                  "$.parents[*]",
                  "$.resolved",
                  "$.resolvedVersions",
                  "$.resolvedGitlinks"),
              200,
              Trigger.schedule("ReleaseRequests.fold"),
              (base, p) -> {
                BackingBranchMerger.Outcome outcome = fold(base, p);
                assertTrue(outcome.folded(), outcome.detail());
              },
              "POST .../merges answering 200 with outcome merged or fast-forward, sha and parents[]"),
          row(
              "mergeBranches",
              "a repository with a branch that conflicts with main",
              "POST",
              "/githost/api/repositories/{repositoryId}/merges",
              Map.of(),
              FOLD_BODY,
              List.of(
                  "$.error",
                  "$.target",
                  "$.conflicts[*].path",
                  "$.conflicts[*].head",
                  "$.conflicts[*].headSha",
                  "$.conflicts[*].reason",
                  "$.conflicts[*].kind"),
              409,
              Trigger.schedule("ReleaseRequests.fold"),
              (base, p) -> {
                BackingBranchMerger.Outcome outcome = fold(base, p);
                assertEquals(BackingBranchMerger.Result.CONFLICT, outcome.result(), outcome.detail());
                assertFalse(outcome.conflicts().isEmpty());
              },
              "POST .../merges answering 409 with error merge-conflict, target and conflicts[]"),
          // qits-3587: the target moved off the head the merger read, on every read — the merge is
          // asked again after each, and after the last the fold is the sweep's to ask again.
          row(
                  "mergeBranches",
                  "a repository whose fold target moved on",
                  "POST",
                  "/githost/api/repositories/{repositoryId}/merges",
                  Map.of(),
                  FOLD_BODY,
                  List.of("$.error"),
                  409,
                  Trigger.schedule("ReleaseRequests.fold"),
                  (base, p) -> {
                    BackingBranchMerger.Outcome outcome = fold(base, p);
                    assertEquals(
                        BackingBranchMerger.Result.UNREACHABLE, outcome.result(), outcome.detail());
                    assertTrue(outcome.detail().contains("ref-moved"), outcome.detail());
                  },
                  "POST .../merges with a stale expectedTargetSha answering 409 with error ref-moved")
              .withExact("$.error"),
          // The read every merge makes first (qits-3587), and the releasable-branch read.
          row(
              "getBranch",
              "a repository with a side branch",
              "GET",
              "/githost/api/repositories/{repositoryId}/branches/{branch}",
              Map.of(),
              null,
              List.of("$.sha"),
              200,
              Trigger.schedule("ReleaseRequests.fold"),
              (base, p) -> {
                ReleaseGitHost.Answer<String> head =
                    releaseHost(base).head(p.get("repositoryId"), p.get("branch"));
                assertTrue(head.ok(), head.detail());
                assertNotNull(head.value());
              },
              "GET .../branches/{branch} answering 200 with the branch's sha"),
          row(
                  "getBranch",
                  "a repository without the given branch",
                  "GET",
                  "/githost/api/repositories/{repositoryId}/branches/{branch}",
                  Map.of(),
                  null,
                  List.of("$.error"),
                  404,
                  Trigger.schedule("ReleaseRequests.fold"),
                  (base, p) ->
                      assertTrue(
                          releaseHost(base)
                              .head(p.get("repositoryId"), p.get("branch"))
                              .noSuchBranch()),
                  "GET .../branches/{branch} answering 404 with error no-such-branch")
              .withExact("$.error"));
}
