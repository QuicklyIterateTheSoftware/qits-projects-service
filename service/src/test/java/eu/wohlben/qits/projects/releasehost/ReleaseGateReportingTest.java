package eu.wohlben.qits.projects.releasehost;

import static io.restassured.RestAssured.given;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import eu.wohlben.qits.eventstream.control.EventFrame;
import eu.wohlben.qits.projects.bus.BuildStatusListener;
import eu.wohlben.qits.projects.control.ReleaseGitHost;
import eu.wohlben.qits.projects.entity.Project;
import eu.wohlben.qits.projects.entity.ReleaseRequest;
import eu.wohlben.qits.projects.entity.ReleasedTagPendingMerge;
import eu.wohlben.qits.projects.entity.Repository;
import eu.wohlben.qits.projects.entity.RepositoryArchetype;
import io.quarkus.narayana.jta.QuarkusTransaction;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.security.TestSecurity;
import io.restassured.http.ContentType;
import jakarta.inject.Inject;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * What a request <b>says</b> about the gates it is held by. With one unconditional gate there was
 * nothing to report; with a set there are three states a person can now see that did not exist —
 * waiting on a build, waiting on a person, and waiting on nothing.
 *
 * <p>The load-bearing assertion is the last one: <b>{@code UNKNOWN} is not {@code PENDING}</b>, and a
 * set that could not be read is not an empty one.
 */
@QuarkusTest
@TestSecurity(user = "dev", roles = "qits:admin")
public class ReleaseGateReportingTest {

  @Inject BuildStatusListener listener;

  @Inject FakeActiveBuilds activeBuilds;

  @Inject RecordingReleaseExecutor executor;

  @Inject RecordingBackingBranchMerger merger;

  @Inject RecordingReleaseGitHost gitHost;

  @Inject FakePublishRuns publishRuns;

  @Inject eu.wohlben.qits.projects.control.ReleaseFinalization finalization;

  @Inject eu.wohlben.qits.projects.control.ReleaseRequests releaseRequests;

  private String repoId;
  private String projectId;

  @BeforeEach
  void seed() {
    activeBuilds.reset();
    executor.reset();
    merger.reset();
    gitHost.reset();
    publishRuns.reset();
    activeBuilds.answer(Optional.of(0));
    repoId = "gate-report-repo-" + UUID.randomUUID();
    projectId = "gate-report-project-" + UUID.randomUUID();
    QuarkusTransaction.requiringNew()
        .run(
            () -> {
              Project project = new Project();
              project.id = projectId;
              project.name = "gate-report";
              project.slug = "gate-report-" + UUID.randomUUID();
              project.persist();
              Repository repository = new Repository();
              repository.id = repoId;
              repository.project = project;
              repository.mainBranch = "main";
              repository.archetype = RepositoryArchetype.SERVICE;
              repository.persist();
            });
  }

  @AfterEach
  void dropTheFixturesRequests() {
    QuarkusTransaction.requiringNew()
        .run(
            () -> {
              ReleaseRequest.delete("projectId = ?1", projectId);
              ReleasedTagPendingMerge.delete("repoId = ?1", repoId);
            });
  }

  @Test
  public void aCiRepositoryWaitsOnItsBuildAndSaysSo() {
    gitHost.tree("refs/heads/main", RecordingReleaseGitHost.GATED_MAIN);
    String id = create("work");
    assertEquals(List.of("AUTOMATIONS", "CI"), kinds(id));
    assertEquals(
        List.of("PASSED", "PENDING"), states(id), "configured, and nothing has answered yet");

    verdict("BuildSuccessful", mergedShaOf(id), "");
    awaitState(id, "RELEASED");
    assertEquals(List.of("PASSED", "PASSED"), states(id));
  }

  @Test
  public void aRedVerdictReportsTheCiGateFailed() {
    gitHost.tree("refs/heads/main", RecordingReleaseGitHost.GATED_MAIN);
    String id = create("work");
    verdict("BuildFailed", mergedShaOf(id), ",\"outcome\":\"FAILED\"");
    awaitState(id, "REJECTED");
    assertEquals(List.of("AUTOMATIONS", "CI"), kinds(id));
    assertEquals(List.of("PASSED", "FAILED"), states(id));
  }

