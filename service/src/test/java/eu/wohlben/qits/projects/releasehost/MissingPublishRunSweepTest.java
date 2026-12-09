package eu.wohlben.qits.projects.releasehost;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import eu.wohlben.qits.projects.control.ReleaseFinalization;
import eu.wohlben.qits.projects.entity.Project;
import eu.wohlben.qits.projects.entity.ReleasePipelineRun;
import eu.wohlben.qits.projects.entity.ReleaseRequest;
import eu.wohlben.qits.projects.entity.ReleasedTagPendingMerge;
import eu.wohlben.qits.projects.entity.Repository;
import eu.wohlben.qits.projects.error.DomainException;
import io.quarkus.narayana.jta.QuarkusTransaction;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.logging.Level;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * <b>The finalization sweep asks qits-ci for a publish run a release never got</b> (qits-3655), and
 * the overdue signal says so at ERROR.
 *
 * <p>The incident: qits-deployments-service-rr-311 released, qits-ci lost its {@code SCMRelease}, no
 * publish run was created and the gate sat PENDING until a person asked for the phase again. Here a
 * RELEASED request's publish-gated tag is aged past the grace with nothing in the run mirror, and
 * the sweep must ask — once per window, with {@code onlyIfMissing}, outside any transaction, never
 * throwing and never touching the gate.
 */
@QuarkusTest
public class MissingPublishRunSweepTest {

  @Inject ReleaseFinalization finalization;

  @Inject RecordingBackingBranchMerger merger;

  @Inject RecordingReleaseGitHost gitHost;

  @Inject FakePublishRuns publishRuns;

  @Inject RecordingPipelinePhaseReruns reruns;

  private String repoId;
  private String projectId;
  private String requestId;
  private String qualifiedId;
  private String tag;

  @BeforeEach
  void seed() {
    merger.reset();
    gitHost.reset();
    publishRuns.reset();
    reruns.reset();
    repoId = "publish-ask-repo-" + UUID.randomUUID();
    projectId = "publish-ask-project-" + UUID.randomUUID();
    requestId = UUID.randomUUID().toString();
    tag = "2026.1209." + (100000 + (int) (Math.random() * 800000));
    qualifiedId =
        QuarkusTransaction.requiringNew()
            .call(
                () -> {
                  Project project = new Project();
                  project.id = projectId;
                  project.name = "publish-ask";
                  project.slug = "publish-ask-" + UUID.randomUUID();
                  project.persist();
                  Repository repository = new Repository();
                  repository.id = repoId;
                  repository.project = project;
                  repository.mainBranch = "main";
                  repository.persist();
                  Instant now = Instant.now();
                  ReleaseRequest request = new ReleaseRequest();
                  request.id = requestId;
                  request.repoId = repoId;
                  request.projectId = projectId;
                  request.repoName = "publish-ask-service";
                  request.state = ReleaseRequest.State.RELEASED;
                  request.createdAt = now;
                  request.armedAt = now;
                  request.updatedAt = now;
                  request.name(311);
                  request.persist();
                  ReleasedTagPendingMerge row = new ReleasedTagPendingMerge();
                  row.id = UUID.randomUUID().toString();
                  row.repoId = repoId;
                  row.tagName = tag;
                  row.releaseRequestId = requestId;
                  row.releasedSha = RecordingBackingBranchMerger.freshSha();
                  row.releasedAt = now;
                  row.persist();
                  return request.qualifiedId;
                });
    Map<String, String> tree = new LinkedHashMap<>();
    tree.put("pom.xml", "irrelevant");
    tree.put(".config/qits/release.yml", "archetype: java-service\n");
    gitHost.tree("refs/tags/" + tag, tree);
    publishRuns.answer(Optional.of(true));
    finalization.onReleased(repoId, tag);
  }

  /** Nothing of this fixture may outlive the class: the sweep walks every ungated row. */
  @AfterEach
  void dropTheFixture() {
    reruns.reset();
    QuarkusTransaction.requiringNew()
        .run(
            () -> {
              ReleasePipelineRun.delete("releaseRequestId = ?1", requestId);
              ReleasedTagPendingMerge.delete("repoId = ?1", repoId);
              ReleaseRequest.delete("projectId = ?1", projectId);
            });
  }

  @Test
  public void aPublishGatedReleaseWithNoRunPastTheGraceIsAskedForOncePerWindow() {
    assertEquals(ReleasedTagPendingMerge.PublishState.PENDING, rowOf().publishState);
    releasedAgo(Duration.ofMinutes(7));

    finalization.sweep();

    assertEquals(
        List.of(new RecordingPipelinePhaseReruns.AskedMissing(repoId, requestId)),
        asksOfThisRequest(),
        "asked once, through the onlyIfMissing door and never the person's rerun");
    assertTrue(
        reruns.asked().stream().noneMatch(asked -> requestId.equals(asked.releaseRequestId())),
        "the person's rerun — which would retry a red run — is never what the sweep calls");

    finalization.sweep();
    assertEquals(1, asksOfThisRequest().size(), "a second sweep in the same window asks nothing");

    ReleasedTagPendingMerge row = rowOf();
    assertEquals(
        ReleasedTagPendingMerge.PublishState.PENDING, row.publishState, "the ask moves no gate");
    assertEquals("Waiting for the release run of " + tag + " to finish", row.publishDetail);
    assertNull(row.mergeRequestedAt);
    assertEquals(List.of(), merger.foldsOf("refs/heads/main"));
  }

