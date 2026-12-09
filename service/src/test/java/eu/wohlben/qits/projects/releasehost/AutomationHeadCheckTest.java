package eu.wohlben.qits.projects.releasehost;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import eu.wohlben.qits.projects.control.AutomationLedger;
import eu.wohlben.qits.projects.control.ReleaseGitHost;
import eu.wohlben.qits.projects.control.ReleaseRequests;
import eu.wohlben.qits.projects.entity.Project;
import eu.wohlben.qits.projects.entity.ReleaseRequest;
import eu.wohlben.qits.projects.entity.ReleaseRequestAutomationWaiver;
import eu.wohlben.qits.projects.entity.Repository;
import eu.wohlben.qits.projects.entity.RepositoryArchetype;
import eu.wohlben.qits.projects.entity.RepositoryName;
import eu.wohlben.qits.projects.maintenancehost.FakeReleaseRequestAutomations;
import io.quarkus.narayana.jta.QuarkusTransaction;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.security.TestSecurity;
import jakarta.inject.Inject;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * <b>An automation branch whose push was never folded is found by the sweep, and by a join</b>
 * (qits-3606). A push onto {@code maintenance/automations/<kind>/<request>} re-folds the request
 * only through {@code onBranchMoved}, fed by {@code SCMPublishCommit}. On 2026-12-09 that event was
 * lost: qits-deployments-service-rr-308 stood three hours on fold 4b75ec2a with its dependency-bump
 * branch at 509a4b1e, this service "Waiting for automations" (dependency-bump COMMITTED) and
 * qits-maintenance waiting for the re-fold. Nothing here calls {@code onBranchMoved}: the push is
 * the git host's head alone ({@link RecordingReleaseGitHost#pushed}), as it was that day.
 *
 * <p>The fixtures are {@link ReleaseRequestOwedRefoldTest}'s and {@link AutomationGateTest}'s: the
 * recording merger and git host, and {@link FakeReleaseRequestAutomations} scripted by repository
 * name. The fold's age is backdated on {@code armed_at} rather than the interval configured away.
 */
@QuarkusTest
@TestSecurity(user = "dev", roles = "qits:admin")
public class AutomationHeadCheckTest {

  private static final String MAINTENANCE = "dev-qits-maintenance";

  private static final String BUMP = "dependency-bump";

  @Inject ReleaseRequests releaseRequests;

  @Inject FakeActiveBuilds activeBuilds;

  @Inject RecordingReleaseExecutor executor;

  @Inject RecordingBackingBranchMerger merger;

  @Inject RecordingReleaseGitHost gitHost;

  @Inject RecordingReleaseRequestAnnouncer announcer;

  @Inject RecordingQaRunCancellations cancellations;

  @Inject FakeReleaseRequestAutomations automations;

  @Inject AutomationLedger ledger;

  private String projectId;
  private String repoId;
  private String repoName;

  private final List<String> requestIds = new ArrayList<>();

  @BeforeEach
  void seed() {
    activeBuilds.reset();
    executor.reset();
    merger.reset();
    gitHost.reset();
    announcer.reset();
    cancellations.reset();
    automations.reset();
    requestIds.clear();
    activeBuilds.answer(Optional.of(0));
    String unique = UUID.randomUUID().toString();
    projectId = "head-check-project-" + unique;
    repoId = "head-check-repo-" + unique;
    repoName = "head-check-" + unique.substring(0, 8);
    QuarkusTransaction.requiringNew()
        .run(
            () -> {
              Project project = new Project();
              project.id = projectId;
              project.name = "head-check";
              project.slug = "head-check-" + unique;
              project.persist();
              Repository repository = new Repository();
              repository.id = repoId;
              repository.project = project;
              repository.mainBranch = "main";
              repository.archetype = RepositoryArchetype.SERVICE;
              repository.persist();
              RepositoryName name = new RepositoryName();
              name.project = project;
              name.repository = repository;
              name.name = repoName;
              name.persist();
            });
  }

  /** Open requests must not outlive this class: {@code sweep()} walks every open row. */
  @AfterEach
  void dropTheFixturesRows() {
    QuarkusTransaction.requiringNew()
        .run(
            () -> {
              ReleaseRequest.delete("projectId = ?1", projectId);
              if (!requestIds.isEmpty()) {
                ReleaseRequestAutomationWaiver.delete("requestId in ?1", requestIds);
              }
            });
    requestIds.forEach(ledger::forget);
    automations.reset();
  }

  // ---------------------------------------------------------------------------------------------
  // The sweep
  // ---------------------------------------------------------------------------------------------