  /**
   * <b>And a green retry turns that same gate PASSED</b> (ticket qits-309). The gate is a fold of
   * the ledger's rows for this commit with any-red-wins, so the only thing that can take a FAILED CI
   * gate back at an unmoved fold is the red row ceasing to exist — which is exactly what a retry
   * does to the run it re-fires. Nothing here re-decides the gate: it is the same reading, over a
   * ledger with one row fewer.
   */
  @Test
  public void aGreenRetryTurnsTheFailedCiGatePassedAtTheSameFold() {
    gitHost.tree("refs/heads/main", RecordingReleaseGitHost.GATED_MAIN);
    String id = create("work");
    String merged = mergedShaOf(id);
    // Unique ids: commit_build_status is keyed on the run and nothing empties it between tests, so
    // a literal shared with another class is one primary key and one retry lineage.
    String red = "run-red-" + UUID.randomUUID();
    String green = "run-green-" + UUID.randomUUID();
    verdict("BuildFailed", merged, red, null, ",\"outcome\":\"FAILED\"");
    awaitState(id, "REJECTED");
    assertEquals(List.of("PASSED", "FAILED"), states(id));

    verdict("BuildSuccessful", merged, green, red, "");
    awaitState(id, "RELEASED");

    assertEquals(
        List.of("AUTOMATIONS", "CI"), kinds(id), "the same gate set, read from the same main");
    assertEquals(
        List.of("PASSED", "PASSED"), states(id), "a superseded red is not a verdict about this fold");
  }

  @Test
  public void aRepositoryWaitingOnAPersonSaysThatInsteadOfSayingBuild() {
    gitHost.tree("refs/heads/main", Map.of(".config/qits/release-requests.yml", "manual-review: true\n"));
    String id = create("work");
    assertEquals(
        List.of("AUTOMATIONS", "APPROVAL"), kinds(id), "approval with no build in front of it");
    assertEquals(List.of("PASSED", "PENDING"), states(id));
    assertTrue(
        detailOf(id).contains("approve"),
        "and the sentence names the gate rather than a verdict: " + detailOf(id));
  }

  @Test
  public void aRepositoryConfiguringNothingWaitsOnNothingAndReleasesAtOnce() {
    gitHost.tree("refs/heads/main", Map.of("README.md", "a repository that configures no gate"));
    String id = create("work");
    awaitState(id, "RELEASED");
    // Nothing main configures; the automations gate is qits-maintenance's, and nothing applied.
    assertEquals(List.of("AUTOMATIONS"), kinds(id), "and it reads as done rather than unfinished");
    assertEquals(List.of("PASSED"), states(id));
  }

  /**
   * <b>A fold that brings the first QA declaration is held by CI</b> (qits-3130). {@code
   * qits-integrations-golib-rr-1}: main had no {@code release.yml}, the fold added one, qits-ci built
   * a QA run from it, and the request released before that run failed.
   */
  @Test
  public void aFoldDeclaringTheFirstQaPipelineWaitsForItsRunAndARedOneRejects() {
    gitHost.tree("refs/heads/main", Map.of("README.md", "a new repository with no release.yml"));
    String fold = RecordingBackingBranchMerger.freshSha();
    gitHost.tree(fold, RecordingReleaseGitHost.GATED_MAIN);
    merger.answer(
        eu.wohlben.qits.projects.control.BackingBranchMerger.Outcome.merged(
            fold, List.of("refs/heads/main", "refs/heads/work")));

    String id = create("work");
    assertEquals(fold, mergedShaOf(id));
    releaseRequests.sweep();
    assertEquals("PENDING", stateOf(id), "the fold's QA run has not answered yet");
    assertEquals(0, executor.calls().size(), "nothing is tagged before QA answers");

    verdict("BuildFailed", fold, ",\"outcome\":\"FAILED\"");
    awaitState(id, "REJECTED");
    assertEquals(0, executor.calls().size(), "a red QA run never releases");
  }

  @Test
  public void aFoldDeclaringTheFirstQaPipelineReleasesOnAGreenRun() {
    gitHost.tree("refs/heads/main", Map.of("README.md", "a new repository with no release.yml"));
    String fold = RecordingBackingBranchMerger.freshSha();
    gitHost.tree(fold, RecordingReleaseGitHost.GATED_MAIN);
    merger.answer(
        eu.wohlben.qits.projects.control.BackingBranchMerger.Outcome.merged(
            fold, List.of("refs/heads/main", "refs/heads/work")));

    String id = create("work");
    assertEquals("PENDING", stateOf(id));
    verdict("BuildSuccessful", fold, "");
    awaitState(id, "RELEASED");
  }