  @Test
  public void nothingIsAskedInsideTheGrace() {
    finalization.sweep();

    assertEquals(List.of(), asksOfThisRequest(), "a run for a release this fresh is on its way");
  }

  /** Any publish run in the mirror — a red one above all — is a person's to deal with. */
  @Test
  public void aMirroredPublishRunAsksNothing() {
    mirroredPublishRun("FAILED");
    releasedAgo(Duration.ofMinutes(7));

    finalization.sweep();

    assertEquals(List.of(), asksOfThisRequest());
  }

  @Test
  public void aRefusingOrThrowingPortLeavesTheSweepAndTheGateAlone() {
    releasedAgo(Duration.ofMinutes(7));
    reruns.failMissingWith(
        new DomainException(409, "Release request x already has a publish run run-7 (FAILED)"));

    assertDoesNotThrow(() -> finalization.sweep());

    assertEquals(1, asksOfThisRequest().size());
    assertEquals(ReleasedTagPendingMerge.PublishState.PENDING, rowOf().publishState);

    releasedAgo(Duration.ofMinutes(12));
    reruns.failMissingWith(new IllegalStateException("a port bug"));

    assertDoesNotThrow(() -> finalization.sweep());

    assertEquals(2, asksOfThisRequest().size(), "the next window asks again");
    assertEquals(ReleasedTagPendingMerge.PublishState.PENDING, rowOf().publishState);
    assertNull(rowOf().mergeRequestedAt);
  }

  /**
   * <b>The overdue signal is an ERROR</b>, so qits-observability opens an issue, and the line names
   * the request's qualified id and what the sweep asked qits-ci and was answered.
   */
  @Test
  public void theOverdueSignalIsAnErrorNamingTheRequestAndTheAsk() {
    releasedAgo(Duration.ofHours(3));

    List<java.util.logging.LogRecord> logged = new CopyOnWriteArrayList<>();
    java.util.logging.Logger log =
        java.util.logging.Logger.getLogger(ReleaseFinalization.class.getName());
    java.util.logging.Handler capture = capturing(logged);
    log.addHandler(capture);
    try {
      finalization.sweep();
    } finally {
      log.removeHandler(capture);
    }

    java.util.logging.LogRecord overdue =
        logged.stream()
            .filter(entry -> format(entry).contains("has not reported for 3h"))
            .filter(entry -> format(entry).contains(tag))
            .findFirst()
            .orElseThrow(() -> new AssertionError("no overdue line: " + messages(logged)));
    String line = format(overdue);
    assertTrue(overdue.getLevel().intValue() >= Level.SEVERE.intValue(), "an ERROR: " + overdue.getLevel());
    assertTrue(line.contains(qualifiedId), line);
    assertTrue(line.contains("asked qits-ci for the missing publish run at"), line);
    assertTrue(line.contains("missing-publish-" + requestId), line);
    assertTrue(
        logged.stream()
            .anyMatch(
                entry ->
                    entry.getLevel().intValue() == Level.INFO.intValue()
                        && format(entry).contains(qualifiedId)
                        && format(entry).contains("onlyIfMissing")),
        "one INFO per ask: " + messages(logged));
    assertTrue(rowOf().publishDetail.contains("3h"), "the row's sentence is the bare one");
    assertTrue(!rowOf().publishDetail.contains("asked qits-ci"), rowOf().publishDetail);
  }

  // -----------------------------------------------------------------------------------------------
  // The fixture
  // -----------------------------------------------------------------------------------------------

  private List<RecordingPipelinePhaseReruns.AskedMissing> asksOfThisRequest() {
    return reruns.askedMissing().stream()
        .filter(asked -> requestId.equals(asked.releaseRequestId()))
        .toList();
  }

  private void releasedAgo(Duration ago) {
    QuarkusTransaction.requiringNew()
        .run(
            () ->
                ReleasedTagPendingMerge.update(
                    "releasedAt = ?1 where repoId = ?2 and tagName = ?3",
                    Instant.now().minus(ago),
                    repoId,
                    tag));
  }

  private void mirroredPublishRun(String status) {
    QuarkusTransaction.requiringNew()
        .run(
            () -> {
              ReleasePipelineRun run = new ReleasePipelineRun();
              run.runId = "publish-run-" + UUID.randomUUID();
              run.releaseRequestId = requestId;
              run.repoId = repoId;
              run.phase = "RELEASE";
              run.status = status;
              run.updatedAt = Instant.now();
              run.persist();
            });
  }

  private ReleasedTagPendingMerge rowOf() {
    return QuarkusTransaction.requiringNew()
        .call(
            () ->
                ReleasedTagPendingMerge.<ReleasedTagPendingMerge>find(
                        "repoId = ?1 and tagName = ?2", repoId, tag)
                    .firstResult());
  }

  private static String format(java.util.logging.LogRecord entry) {
    Object[] parameters = entry.getParameters();
    try {
      return parameters == null
          ? String.valueOf(entry.getMessage())
          : String.format(entry.getMessage(), parameters);
    } catch (RuntimeException e) {
      return String.valueOf(entry.getMessage());
    }
  }

  private static List<String> messages(List<java.util.logging.LogRecord> logged) {
    return logged.stream().map(MissingPublishRunSweepTest::format).toList();
  }

  private static java.util.logging.Handler capturing(List<java.util.logging.LogRecord> into) {
    return new java.util.logging.Handler() {
      @Override
      public void publish(java.util.logging.LogRecord entry) {
        into.add(entry);
      }

      @Override
      public void flush() {}

      @Override
      public void close() {}
    };
  }
}