  /**
   * a) <b>The incident, replayed.</b> A request with main, a person's branch and its own
   * dependency-bump branch, folded at F1 and holding on its automations (the bump COMMITTED). The
   * bump branch is pushed past F1 and nobody hears of it. The sweep asks the git host, finds the head
   * outside F1 and re-folds, saying which branch and which head.
   */
  @Test
  public void theSweepRefoldsAFoldItsAutomationBranchMovedPast() {
    String id = holdingOnItsAutomations();
    String bump = bumpOf(id);
    String f1 = row(id).mergedSha;
    String head = RecordingBackingBranchMerger.freshSha();
    gitHost.pushed(repoId, bump, head);
    foldAged(id);
    int folds = merger.foldsOf(BackingBranches.ref(id)).size();

    List<String> logged = Collections.synchronizedList(new ArrayList<>());
    java.util.logging.Logger log = java.util.logging.Logger.getLogger(ReleaseRequests.class.getName());
    java.util.logging.Handler capture = capturing(logged);
    log.addHandler(capture);
    try {
      releaseRequests.sweep();
    } finally {
      log.removeHandler(capture);
    }

    assertEquals(
        folds + 1, merger.foldsOf(BackingBranches.ref(id)).size(), "the sweep re-folded once");
    assertTrue(
        merger.foldsOf(BackingBranches.ref(id)).get(folds).sources().stream()
            .anyMatch(ref -> ref.endsWith(bump)),
        "the re-fold carries the bump branch");
    String f2 = row(id).mergedSha;
    assertNotEquals(f1, f2, "mergedSha moved to the new fold");
    assertEquals("PENDING", row(id).state.name());
    String why =
        bump
            + " is at "
            + head.substring(0, 10)
            + ", which fold "
            + f1.substring(0, 10)
            + " lacks; its push was not folded";
    assertTrue(
        logged.stream().anyMatch(line -> line != null && line.contains(why)),
        "the re-fold names the branch and its head: " + logged);
  }

  /** b) The bump's head is in the fold: the sweep asks and re-folds nothing. */
  @Test
  public void aHeadTheFoldContainsRefoldsNothing() {
    String id = holdingOnItsAutomations();
    String f1 = row(id).mergedSha;
    foldAged(id);
    int folds = merger.foldsOf(BackingBranches.ref(id)).size();

    releaseRequests.sweep();

    assertEquals(1, asksAbout(id), "the git host was asked");
    assertEquals(folds, merger.foldsOf(BackingBranches.ref(id)).size(), "nothing re-folded");
    assertEquals(f1, row(id).mergedSha);
  }

  /**
   * c) A fold in flight — its automations passed, QA announced at it and no verdict yet — is not
   * the head check's to re-fold, neither from the sweep nor from a join: the move is the owed
   * re-fold's business (qits-1570).
   */
  @Test
  public void aFoldInFlightIsNotRefoldedByTheHeadCheck() {
    // Nothing scripted: no kind applies, the note is FRESH and QA is announced at the fold.
    String id = releaseRequests.request(repoId, "work", "alice", null).id();
    requestIds.add(id);
    String bump = bumpOf(id);
    releaseRequests.addSource(id, bump, MAINTENANCE, "LOWEST");
    String f1 = row(id).mergedSha;
    assertNotNull(f1);
    assertEquals(f1, row(id).qaAnnouncedSha, "QA is building the fold");
    gitHost.pushed(repoId, bump, RecordingBackingBranchMerger.freshSha());
    foldAged(id);
    int folds = merger.foldsOf(BackingBranches.ref(id)).size();
    // The join's own fold superseded the create's, and cancelled that QA: not this test's subject.
    cancellations.reset();

    releaseRequests.sweep();
    ReleaseRequests.Asked asked = releaseRequests.join(id, bump, MAINTENANCE, null);

    assertEquals("PRESENT", asked.placement().outcome());
    assertEquals(0, asksAbout(id), "nothing in flight was asked about");
    assertEquals(folds, merger.foldsOf(BackingBranches.ref(id)).size(), "nothing re-folded");
    assertEquals(f1, row(id).mergedSha);
    assertEquals(List.of(), cancellations.calls(), "the QA building the fold keeps running");
  }

  /** d) Two sweeps within the interval ask the git host once. */
  @Test
  public void twoSweepsWithinTheIntervalAskOnce() {
    String id = holdingOnItsAutomations();
    foldAged(id);

    releaseRequests.sweep();
    releaseRequests.sweep();

    assertEquals(1, asksAbout(id), "throttled: " + gitHost.containmentAsks());
  }

  /** A fold younger than the interval is not asked about at all: its push may be on its way. */
  @Test
  public void aYoungFoldIsNotAsked() {
    String id = holdingOnItsAutomations();

    releaseRequests.sweep();

    assertEquals(0, asksAbout(id));
  }

