package eu.wohlben.qits.projects.releasehost;

import static io.restassured.RestAssured.given;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import eu.wohlben.qits.eventstream.control.EventFrame;
import eu.wohlben.qits.projects.contracts.ContractBearers;
import eu.wohlben.qits.projects.entity.Project;
import eu.wohlben.qits.projects.entity.ReleasePriority;
import eu.wohlben.qits.projects.entity.ReleaseRequest;
import eu.wohlben.qits.projects.entity.ReleaseRequestApproval;
import eu.wohlben.qits.projects.entity.ReleaseRequestSource;
import eu.wohlben.qits.projects.entity.ReleasedTagPendingMerge;
import eu.wohlben.qits.projects.entity.Repository;
import eu.wohlben.qits.projects.entity.RepositoryArchetype;
import eu.wohlben.qits.projects.persistence.ReleaseRequestRepository;
import eu.wohlben.qits.projects.security.FakeSessionIntrospection;
import eu.wohlben.qits.projects.security.PersonCheck;
import io.quarkus.narayana.jta.QuarkusTransaction;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.security.TestSecurity;
import io.restassured.http.ContentType;
import jakarta.inject.Inject;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * <b>A dependency bump pushed onto a green, approval-waiting fold is handed on, never deleted</b>
 * (qits-3592). qits-maintenance commits a bump onto {@code
 * maintenance/automations/dependency-bump/<request>}; under a fold in flight that move is owed
 * rather than made (qits-1570), and going READY forgives the owed re-fold, so the release ships the
 * fold that was gated. Until qits-3592 the release then deleted the automation branch unpinned,
 * because the containment check skipped automation branches — and the bump commit, which nothing
 * released and nothing regenerates, was lost (qits-system-service-rr-425, fold 4690da0, bump
 * d75d4b4, 2026-12-08).
 *
 * <p>Now an automation branch is checked like any other source: one the tagged fold does not
 * contain leaves the released request and is handed on, to a request opened for it with no person
 * involved; one it does contain is deleted pinned to the head that was checked.
 *
 * <p>The whole chain runs: the shipped executor behind {@link RecordingReleaseExecutor#passThrough()},
 * against the map git host, under the real {@code ReleaseRequests}.
 */
@QuarkusTest
@TestSecurity(user = "dev", roles = "qits:admin")
public class AutomationBranchHandOnTest {

  /** qits-maintenance's machine principal — the unattended requester the suite's config names. */
  private static final String MAINTENANCE = "dev-qits-maintenance";

  @Inject eu.wohlben.qits.projects.bus.BuildStatusListener buildListener;

  @Inject eu.wohlben.qits.projects.bus.ReleaseRequestHeadListener headListener;

  @Inject FakeActiveBuilds activeBuilds;

  @Inject eu.wohlben.qits.projects.control.ReleaseRequests releaseRequests;

  @Inject RecordingReleaseExecutor executor;

  @Inject RecordingBackingBranchMerger merger;

  @Inject RecordingReleaseGitHost gitHost;

  @Inject RecordingReleaseRequestAnnouncer announcer;

  @Inject RecordingQaRunCancellations cancellations;

  private String projectId;

  /** A repository whose main says {@code manual-review: true}: green, then a person's yes. */
  private String repoId;

  private final List<String> requestIds = new ArrayList<>();

  @BeforeEach
  void seed() {
    activeBuilds.reset();
    executor.reset();
    merger.reset();
    gitHost.reset();
    announcer.reset();
    cancellations.reset();
    requestIds.clear();
    activeBuilds.answer(Optional.of(0));
    String unique = UUID.randomUUID().toString();
    projectId = "automation-hand-on-project-" + unique;
    repoId = "automation-hand-on-repo-" + unique;
    gitHost.gatedTreeFor(
        repoId,
        "refs/heads/main",
        Map.of(
            "README.md", "reviewed",
            ".config/qits/release-requests.yml", "manual-review: true\n"));
    QuarkusTransaction.requiringNew()
        .run(
            () -> {
              Project project = new Project();
              project.id = projectId;
              project.name = "automation-hand-on";
              project.slug = "automation-hand-on-" + unique;
              project.persist();
              Repository repository = new Repository();
              repository.id = repoId;
              repository.project = project;
              repository.mainBranch = "main";
              repository.archetype = RepositoryArchetype.SERVICE;
              repository.persist();
            });
  }

  /** Open requests must not outlive this class: {@code sweep()} walks every open row. */
  @AfterEach
  void dropTheFixturesRows() {
    QuarkusTransaction.requiringNew()
        .run(
            () -> {
              ReleaseRequest.delete("projectId = ?1", projectId);
              ReleasedTagPendingMerge.delete("repoId = ?1", repoId);
              if (!requestIds.isEmpty()) {
                ReleaseRequestApproval.delete("requestId in ?1", requestIds);
              }
            });
  }

  /**
   * <b>The incident, replayed.</b> A bump request — main and its dependency-bump branch — is green
   * and waits for a person's approval. A new bump commit lands on the automation branch: owed, not
   * made. The person approves the fold they read; it goes READY, the owed re-fold is forgiven and
   * the approved fold is tagged. The automation branch's head is not in that fold, so it is not
   * deleted: it leaves the released request and is handed on to a request opened for it, which
   * nobody but qits-maintenance takes part in, at the priority it had.
   */
  @Test
  public void aBumpPushedOntoAGreenFoldAwaitingApprovalIsHandedOnNotDeleted() {
    String id = greenBumpRequest();
    String automation = automationBranchOf(id);
    String gated = mergedShaOf(id);

    // The new bump commit: refs/heads/<automation> now resolves to a head the gated fold lacks.
    gitHost.doesNotContain(repoId, "refs/heads/" + automation, gated);
    headMoved(automation);

    assertEquals(List.of(), cancellations.calls(), "the green fold is kept");
    assertEquals(gated, mergedShaOf(id));
    assertNotNull(row(id).refoldOwedAt, "the re-fold is owed rather than made");

    int folds = merger.folds().size();
    approve(id, gated);

    awaitState(id, "RELEASED");
    awaitDeletions(1);
    assertEquals(1, executor.calls().size());
    assertEquals(gated, executor.calls().get(0).expectedSha(), "the approved fold is released");
    assertEquals(1, gitHost.createdTags().size(), "and tagged");
    assertTrue(
        merger.folds().subList(folds, merger.folds().size()).stream()
            .noneMatch(fold -> fold.target().equals(BackingBranches.ref(id))),
        "the owed re-fold of the released request is forgiven, never made");
    assertEquals(gated, mergedShaOf(id), "the request names the fold its tag was cut from");

    ReleaseRequest handedOn = awaitOpenRequestNaming(automation, id);
    assertNotEquals(id, handedOn.id);
    assertFalse(
        gitHost.deletedBranches().contains(automation),
        "the bump nothing released is not deleted: " + gitHost.deletedBranches());
    assertEquals(
        List.of(backingBranchOf(id)),
        gitHost.deletedBranches(),
        "only the released request's own backing branch goes");
    assertEquals(List.of("main"), sourcesOf(id), "the automation branch left the released request");

    ReleaseRequestSource carried = sourceOf(handedOn.id, automation);
    assertEquals(ReleasePriority.LOWEST, carried.priority, "a bump keeps its priority");
    assertEquals(MAINTENANCE, carried.addedBy, "and its requester");
    Boolean unattended =
        given().get(base() + "/" + handedOn.id).then().extract().path("request.unattended");
    assertTrue(unattended, "nobody but qits-maintenance takes part: no person is needed");
    assertEquals(
        List.of(MAINTENANCE),
        given().get(base() + "/" + handedOn.id).then().extract().path("request.participants"));
    assertTrue(
        merger.folds().stream()
            .anyMatch(
                fold ->
                    fold.target().equals(BackingBranches.ref(handedOn.id))
                        && fold.sources().stream().anyMatch(ref -> ref.endsWith(automation))),
        "the request it landed in folds the bump");
  }

  /**
   * <b>An automation branch the tagged fold carries is deleted, pinned to its checked head</b>
   * (qits-3592, qits-1647): no delete of a consumed source goes unguarded any more.
   */
  @Test
  public void anAutomationBranchTheTagCarriesIsDeletedPinnedToItsHead() {
    String id = greenBumpRequest();
    String automation = automationBranchOf(id);
    String gated = mergedShaOf(id);

    approve(id, gated);

    awaitState(id, "RELEASED");
    awaitDeletions(2);
    assertEquals(
        List.of(automation, backingBranchOf(id)),
        gitHost.deletedBranches(),
        "the consumed automation branch goes with the backing branch");
    RecordingReleaseGitHost.Deletion deleted =
        gitHost.deletions().stream()
            .filter(deletion -> deletion.branch().equals(automation))
            .findFirst()
            .orElseThrow();
    assertNotNull(deleted.expectedSha(), "pinned, never an unguarded delete");
    // The map git host resolves an unpushed branch to its own ref, which is the head it checked.
    assertEquals("refs/heads/" + automation, deleted.expectedSha());
    assertEquals(List.of("main", automation), sourcesOf(id), "released with the request");
    assertNull(openRequestNaming(automation, id), "and handed on nowhere");
  }

  /**
   * And the guard holds for it as it does for a person's branch: a push between the check and the
   * delete keeps the automation branch, which is handed on rather than lost.
   */
  @Test
  public void aBumpPushedBetweenTheCheckAndTheDeleteIsKeptAndHandedOn() {
    String id = greenBumpRequest();
    String automation = automationBranchOf(id);
    String gated = mergedShaOf(id);
    gitHost.pushBeforeDelete(repoId, automation, UUID.randomUUID().toString().replace("-", ""));

    approve(id, gated);

    awaitState(id, "RELEASED");
    awaitDeletions(1);
    ReleaseRequest handedOn = awaitOpenRequestNaming(automation, id);
    assertNotEquals(id, handedOn.id);
    assertEquals(List.of(backingBranchOf(id)), gitHost.deletedBranches());
    assertEquals(List.of("main"), sourcesOf(id));
    assertEquals(ReleasePriority.LOWEST, sourceOf(handedOn.id, automation).priority);
  }

  /**
   * <b>A handed-on bump is not dropped with a person's source</b> (qits-3592). qits-1764 drops a
   * request's own automation branches when a person's source leaves, because each sits on a fold
   * carrying that source. A bump handed on from a released request names that request, sits on its
   * tagged fold and carries nothing of this one's sources: dropping it would lose the commit the
   * hand-on exists to keep. The request's own automation branch still goes.
   */
  @Test
  public void aHandedOnBumpStaysWhenAPersonsSourceIsDeleted() {
    String id = releaseRequests.request(repoId, "work", "alice", null).id();
    requestIds.add(id);
    assertEquals(id, releaseRequests.request(repoId, "other", "bob", null).id());
    String own = automationBranchOf(id);
    String handedOn = automationBranchOf(UUID.randomUUID().toString());
    releaseRequests.addSource(id, own, MAINTENANCE, "LOWEST");
    releaseRequests.addSource(id, handedOn, MAINTENANCE, "LOWEST");

    releaseRequests.onBranchDeleted(repoId, "other");

    assertEquals(
        List.of("main", handedOn, "work"),
        sourcesOf(id),
        "the request's own automation branch went; the handed-on bump stays");
  }

  // ---------------------------------------------------------------------------------------------
  // Driving it
  // ---------------------------------------------------------------------------------------------

  /**
   * A bump request as qits-maintenance opens one — main, then its own dependency-bump branch joined
   * at LOWEST — folded, QA green at the fold, and PENDING on the person's approval.
   */
  private String greenBumpRequest() {
    String id =
        given()
            .header("Authorization", ContractBearers.caller(MAINTENANCE, "qits:system"))
            .contentType(ContentType.JSON)
            .body("{\"branch\":\"main\",\"priority\":\"LOWEST\"}")
            .post(base())
            .then()
            .statusCode(200)
            .extract()
            .path("request.id");
    requestIds.add(id);
    given()
        .header("Authorization", ContractBearers.caller(MAINTENANCE, "qits:system"))
        .contentType(ContentType.JSON)
        .body("{\"branch\":\"" + automationBranchOf(id) + "\",\"priority\":\"LOWEST\"}")
        .post(base() + "/" + id + "/sources")
        .then()
        .statusCode(200);
    String merged = mergedShaOf(id);
    assertNotNull(merged, "the join folds the request");
    assertEquals(merged, row(id).qaAnnouncedSha, "QA is asked for at the fold");
    executor.passThrough();
    verdict(merged);
    assertEquals("PENDING", stateOf(id), "green, waiting for a person");
    cancellations.reset();
    return id;
  }

  private void approve(String id, String sha) {
    given()
        .contentType(ContentType.JSON)
        .header("Authorization", ContractBearers.caller("ada", "qits:admin"))
        .cookie(PersonCheck.SESSION_COOKIE, FakeSessionIntrospection.admin("ada"))
        .body("{\"mergedSha\":\"" + sha + "\",\"note\":\"ship the fold I read\"}")
        .post(base() + "/" + id + "/approve")
        .then()
        .statusCode(200);
  }

  private static String automationBranchOf(String id) {
    return "maintenance/automations/dependency-bump/" + id;
  }

  private String backingBranchOf(String id) {
    return BackingBranches.of(id);
  }

  private String base() {
    return "/projects/api/repositories/" + repoId + "/release-requests";
  }

  private String mergedShaOf(String id) {
    return given().get(base() + "/" + id).then().extract().path("request.mergedSha");
  }

  private String stateOf(String id) {
    return given().get(base() + "/" + id).then().extract().path("request.state");
  }

  private static ReleaseRequest row(String id) {
    return QuarkusTransaction.requiringNew().call(() -> ReleaseRequest.findById(id));
  }

  private List<String> sourcesOf(String requestId) {
    return QuarkusTransaction.requiringNew()
        .call(
            () ->
                ReleaseRequestSource.<ReleaseRequestSource>list(
                        "requestId = ?1 order by name", requestId)
                    .stream()
                    .map(source -> source.name)
                    .toList());
  }

  private ReleaseRequestSource sourceOf(String requestId, String branch) {
    return QuarkusTransaction.requiringNew()
        .call(
            () ->
                ReleaseRequestSource.<ReleaseRequestSource>find(
                        "requestId = ?1 and name = ?2", requestId, branch)
                    .firstResult());
  }

  private ReleaseRequest openRequestNaming(String branch, String except) {
    return QuarkusTransaction.requiringNew()
        .call(
            () ->
                ReleaseRequestSource.<ReleaseRequestSource>list(
                        "name = ?1 and requestId <> ?2", branch, except)
                    .stream()
                    .map(source -> ReleaseRequest.<ReleaseRequest>findById(source.requestId))
                    .filter(
                        row ->
                            row != null
                                && repoId.equals(row.repoId)
                                && ReleaseRequestRepository.UNRELEASED.contains(row.state))
                    .findFirst()
                    .orElse(null));
  }

  /** Polled: the hand-on is made on the worker after the release has settled. */
  private ReleaseRequest awaitOpenRequestNaming(String branch, String except) {
    long deadline = System.currentTimeMillis() + 10_000;
    while (System.currentTimeMillis() < deadline) {
      ReleaseRequest found = openRequestNaming(branch, except);
      if (found != null) {
        requestIds.add(found.id);
        return found;
      }
      pause();
    }
    fail(branch + " never landed in an open request of " + repoId);
    return null;
  }

  private void awaitState(String id, String expected) {
    long deadline = System.currentTimeMillis() + 10_000;
    String last = null;
    while (System.currentTimeMillis() < deadline) {
      last = stateOf(id);
      if (expected.equals(last)) {
        return;
      }
      pause();
    }
    assertEquals(expected, last);
  }

  /** The consumed branches go after RELEASED is written, so a test reading them waits for them. */
  private void awaitDeletions(int expected) {
    long deadline = System.currentTimeMillis() + 10_000;
    while (gitHost.deletedBranches().size() < expected && System.currentTimeMillis() < deadline) {
      pause();
    }
    // Long enough for a wrong extra delete to land too.
    pause();
    assertEquals(expected, gitHost.deletedBranches().size(), "deleted: " + gitHost.deletedBranches());
  }

  private static void pause() {
    try {
      Thread.sleep(50);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      fail("interrupted");
    }
  }

  private void headMoved(String branch) {
    headListener.onFrame(
        new EventFrame(
            UUID.randomUUID().toString(),
            "SCMPublishCommit",
            Instant.now(),
            "{\"branch\":\""
                + branch
                + "\",\"repoId\":\""
                + repoId
                + "\",\"sha\":\""
                + RecordingBackingBranchMerger.freshSha()
                + "\"}",
            null,
            null,
            null));
  }

  private void verdict(String sha) {
    buildListener.onFrame(
        new EventFrame(
            UUID.randomUUID().toString(),
            "BuildSuccessful",
            Instant.now(),
            "{\"branch\":\""
                + BackingBranches.atFold(repoId, sha)
                + "\",\"commitSha\":\""
                + sha
                + "\",\"repoId\":\""
                + repoId
                + "\",\"runId\":\"run-"
                + UUID.randomUUID()
                + "\"}",
            null,
            null,
            null));
  }
}