  @Test
  public void aFoldThatCannotBeReadHoldsARequestMainLeavesUngated() {
    gitHost.tree("refs/heads/main", Map.of("README.md", "a new repository with no release.yml"));
    String fold = RecordingBackingBranchMerger.freshSha();
    merger.answer(
        eu.wohlben.qits.projects.control.BackingBranchMerger.Outcome.merged(
            fold, List.of("refs/heads/main", "refs/heads/work")));
    gitHost.failTreeWith(ReleaseGitHost.Answer.failedRetryable("qits-githost answered 503"));
    try {
      String id = create("work");
      releaseRequests.sweep();
      assertEquals("PENDING", stateOf(id), "an unread fold releases nothing");
      assertEquals(0, executor.calls().size());
    } finally {
      gitHost.failTreeWith(null);
    }
  }

  @Test
  public void aDeploymentGateIsReportedOnARequestThatHasAlreadyReleased() {
    gitHost.tree(
        "refs/heads/main",
        Map.of(
            RecordingReleaseGitHost.RELEASE_CONFIG, RecordingReleaseGitHost.GATING_RELEASE_CONFIG,
            ".config/qits/deployments.yml", "resources: []\n"));
    String id = create("work");
    assertEquals(List.of("AUTOMATIONS", "CI", "DEPLOYMENT"), kinds(id));

    verdict("BuildSuccessful", mergedShaOf(id), "");
    awaitState(id, "RELEASED");
    // Released, and main has not been finalized: "waiting on its deployment" is a real state today
    // and this is the first thing that says it.
    assertEquals(List.of("PASSED", "PASSED", "PENDING"), states(id));

    QuarkusTransaction.requiringNew()
        .run(
            () ->
                ReleasedTagPendingMerge.update(
                    "mergedAt = ?1 where repoId = ?2", Instant.now(), repoId));
    assertEquals(List.of("PASSED", "PASSED", "PASSED"), states(id), "the deployment reached main");
  }

  /**
   * <b>The publish gate appears when the release declares one, and it is the released tree that
   * says so.</b> Nothing at {@code main} can answer it — the pipeline that has to go green is the
   * one the released commit declared — so the gate is reported from the moment a tag exists and
   * never before, which is why this test releases first and stages the tag's tree second.
   */
  @Test
  public void aPublishGateIsReportedOnceTheReleasedTreeDeclaresAPipeline() {
    gitHost.tree("refs/heads/main", RecordingReleaseGitHost.GATED_MAIN);
    String id = create("work");
    assertEquals(
        List.of("AUTOMATIONS", "CI"),
        kinds(id),
        "before the tag, nothing has declared a publish gate");

    verdict("BuildSuccessful", mergedShaOf(id), "");
    awaitState(id, "RELEASED");
    String version = versionOf(id);
    gitHost.tree(
        "refs/tags/" + version,
        Map.of(
            "pom.xml", "irrelevant",
            RecordingReleaseGitHost.RELEASE_CONFIG, RecordingReleaseGitHost.GATING_RELEASE_CONFIG));
    // Whether the archetype composes a release run is qits-ci's answer and never this service's,
    // so the declaration alone stamps no gate — the port has to say yes.
    publishRuns.answer(Optional.of(true));

    // The catch-up is what asks the question for a tag nothing has decided about yet.
    finalization.sweep();

    assertEquals(
        List.of("AUTOMATIONS", "CI", "PUBLISH"),
        kinds(id),
        "the release declared one, so it is reported");
    assertEquals(
        List.of("PASSED", "PASSED", "PENDING"), states(id), "and its run has not reported yet");

    listener.onFrame(
        new EventFrame(
            UUID.randomUUID().toString(),
            "BuildFailed",
            Instant.now(),
            "{\"branch\":\""
                + version
                + "\",\"commitSha\":\"released-sha\",\"repoId\":\""
                + repoId
                + "\",\"runId\":\"run-publish\",\"outcome\":\"FAILED\"}",
            null,
            null,
            null));

    assertEquals(
        List.of("PASSED", "PASSED", "FAILED"), states(id), "a red publish run is a failed gate");
    assertEquals("RELEASED", stateOf(id), "on a request that is still open, and stays so");
  }

  @Test
  public void aConfigurationThatCannotBeReadIsUnknownAndNeverPending() {
    gitHost.mainUnreadable();
    String id = create("work");
    assertEquals(
        List.of("AUTOMATIONS", "CI", "APPROVAL", "PUBLISH", "DEPLOYMENT"),
        kinds(id),
        "never an empty list");
    // Every kind main configures is UNKNOWN; the automations gate is not read from main, so it
    // reports its own answer — here, that nothing applied.
    assertEquals(List.of("PASSED", "UNKNOWN", "UNKNOWN", "UNKNOWN", "UNKNOWN"), states(id));
    assertEquals("PENDING", stateOf(id), "held, and not rejected either: nothing refused it");
    assertEquals(0, executor.calls().size());
  }