  /** e) A containment answer that cannot be read changes nothing. */
  @Test
  public void anUnreadableAnswerChangesNothing() {
    String id = holdingOnItsAutomations();
    String f1 = row(id).mergedSha;
    gitHost.containmentUnreadable(
        repoId,
        "refs/heads/" + bumpOf(id),
        f1,
        ReleaseGitHost.Answer.failedRetryable("qits-githost answered 503"));
    foldAged(id);
    int folds = merger.foldsOf(BackingBranches.ref(id)).size();

    releaseRequests.sweep();

    assertEquals(1, asksAbout(id), "it did ask");
    assertEquals(folds, merger.foldsOf(BackingBranches.ref(id)).size(), "nothing re-folded");
    assertEquals(f1, row(id).mergedSha);
    assertEquals("PENDING", row(id).state.name());
  }

  // ---------------------------------------------------------------------------------------------
  // The join
  // ---------------------------------------------------------------------------------------------

  /**
   * f) qits-maintenance joins its own branch again after its run committed: the branch is already a
   * source, the answer is PRESENT as ever, and the fold that lacked its head is re-folded — with no
   * age or throttle to wait out.
   */
  @Test
  public void joiningTheBumpAgainRefoldsAFoldThatLacksItsHead() {
    String id = holdingOnItsAutomations();
    String bump = bumpOf(id);
    String f1 = row(id).mergedSha;
    gitHost.pushed(repoId, bump, RecordingBackingBranchMerger.freshSha());
    int folds = merger.foldsOf(BackingBranches.ref(id)).size();

    ReleaseRequests.Asked asked = releaseRequests.join(id, bump, MAINTENANCE, null);

    assertEquals("PRESENT", asked.placement().outcome(), "the join's answer is unchanged");
    assertEquals(
        bump + " is already a source of " + row(id).qualifiedId + "; nothing was added",
        asked.placement().detail());
    assertEquals(folds + 1, merger.foldsOf(BackingBranches.ref(id)).size(), "re-folded once");
    assertNotEquals(f1, row(id).mergedSha);
  }

  /** A join of the bump whose head the fold already holds re-folds nothing. */
  @Test
  public void joiningTheBumpAgainWithItsHeadFoldedRefoldsNothing() {
    String id = holdingOnItsAutomations();
    String f1 = row(id).mergedSha;
    int folds = merger.foldsOf(BackingBranches.ref(id)).size();

    ReleaseRequests.Asked asked = releaseRequests.join(id, bumpOf(id), MAINTENANCE, null);

    assertEquals("PRESENT", asked.placement().outcome());
    assertEquals(1, asksAbout(id));
    assertEquals(folds, merger.foldsOf(BackingBranches.ref(id)).size());
    assertEquals(f1, row(id).mergedSha);
  }

  // ---------------------------------------------------------------------------------------------
  // Driving it
  // ---------------------------------------------------------------------------------------------

  /**
   * rr-308's shape: main, a person's branch and the request's own dependency-bump branch, folded at
   * F1, PENDING on its automations because the bump's entry is COMMITTED at F1.
   */
  private String holdingOnItsAutomations() {
    automations.answer(repoName, BUMP, "COMMITTED");
    String id = releaseRequests.request(repoId, "work", "alice", null).id();
    requestIds.add(id);
    releaseRequests.addSource(id, bumpOf(id), MAINTENANCE, "LOWEST");
    ReleaseRequest row = row(id);
    assertNotNull(row.mergedSha, "folded");
    assertEquals("PENDING", row.state.name());
    assertNotEquals(row.mergedSha, row.qaAnnouncedSha, "held on its automations: no QA asked");
    return id;
  }

  /** The fold is older than the head check's interval. */
  private void foldAged(String id) {
    QuarkusTransaction.requiringNew()
        .run(
            () ->
                ReleaseRequest.<ReleaseRequest>findById(id).armedAt =
                    Instant.now().minus(Duration.ofMinutes(10)));
  }

  /** The head check's reads about this request's bump branch. */
  private long asksAbout(String id) {
    String needle = "|refs/heads/" + bumpOf(id) + "|";
    return gitHost.containmentAsks().stream().filter(ask -> ask.contains(needle)).count();
  }

  private static String bumpOf(String id) {
    return "maintenance/automations/" + BUMP + "/" + id;
  }

  private static ReleaseRequest row(String id) {
    return QuarkusTransaction.requiringNew().call(() -> ReleaseRequest.findById(id));
  }

  /** A JUL handler collecting every formatted message into {@code into}. */
  private static java.util.logging.Handler capturing(List<String> into) {
    return new java.util.logging.Handler() {
      @Override
      public void publish(java.util.logging.LogRecord entry) {
        into.add(
            entry.getParameters() == null
                ? entry.getMessage()
                : String.format(entry.getMessage(), entry.getParameters()));
      }

      @Override
      public void flush() {}

      @Override
      public void close() {}
    };
  }
}
