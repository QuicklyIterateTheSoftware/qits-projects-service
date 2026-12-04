package eu.wohlben.qits.projects.releasehost;

import static io.restassured.RestAssured.given;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import eu.wohlben.qits.eventstream.control.EventFrame;
import eu.wohlben.qits.projects.bus.BuildStatusListener;
import eu.wohlben.qits.projects.control.ReleaseRequests;
import eu.wohlben.qits.projects.entity.Project;
import eu.wohlben.qits.projects.entity.ReleaseRequest;
import eu.wohlben.qits.projects.entity.ReleasedTagPendingMerge;
import eu.wohlben.qits.projects.entity.Repository;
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
 * <b>An own red rejects a request even where no CI gate is configured</b> (qits-3130).
 *
 * <p>The released half of qits-3130 (b3d34b7e, {@code ReleaseGates.resolveForFold}) makes a fold
 * that declares a QA pipeline CI-gated when {@code main} declares none. This is the other half: a
 * QA run qits-ci composed for this very fold that came back red is a verdict about it, whatever the
 * gate set says. On qits-integrations-golib-rr-1 the first fold (ab1330f7) was held only by the
 * config-directory approval while its QA run 01a24084 went red, and it stayed PENDING instead of
 * REJECTED, because with no CI gate no verdict was read at all.
 */
@QuarkusTest
@TestSecurity(user = "dev", roles = "qits:admin")
public class OwnRedWithoutCiGateTest {

  @Inject BuildStatusListener listener;

  @Inject ReleaseRequests releaseRequests;

  @Inject FakeActiveBuilds activeBuilds;

  @Inject FakeCiRunLineage lineage;

  @Inject RecordingReleaseExecutor executor;

  @Inject RecordingBackingBranchMerger merger;

  @Inject RecordingReleaseGitHost gitHost;

  @Inject RecordingFoldChanges foldChanges;

  /** The template skeleton a new repository's main is: a repository.yml and no release.yml. */
  private static final Map<String, String> SKELETON_MAIN =
      Map.of(".config/qits/repository.yml", "role: golib\n", "README.md", "a new library\n");

  private String repoId;
  private String projectId;

  @BeforeEach
  void seed() {
    activeBuilds.reset();
    activeBuilds.answer(Optional.of(0));
    lineage.reset();
    executor.reset();
    merger.reset();
    gitHost.reset();
    foldChanges.reset();
    repoId = "own-red-repo-" + UUID.randomUUID();
    projectId = "own-red-project-" + UUID.randomUUID();
    QuarkusTransaction.requiringNew()
        .run(
            () -> {
              Project project = new Project();
              project.id = projectId;
              project.name = "own-red";
              project.slug = "own-red-" + UUID.randomUUID();
              project.persist();
              Repository repository = new Repository();
              repository.id = repoId;
              repository.project = project;
              repository.mainBranch = "main";
              repository.persist();
            });
    gitHost.treeFor(repoId, "refs/heads/main", SKELETON_MAIN);
  }

  @AfterEach
  void dropTheFixturesRequests() {
    foldChanges.reset();
    gitHost.reset();
    QuarkusTransaction.requiringNew()
        .run(
            () -> {
              eu.wohlben.qits.projects.entity.ReleasePipelineRun.delete("repoId = ?1", repoId);
              ReleaseRequest.delete("projectId = ?1", projectId);
              ReleasedTagPendingMerge.delete("repoId = ?1", repoId);
            });
  }

  /**
   * <b>An own red rejects even with no CI gate</b>: the first golib fold, held by the
   * config-directory approval while its QA run went red, stayed PENDING instead of REJECTED.
   */
  @Test
  void anOwnRedRejectsAFoldEvenWhereNoCiGateIsConfigured() {
    foldChanges.changes(
        repoId, List.of(RecordingFoldChanges.file("ADDED", ".config/qits/repository.yml", null)));
    String id = create("work");
    String merged = mergedShaOf(id);
    releaseRequests.sweep();
    assertEquals("PENDING", stateOf(id), "held for the config-directory approval");

    String red = run("red");
    verdict("BuildFailed", merged, red, ",\"outcome\":\"FAILED\"");
    awaitState(id, "REJECTED");
    assertTrue(detailOf(id).contains(red), detailOf(id));
    assertEquals(0, executor.calls().size());
  }

  /** Unchanged: a fold that declares no pipeline on a main that declares none is ungated. */
  @Test
  void aFoldDeclaringNoPipelineOnAnUngatedMainStillReleasesAtOnce() {
    String id = create("work");
    awaitState(id, "RELEASED");
    assertEquals(1, executor.calls().size());
  }

  // -----------------------------------------------------------------------------------------------

  private String base() {
    return "/projects/api/repositories/" + repoId + "/release-requests";
  }

  private String create(String branch) {
    return given()
        .contentType(ContentType.JSON)
        .body("{\"branch\":\"" + branch + "\",\"summary\":\"a first release\"}")
        .post(base())
        .then()
        .statusCode(200)
        .extract()
        .path("request.id");
  }

  private void verdict(String name, String sha, String runId, String extra) {
    listener.onFrame(
        new EventFrame(
            UUID.randomUUID().toString(),
            name,
            Instant.now(),
            "{\"branch\":\"" + BackingBranches.atFold(repoId, sha) + "\",\"commitSha\":\"" + sha
                + "\",\"repoId\":\"" + repoId + "\",\"runId\":\"" + runId + "\"" + extra + "}",
            null,
            null,
            null));
  }

  private String stateOf(String id) {
    return given().get(base() + "/" + id).then().statusCode(200).extract().path("request.state");
  }

  private String mergedShaOf(String id) {
    return given().get(base() + "/" + id).then().statusCode(200).extract().path("request.mergedSha");
  }

  private String detailOf(String id) {
    String detail = given().get(base() + "/" + id).then().extract().path("request.detail");
    return detail == null ? "" : detail;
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

  private static String run(String what) {
    return "run-" + what + "-" + UUID.randomUUID();
  }
}