  /**
   * <b>A gate configuration the git host failed to give is read again on the next pass</b>
   * (qits-2793). qits-landing-app-rr-315 sat PENDING on "The gate configuration at refs/heads/main
   * could not be read: qits-githost answered 421" after its build was green. Here the green verdict
   * lands while main cannot be read, so it releases nothing; once the git host answers, the sweep
   * alone — the scheduled pass, with no new event — reads main again and releases it.
   */
  @Test
  public void aGateReadTheGitHostFailedIsReadAgainOnTheNextSweep() {
    // The fake answers a staged main even past failTreeWith, so main is unstaged first: every tree
    // read, main's gate read included, then gets the git host's 421.
    gitHost.mainUnreadable();
    gitHost.failTreeWith(
        ReleaseGitHost.Answer.failedRetryable(
            "qits-githost answered 421: `githost` is served only by the private edge"));
    String id = create("work");
    verdict("BuildSuccessful", mergedShaOf(id), "");
    for (int pass = 0; pass < 2; pass++) {
      releaseRequests.sweep();
      assertEquals("PENDING", stateOf(id), "an unread configuration releases nothing");
      assertEquals(List.of("PASSED", "UNKNOWN"), states(id).subList(0, 2));
      assertEquals(0, executor.calls().size());
    }

    gitHost.failTreeWith(null);
    gitHost.tree("refs/heads/main", RecordingReleaseGitHost.GATED_MAIN);
    releaseRequests.sweep();

    awaitState(id, "RELEASED");
    assertEquals(List.of("PASSED", "PASSED"), states(id));
  }

  // -----------------------------------------------------------------------------------------------

  private String base() {
    return "/projects/api/repositories/" + repoId + "/release-requests";
  }

  private String create(String branch) {
    return given()
        .contentType(ContentType.JSON)
        .body("{\"branch\":\"" + branch + "\",\"summary\":\"a reported release\"}")
        .post(base())
        .then()
        .statusCode(200)
        .extract()
        .path("request.id");
  }

  private List<String> kinds(String id) {
    return given().get(base() + "/" + id).then().statusCode(200).extract().path("request.gates.kind");
  }

  private List<String> states(String id) {
    return given()
        .get(base() + "/" + id)
        .then()
        .statusCode(200)
        .extract()
        .path("request.gates.state");
  }

  private void verdict(String name, String sha, String extra) {
    verdict(name, sha, "run-" + UUID.randomUUID(), null, extra);
  }

  /**
   * The same with the run pinned, and optionally saying which run it re-fires — {@code qits ci
   * retry}'s shape. A retry is about <em>which</em> run answered, so both ends of the lineage have
   * to be nameable; the helper above mints a random id, which is right for every other test here.
   */
  private void verdict(String name, String sha, String runId, String retryOfRunId, String extra) {
    listener.onFrame(
        new EventFrame(
            UUID.randomUUID().toString(),
            name,
            Instant.now(),
            "{\"branch\":\"" + BackingBranches.atFold(repoId, sha) + "\",\"commitSha\":\""
                + sha
                + "\",\"repoId\":\""
                + repoId
                + "\""
                + (retryOfRunId == null ? "" : ",\"retryOfRunId\":\"" + retryOfRunId + "\"")
                + ",\"runId\":\""
                + runId
                + "\""
                + extra
                + "}",
            null,
            null,
            null));
  }

  private String stateOf(String id) {
    return given().get(base() + "/" + id).then().statusCode(200).extract().path("request.state");
  }

  private String detailOf(String id) {
    String detail = given().get(base() + "/" + id).then().extract().path("request.detail");
    return detail == null ? "" : detail;
  }

  private String versionOf(String id) {
    return given().get(base() + "/" + id).then().statusCode(200).extract().path("request.version");
  }

  private String mergedShaOf(String id) {
    return given().get(base() + "/" + id).then().statusCode(200).extract().path("request.mergedSha");
  }

  private void awaitState(String id, String expected) {
    long deadline = System.currentTimeMillis() + 10_000;
    String last = null;
    while (System.currentTimeMillis() < deadline) {
      last = stateOf(id);
      if (expected.equals(last)) {
        return;
      }
      try {
        Thread.sleep(50);
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        fail("interrupted");
      }
    }
    fail("request " + id + " never reached " + expected + "; last seen " + last);
  }
}
