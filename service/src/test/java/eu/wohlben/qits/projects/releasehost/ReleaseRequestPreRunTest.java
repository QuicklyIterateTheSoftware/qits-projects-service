package eu.wohlben.qits.projects.releasehost;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.contains;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import eu.wohlben.qits.eventstream.control.EventFrame;
import eu.wohlben.qits.projects.bus.BuildStatusListener;
import eu.wohlben.qits.projects.contracts.ContractBearers;
import eu.wohlben.qits.projects.control.AutomationLedger;
import eu.wohlben.qits.projects.control.ReleaseRequestAnnouncer;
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
import io.restassured.http.ContentType;
import io.restassured.path.json.JsonPath;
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
 * <b>QA waits for the pre-run</b> (qits-1133). A fold is announced {@code preRun=PENDING} while its
 * release-request automations are still being settled — qits-ci builds nothing for it — and {@code
 * preRun=DONE}, at most once per sha, the moment every applicable automation is fresh or waived;
 * a fold whose pre-run is settled when it lands is announced DONE once and never PENDING.
 *
 * <p>The fixture is {@link AutomationGateTest}'s: an aliased SERVICE repository, the automations
 * port scripted per repository name, the build gate a verdict away. What is asserted here is the
 * announcement stream ({@link RecordingReleaseRequestAnnouncer}), {@code qa_announced_sha}, the gate
 * order, the {@code preRun} block on the answer and the QA phase's {@code WAITING_FOR_PRE_RUN}.
 */
@QuarkusTest
@TestSecurity(user = "dev", roles = "qits:admin")
public class ReleaseRequestPreRunTest {

  private static final String SCREENSHOTS = "screenshot-baselines";
  private static final String BUMP = "dependency-bump";
  private static final String DIAGRAM = "entity-diagram";

  @Inject BuildStatusListener listener;

  @Inject eu.wohlben.qits.projects.bus.ReleaseRequestHeadListener headListener;

  @Inject FakeActiveBuilds activeBuilds;

  @Inject RecordingReleaseExecutor executor;

  @Inject RecordingBackingBranchMerger merger;

  @Inject RecordingReleaseGitHost gitHost;

  @Inject RecordingFoldChanges foldChanges;

  @Inject RecordingReleaseRequestAnnouncer announcer;

  @Inject RecordingQaRunCancellations cancellations;

  @Inject FakeReleaseRequestAutomations automations;

  @Inject AutomationLedger ledger;

  @Inject ReleaseRequests releaseRequests;

  @Inject eu.wohlben.qits.projects.control.ReleasePipelineRuns pipelineRuns;

  @Inject eu.wohlben.qits.entities.control.WorkEntityService entities;

  @Inject eu.wohlben.qits.entities.control.EntityCommentService comments;

  @Inject eu.wohlben.qits.eventstream.control.DurableFunnel funnel;

  @Inject eu.wohlben.qits.projects.testsupport.RecordingReleasedBranchWorkspaces resolutions;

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
    foldChanges.reset();
    automations.reset();
    announcer.reset();
    cancellations.reset();
    resolutions.reset();
    requestIds.clear();
    activeBuilds.answer(Optional.of(0));

    String unique = UUID.randomUUID().toString();
    projectId = "pre-run-project-" + unique;
    repoId = "pre-run-repo-" + unique;
    repoName = "pre-run-repo-" + unique.substring(0, 8);
    gitHost.gatedTree("refs/heads/work", Map.of("README.md", "work"));

    QuarkusTransaction.requiringNew()
        .run(
            () -> {
              Project project = new Project();
              project.id = projectId;
              project.name = "pre-run";
              project.slug = "pre-run-" + unique;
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
    foldChanges.reset();
  }

  // -----------------------------------------------------------------------------------------
  // The two announcements
  // -----------------------------------------------------------------------------------------

  /**
   * The whole point: a fold whose automations are still moving is announced PENDING and nothing
   * builds it; once they are fresh the sweep announces DONE — once, however often it passes.
   */
  @Test
  public void aMovingPreRunIsAnnouncedPendingThenDoneOnceWhenFresh() {
    automations.answer(repoName, SCREENSHOTS, "RUNNING");

    String id = create("work");
    String merged = mergedShaOf(id);

    assertEquals(List.of("PENDING"), preRuns(id), "the fold is announced, and nothing may build it");
    assertEquals(merged, announcer.announcedFor(id).get(0).mergedSha());
    assertNull(qaAnnouncedShaOf(id));
    JsonPath pending = request(id);
    assertEquals("RUNNING", pending.getString("preRun.state"));
    assertEquals(
        "WAITING_FOR_PRE_RUN",
        pending.getString("pipeline.phases[0].state"),
        "the QA phase waits for the pre-run, and the block is drawn to say so");
    assertEquals("QA", pending.getString("pipeline.phases[0].phase"));
    assertNull(pending.getString("pipeline.phases[0].runId"));

    // The run ends having moved nothing: fresh at this very fold.
    automations.answer(repoName, SCREENSHOTS, "FRESH");
    releaseRequests.sweep(); // held; the tail re-reads and the note turns FRESH
    releaseRequests.sweep(); // passes the pre-run, announces DONE
    releaseRequests.sweep();
    releaseRequests.sweep();

    assertEquals(List.of("PENDING", "DONE"), preRuns(id), "DONE once per sha, however many sweeps");
    assertEquals(merged, announcer.announcedFor(id).get(1).mergedSha());
    assertEquals(merged, qaAnnouncedShaOf(id), "recorded durably");
    JsonPath done = request(id);
    assertEquals("PASSED", done.getString("preRun.state"));
    assertEquals(
        "Waiting for a CI verdict for " + merged.substring(0, 10),
        done.getString("detail"),
        "and now it waits for the QA run it just asked for");

    verdict(merged);
    awaitState(id, "RELEASED");
  }

  /**
   * qits-1177: the DONE event carries the time the pre-run passed, not the fold's. Stamped with the
   * fold's time it landed minutes below qits-ci's catch-up watermark and was never read.
   */
  @Test
  public void theDoneAnnouncementCarriesTheTimeThePreRunPassed() {
    automations.answer(repoName, SCREENSHOTS, "RUNNING");

    String id = create("work");
    Instant folded = announcer.announcedFor(id).get(0).changedAt();
    sleep();

    automations.answer(repoName, SCREENSHOTS, "FRESH");
    Instant passing = Instant.now();
    releaseRequests.sweep();
    releaseRequests.sweep();

    assertEquals(List.of("PENDING", "DONE"), preRuns(id));
    Instant done = announcer.announcedFor(id).get(1).changedAt();
    assertTrue(
        !done.isBefore(passing),
        "DONE must carry the moment the pre-run passed (" + done + "), not the fold's " + folded);
  }

  /** A pre-run already settled when the fold lands — FRESH on the spot — is one DONE, no PENDING. */
  @Test
  public void aPreRunFreshOnTheSpotIsOneDoneAndNoPending() {
    automations.answer(repoName, BUMP, "FRESH");

    String id = create("work");

    assertEquals(List.of("DONE"), preRuns(id));
    assertEquals(mergedShaOf(id), qaAnnouncedShaOf(id));
    assertEquals("PASSED", request(id).getString("preRun.state"));
    assertNull(request(id).get("pipeline"), "nothing to wait for and no run yet: no block");
  }

  // -----------------------------------------------------------------------------------------
  // A DONE nothing built is announced again (qits-3184)
  // -----------------------------------------------------------------------------------------

  /**
   * qits-githost-goservice-rr-2 at c5ca09e: DONE was announced, the qits-ci of the day settled it
   * without a run, and nothing asked again until a person pushed an empty commit. Past {@code
   * qa-reannounce-after}, with no verdict of its own and nothing active in qits-ci, the sweep
   * announces DONE again at the same fold — once per interval, however often it passes.
   */
  @Test
  public void aDoneFoldNothingBuiltIsAnnouncedAgainOncePerInterval() {
    automations.answer(repoName, BUMP, "FRESH");
    String id = create("work");
    String merged = mergedShaOf(id);
    assertEquals(List.of("DONE"), preRuns(id));
    assertTrue(qaAnnouncedAtOf(id) != null, "the announcement is timed");

    releaseRequests.sweep();
    assertEquals(List.of("DONE"), preRuns(id), "inside the interval nothing is announced again");

    backdateQaAnnouncement(id);
    Instant before = Instant.now();
    releaseRequests.sweep();
    releaseRequests.sweep();
    releaseRequests.sweep();

    assertEquals(List.of("DONE", "DONE"), preRuns(id), "once, however many sweeps");
    assertEquals(merged, announcer.announcedFor(id).get(1).mergedSha(), "at the same fold");
    assertTrue(
        !announcer.announcedFor(id).get(1).changedAt().isBefore(before),
        "stamped now, so it lands above qits-ci's catch-up watermark (qits-1177)");
    assertTrue(!qaAnnouncedAtOf(id).isBefore(before), "the interval restarts");
    assertEquals(merged, qaAnnouncedShaOf(id));
    assertEquals("Waiting for a CI verdict for " + merged.substring(0, 10), request(id).getString("detail"));

    verdict(merged);
    awaitState(id, "RELEASED");
  }

  /**
   * A run queued or running at the fold is the announcement's answer on its way, and a qits-ci that
   * cannot be asked (restarting for its own deploy) may hold one: neither is announced again.
   */
  @Test
  public void aDoneFoldIsNotAnnouncedAgainWhileQitsCiHasARunOrCannotBeAsked() {
    automations.answer(repoName, BUMP, "FRESH");
    String id = create("work");
    backdateQaAnnouncement(id);

    activeBuilds.answer(Optional.of(1));
    releaseRequests.sweep();
    activeBuilds.answer(Optional.empty());
    releaseRequests.sweep();
    assertEquals(List.of("DONE"), preRuns(id));

    activeBuilds.answer(Optional.of(0));
    releaseRequests.sweep();
    assertEquals(List.of("DONE", "DONE"), preRuns(id));
  }

  // -----------------------------------------------------------------------------------------
  // A QA verdict the ledger never heard is recovered from the run mirror (qits-3609)
  // -----------------------------------------------------------------------------------------

  /**
   * qits-ci-daemon-rr-41 at 7b06714: its QA run finished SUCCESS, the run mirror heard it on
   * BuildStatusChanged, and the BuildSuccessful frame never reached the ledger. qits-ci would build
   * the fold no more (the run already succeeded) and refused a QA rerun as "spent on cutting the
   * tag", so the request read "Waiting for a CI verdict" until a person pushed. The sweep records
   * the verdict from the mirror, and the request releases without a push or a re-fold.
   */
  @Test
  public void aGreenQaRunWhoseVerdictWasLostStillReleasesOnTheSweep() {
    automations.answer(repoName, BUMP, "FRESH");
    String id = create("work");
    String merged = mergedShaOf(id);
    String runId = "run-" + UUID.randomUUID();

    mirror(runId, id, merged, "SUCCESS", Instant.now().minus(java.time.Duration.ofMinutes(5)));
    // ...and no BuildSuccessful: that is the frame that was lost.
    assertEquals("PENDING", request(id).getString("state"));

    releaseRequests.sweep();

    awaitState(id, "RELEASED");
    assertEquals(1, executor.calls().size(), "released once");
    assertEquals(merged, mergedShaOf(id), "at the gated fold, not a re-fold");
  }

  /**
   * A run that finished moments ago has its own verdict frame on the way, so the mirror does not
   * answer for it yet; a cancelled run publishes no verdict at all, and one at another fold is not
   * this fold's answer. None of them moves the request.
   */
  @Test
  public void aFreshlyFinishedCancelledOrOtherFoldRunIsNotRecovered() {
    automations.answer(repoName, BUMP, "FRESH");
    String id = create("work");
    String merged = mergedShaOf(id);
    Instant longAgo = Instant.now().minus(java.time.Duration.ofMinutes(5));

    mirror("run-" + UUID.randomUUID(), id, merged, "SUCCESS", Instant.now());
    mirror("run-" + UUID.randomUUID(), id, merged, "CANCELLED", longAgo);
    mirror("run-" + UUID.randomUUID(), id, "0".repeat(40), "SUCCESS", longAgo);

    releaseRequests.sweep();

    assertEquals("PENDING", request(id).getString("state"));
    assertEquals(0, executor.calls().size(), "nothing released");
  }

  /** One phase-run transition into the mirror, as BuildStatusChanged would write it. */
  private void mirror(String runId, String requestId, String sha, String status, Instant at) {
    pipelineRuns.record(
        new eu.wohlben.qits.projects.control.ReleasePipelineRuns.Transition(
            runId,
            repoId,
            requestId,
            eu.wohlben.qits.projects.control.ReleasePipelineRuns.PHASE_RELEASE_REQUEST,
            status,
            BackingBranches.atFold(repoId, sha),
            sha,
            at,
            null));
  }

  /** A fold announced before {@code qa_announced_at} existed counts from the first sweep. */
  @Test
  public void aFoldAnnouncedBeforeTheColumnIsCountedFromTheFirstSweep() {
    automations.answer(repoName, BUMP, "FRESH");
    String id = create("work");
    QuarkusTransaction.requiringNew()
        .run(() -> ReleaseRequest.update("qaAnnouncedAt = null where id = ?1", id));

    releaseRequests.sweep();

    assertEquals(List.of("DONE"), preRuns(id), "not announced again on an unknown past");
    assertTrue(qaAnnouncedAtOf(id) != null, "stamped by the sweep that saw it waiting");
  }

  /** A repository no automation gates announces DONE straight away. */
  @Test
  public void aRepositoryTheAutomationsDoNotGateAnnouncesDoneStraightAway() {
    automations.unconfigure();

    String id = create("work");

    assertEquals(List.of("DONE"), preRuns(id));
    JsonPath answer = request(id);
    assertEquals("PASSED", answer.getString("preRun.state"));
    assertTrue(!answer.getList("gates.kind").contains("AUTOMATIONS"));
  }

  /**
   * Restart safety: the ledger is memory, the stamp is not. A restart forgets the note; the sweep
   * re-asks, finds the fold fresh again, and announces nothing a second time.
   */
  @Test
  public void aRestartDoesNotAnnounceDoneTwice() {
    automations.answer(repoName, SCREENSHOTS, "RUNNING");
    String id = create("work");
    automations.answer(repoName, SCREENSHOTS, "FRESH");
    releaseRequests.sweep();
    releaseRequests.sweep();
    assertEquals(List.of("PENDING", "DONE"), preRuns(id));

    ledger.forget(id); // the restart
    assertEquals(
        "PASSED",
        request(id).getString("preRun.state"),
        "with no note the stamp says this fold's pre-run was found done");
    releaseRequests.sweep(); // no note: holds and re-asks
    releaseRequests.sweep(); // fresh again: passes, and the stamp says DONE was already sent

    assertEquals(List.of("PENDING", "DONE"), preRuns(id));
  }

  /**
   * The other restart: the pre-run turned fresh while nobody announced (the stamp is behind the
   * fold). The sweep announces DONE, because the stamp and not the ledger is what says it was sent.
   */
  @Test
  public void theSweepAnnouncesDoneForAFoldWhoseStampIsBehind() {
    automations.answer(repoName, BUMP, "FRESH");
    String id = create("work");
    String merged = mergedShaOf(id);
    QuarkusTransaction.requiringNew()
        .run(() -> ReleaseRequest.<ReleaseRequest>findById(id).qaAnnouncedSha = "an-older-fold");
    announcer.reset();

    releaseRequests.sweep();
    releaseRequests.sweep();

    assertEquals(List.of("DONE"), preRuns(id));
    assertEquals(merged, qaAnnouncedShaOf(id));
  }

  /**
   * A DONE publish that throws gives its stamp back (compare-and-set), so the next evaluation
   * announces it — exactly once — instead of the request waiting for a push that may never come.
   */
  @Test
  public void aDonePublishThatThrowsIsAnnouncedAgainOnTheNextEvaluationExactlyOnce() {
    automations.answer(repoName, BUMP, "FRESH");
    announcer.failNext(1);

    String id = create("work");
    String merged = mergedShaOf(id);

    assertEquals(List.of(), preRuns(id), "the one announcement threw");
    assertNull(qaAnnouncedShaOf(id), "and the stamp was given back");

    releaseRequests.sweep();
    releaseRequests.sweep();
    releaseRequests.sweep();

    assertEquals(List.of("DONE"), preRuns(id), "announced again, once");
    assertEquals(merged, announcer.announcedFor(id).get(0).mergedSha());
    assertEquals(merged, qaAnnouncedShaOf(id));
  }

  // -----------------------------------------------------------------------------------------
  // A failed automation rejects
  // -----------------------------------------------------------------------------------------

  /**
   * A failed automation rejects (qits-1199) — no DONE, rejected by the automations and not by the
   * build — even beside a red verdict, which at a sha whose pre-run is not done answers no QA run
   * this request asked for. A waiver is one way on: it reopens the fold and announces DONE.
   */
  @Test
  public void aFailedAutomationRejectsWithNoQaUntilAWaiver() {
    automations.answer(repoName, SCREENSHOTS, "FAILED");
    String id = create("work");
    String merged = mergedShaOf(id);

    redVerdict(merged);
    releaseRequests.sweep();
    releaseRequests.sweep();

    JsonPath held = request(id);
    assertEquals("REJECTED", held.getString("state"), "rejected by the automations");
    assertEquals("FAILED", held.getString("preRun.state"));
    assertEquals(
        "Screenshot baselines failed at "
            + merged.substring(0, 10)
            + "; push, re-run, or waive this fold",
        held.getString("detail"));
    assertEquals(List.of("PENDING"), preRuns(id), "no QA was asked for");
    assertNull(rejectingRunIdOf(id));

    waive(id, merged);
    releaseRequests.sweep();

    assertEquals(List.of("PENDING", "DONE"), preRuns(id), "the waiver lets QA start");
    assertEquals("WAIVED", request(id).getString("preRun.state"));
  }

  /** A re-run that comes back fresh is the second way on. */
  @Test
  public void aFailedAutomationReRunToFreshAnnouncesDone() {
    automations.answer(repoName, SCREENSHOTS, "FAILED");
    String id = create("work");
    releaseRequests.sweep();
    assertEquals(List.of("PENDING"), preRuns(id));

    automations.answer(repoName, SCREENSHOTS, "FRESH"); // the re-run moved nothing
    releaseRequests.sweep(); // re-read
    releaseRequests.sweep();

    assertEquals(List.of("PENDING", "DONE"), preRuns(id));
  }

  // -----------------------------------------------------------------------------------------
  // A FRESH note is confirmed before QA is announced (qits-1249)
  // -----------------------------------------------------------------------------------------

  /**
   * The live gap, replayed: the sweep that holds re-reads the note FRESH at its tail, and before the
   * next sweep announces QA an upstream re-plan opens a new run at the same fold. Nothing used to ask
   * again, so QA was announced and cancelled seconds later when the automation's commit joined. Now
   * the next sweep confirms the FRESH note with one status read first, finds the kind running and
   * holds — and announces DONE once when it is fresh again.
   */
  @Test
  public void aRunOpenedAfterTheNoteTurnedFreshHoldsQaUntilItIsFresh() {
    automations.answer(repoName, SCREENSHOTS, "RUNNING");
    String id = create("work");
    String merged = mergedShaOf(id);
    assertEquals(List.of("PENDING"), preRuns(id));

    automations.answer(repoName, SCREENSHOTS, "FRESH");
    releaseRequests.sweep(); // held; the tail re-reads and the note turns FRESH
    assertTrue(ledger.fresh(id, merged), "fresh at the fold, and QA not announced yet");

    automations.answer(repoName, BUMP, "RUNNING"); // an upstream re-plan opened a run at this fold
    releaseRequests.sweep();

    assertEquals(List.of("PENDING"), preRuns(id), "the confirming read found it running: no QA");
    assertNull(qaAnnouncedShaOf(id));
    assertEquals(AutomationLedger.State.PENDING, ledger.noteFor(id).orElseThrow().state());
    JsonPath held = request(id);
    assertEquals("PENDING", held.getString("state"));
    assertEquals("RUNNING", held.getString("preRun.state"));
    assertEquals(List.of(SCREENSHOTS, BUMP), held.getList("automations.kind"));

    automations.answer(repoName, BUMP, "FRESH");
    releaseRequests.sweep(); // held; the tail re-reads it FRESH
    releaseRequests.sweep(); // confirmed fresh: DONE
    releaseRequests.sweep();

    assertEquals(List.of("PENDING", "DONE"), preRuns(id), "DONE once, when it is fresh again");
    assertEquals(merged, qaAnnouncedShaOf(id));
  }

  /**
   * A kind that went red between the FRESH note and QA, with nothing still in flight, rejects on the
   * confirming read exactly as a red pre-run does (qits-1199) — and no QA is asked for.
   */
  @Test
  public void aKindFailingOnTheConfirmingReadRejectsWithNoQa() {
    automations.answer(repoName, SCREENSHOTS, "RUNNING");
    String id = create("work");
    automations.answer(repoName, SCREENSHOTS, "FRESH");
    releaseRequests.sweep(); // the note turns FRESH

    automations.answer(repoName, BUMP, "FAILED");
    releaseRequests.sweep();

    JsonPath rejected = request(id);
    assertEquals("REJECTED", rejected.getString("state"), "rejected by the automations");
    assertEquals("FAILED", rejected.getString("preRun.state"));
    assertEquals(List.of("PENDING"), preRuns(id), "no QA was asked for");
    assertNull(qaAnnouncedShaOf(id));
  }

  /**
   * A confirming read that could not be made leaves the note FRESH and QA is announced, as before
   * qits-1249: an outage of the read door must not hold a fold whose pre-run was already found done.
   */
  @Test
  public void anUnreadableConfirmingReadLeavesTheNoteFreshAndAnnouncesDone() {
    automations.answer(repoName, SCREENSHOTS, "RUNNING");
    String id = create("work");
    automations.answer(repoName, SCREENSHOTS, "FRESH");
    releaseRequests.sweep(); // the note turns FRESH

    automations.answerNoStatus();
    automations.answer(repoName, BUMP, "RUNNING"); // which nothing can read now
    long reads = automations.readsOf(id);
    releaseRequests.sweep();

    assertEquals(reads + 1, automations.readsOf(id), "the confirming read was attempted");
    assertEquals(List.of("PENDING", "DONE"), preRuns(id));
    assertEquals(mergedShaOf(id), qaAnnouncedShaOf(id));
  }

  /**
   * The confirm is a READ and never the trigger: re-posting would re-plan every fresh-by-plan kind
   * on every sweep. One status read, no ask.
   */
  @Test
  public void theConfirmingReadNeverAsksTheTrigger() {
    automations.answer(repoName, SCREENSHOTS, "RUNNING");
    String id = create("work");
    automations.answer(repoName, SCREENSHOTS, "FRESH");
    releaseRequests.sweep(); // the note turns FRESH

    int asked = automations.askedAbout(id).size();
    long reads = automations.readsOf(id);
    releaseRequests.sweep(); // confirms, passes, announces DONE

    assertEquals(List.of("PENDING", "DONE"), preRuns(id));
    assertEquals(asked, automations.askedAbout(id).size(), "the trigger was not asked");
    assertEquals(reads + 1, automations.readsOf(id), "one status read confirmed it");
  }

  /**
   * Once QA is announced at the fold nothing is confirmed again: a request in QA, or waiting on its
   * approval, costs the sweep no read of qits-maintenance at all.
   */
  @Test
  public void anAnnouncedFoldIsNotReadAgain() {
    automations.answer(repoName, BUMP, "FRESH");
    String id = create("work");
    assertEquals(List.of("DONE"), preRuns(id));
    assertEquals(mergedShaOf(id), qaAnnouncedShaOf(id));

    long reads = automations.readsOf(id);
    int asked = automations.askedAbout(id).size();
    releaseRequests.sweep();
    releaseRequests.sweep();
    releaseRequests.sweep();

    assertEquals(reads, automations.readsOf(id), "no status read after QA was announced");
    assertEquals(asked, automations.askedAbout(id).size());
    assertEquals(List.of("DONE"), preRuns(id));
  }

  /**
   * A person's waiver of the fold passes the gate whatever the automations say, so a read would
   * decide nothing: a waived fold announces DONE without one.
   */
  @Test
  public void aWaivedFoldAnnouncesDoneWithoutAConfirmingRead() {
    automations.answer(repoName, SCREENSHOTS, "RUNNING");
    String id = create("work");
    String merged = mergedShaOf(id);
    automations.answer(repoName, SCREENSHOTS, "FRESH");
    releaseRequests.sweep(); // the note turns FRESH
    waive(id, merged);

    long reads = automations.readsOf(id);
    releaseRequests.sweep();

    assertEquals(List.of("PENDING", "DONE"), preRuns(id));
    assertEquals(reads, automations.readsOf(id), "no confirming read of a waived fold");
  }

  /**
   * The re-run door on a fold whose note is FRESH and whose QA is not announced yet: the refresh
   * leaves a FRESH note alone, so the door confirms it — the ledger says the re-run is running at
   * once, and the sweep holds QA for it.
   */
  @Test
  public void aReRunOnAnUnannouncedFreshFoldHoldsItWhileItRuns() {
    automations.answer(repoName, SCREENSHOTS, "RUNNING");
    String id = create("work");
    String merged = mergedShaOf(id);
    automations.answer(repoName, SCREENSHOTS, "FRESH");
    releaseRequests.sweep(); // the note turns FRESH, QA not announced yet
    assertTrue(ledger.fresh(id, merged));

    automations.answer(repoName, SCREENSHOTS, "RUNNING"); // the re-run the door is about to start
    int asked = automations.askedAbout(id).size();
    given()
        .contentType(ContentType.JSON)
        .body("{}")
        .post(base() + "/" + id + "/automations/" + SCREENSHOTS + "/runs")
        .then()
        .statusCode(202);

    assertEquals(
        AutomationLedger.State.PENDING,
        ledger.noteFor(id).orElseThrow().state(),
        "the door read the re-run running, before any sweep");
    assertEquals(asked, automations.askedAbout(id).size(), "read, never re-triggered");
    releaseRequests.sweep();
    assertEquals(List.of("PENDING"), preRuns(id), "no QA while the re-run runs");
    assertNull(qaAnnouncedShaOf(id));
  }

  // -----------------------------------------------------------------------------------------
  // Moves
  // -----------------------------------------------------------------------------------------

  /** A source moving during the pre-run re-folds and restarts it: PENDING again, at the new sha. */
  @Test
  public void aMoveDuringThePreRunRestartsIt() {
    automations.answer(repoName, SCREENSHOTS, "RUNNING");
    String id = create("work");
    String first = mergedShaOf(id);

    headMoved("work");
    awaitFoldToMove(id, first);
    String second = mergedShaOf(id);

    List<RecordingReleaseRequestAnnouncer.Announced> announced = announcer.announcedFor(id);
    assertEquals(List.of("PENDING", "PENDING"), preRuns(id));
    assertEquals(second, announced.get(1).mergedSha());
    assertTrue(automations.askedAbout(id).stream().anyMatch(ask -> second.equals(ask.foldSha())));
  }

  /**
   * A source moving during QA cancels QA and restarts the pre-run — PENDING at the new sha, not
   * straight to QA.
   */
  @Test
  public void aMoveDuringQaCancelsItAndRestartsThePreRun() {
    String id = create("work"); // nothing applies: DONE at once, QA asked for
    String first = mergedShaOf(id);
    assertEquals(List.of("DONE"), preRuns(id));

    automations.answer(repoName, DIAGRAM, "RUNNING"); // the push needs a new diagram
    headMoved("work");
    awaitFoldToMove(id, first);
    String second = mergedShaOf(id);

    assertTrue(cancellations.cancelledRequests().contains(id), "the running QA was cancelled");
    assertEquals(List.of("DONE", "PENDING"), preRuns(id));
    assertEquals(second, announcer.announcedFor(id).get(1).mergedSha());
    assertEquals(first, qaAnnouncedShaOf(id), "the new fold's QA is not asked for yet");
  }

  // -----------------------------------------------------------------------------------------
  // The wire
  // -----------------------------------------------------------------------------------------

  /**
   * WAITING is a kind waiting for others: listed, holds the request, and the pre-run reads PENDING
   * while nothing is running; the gates read AUTOMATIONS before CI.
   */
  @Test
  public void waitingIsListedAndTheAutomationsGateComesFirst() {
    automations.answer(repoName, BUMP, "FRESH");
    automations.answer(repoName, DIAGRAM, "WAITING");
    automations.answer(repoName, SCREENSHOTS, FakeReleaseRequestAutomations.NOT_APPLICABLE);

    String id = create("work");

    JsonPath answer = request(id);
    assertEquals("PENDING", answer.getString("state"));
    assertEquals(List.of(BUMP, DIAGRAM, SCREENSHOTS), answer.getList("automations.kind"));
    assertEquals(
        List.of("FRESH", "WAITING", "NOT_APPLICABLE"), answer.getList("automations.state"));
    assertEquals("PENDING", answer.getString("preRun.state"), "waiting is not running");
    assertTrue(
        answer.getString("detail").contains("Entity diagram waiting for the source automations"),
        answer.getString("detail"));
    assertEquals(List.of("AUTOMATIONS", "CI"), answer.getList("gates.kind"));
    assertEquals("automations", answer.getString("qualityGates[0].kind"));
    assertEquals("pre-run-qa", answer.getString("qualityGates[0].position"));
    // Gate 3 (qits-913) stands at pre-run-qa too, after the automations and before CI.
    assertEquals("upstream-in-flight", answer.getString("qualityGates[1].kind"));
    assertEquals("ci", answer.getString("qualityGates[2].kind"));
    assertEquals(
        "PRE_RUN_QA",
        answer.getString("pipeline.gates.find { it.kind == 'AUTOMATIONS' }.between"));
    assertEquals(List.of("PENDING"), preRuns(id));
  }

  /**
   * A green verdict at a sha whose pre-run is not done releases nothing: no QA was asked for, and
   * the automations gate is the one that holds.
   */
  @Test
  public void aVerdictBeforeThePreRunIsDoneIsNotRead() {
    automations.answer(repoName, SCREENSHOTS, "RUNNING");
    String id = create("work");
    String merged = mergedShaOf(id);

    verdict(merged);

    JsonPath held = request(id);
    assertEquals("PENDING", held.getString("state"));
    assertTrue(held.getString("detail").startsWith("Waiting for automations at "));
    assertEquals(0, executor.calls().size());
  }

  // -----------------------------------------------------------------------------------------
  // qits-maintenance's two doors: a main-only request and its withdrawal
  // -----------------------------------------------------------------------------------------

  /**
   * qits-maintenance opens a request for a dependency bump with no person's branch: {@code branch:
   * main}, as {@code qits:system}. It folds main alone and its pre-run writes the bump. If the
   * pre-run finds nothing to bump, maintenance withdraws it through the same role.
   */
  @Test
  public void maintenanceOpensAMainOnlyRequestAndWithdrawsIt() {
    automations.answer(repoName, BUMP, "RUNNING");

    String id =
        asMaintenance()
            .body("{\"branch\":\"main\",\"summary\":\"bump(deps)\",\"priority\":\"LOWEST\"}")
            .post(base())
            .then()
            .statusCode(200)
            .body("request.sources.name", contains("main"))
            .body("request.priority", org.hamcrest.Matchers.equalTo("LOWEST"))
            .extract()
            .path("request.id");
    requestIds.add(id);
    assertEquals(
        List.of("refs/heads/main"), merger.foldsOf(BackingBranches.ref(id)).get(0).sources());
    assertEquals(
        List.of(),
        automations.askedAbout(id).get(0).sourceBranches(),
        "main is a source and never a target: the bump is the kind's own branch");
    assertEquals(List.of("PENDING"), preRuns(id));

    asMaintenance()
        .body("{\"reason\":\"dependency-bump is fresh: nothing to bump\"}")
        .post(base() + "/" + id + "/withdraw")
        .then()
        .statusCode(200)
        .body("request.state", org.hamcrest.Matchers.equalTo("WITHDRAWN"))
        .body(
            "request.detail",
            org.hamcrest.Matchers.equalTo("dependency-bump is fresh: nothing to bump"));
    assertTrue(cancellations.cancelledRequests().contains(id));
  }

  // -----------------------------------------------------------------------------------------
  // The estate wrapper's empty fold (qits-1273, qits-qits-rr-148 on 2026-10-18)
  // -----------------------------------------------------------------------------------------

  /**
   * <b>The live double tag, replayed.</b> A wrapper request whose fold adds nothing to main, with
   * its estate pins fresh and no member release in flight, is main's own head: QA used to build it
   * again and a person's approval tagged it a second time. Now it is withdrawn before QA is asked
   * for — no DONE, no stamp, no release — and its source is handed to cleanup, since no release
   * ever will be.
   */
  @Test
  public void anEmptyWrapperFoldWithNothingInFlightIsWithdrawnBeforeQa() {
    String[] wrapper = wrapper();
    automations.answer(wrapper[1], "estate-pins", "FRESH");
    foldChanges.empty(wrapper[0]);

    String id = create(wrapper[0], "work");
    awaitStateIn(wrapper[0], id, "WITHDRAWN");

    assertEquals(List.of(), preRuns(id), "QA was never asked for");
    assertNull(qaAnnouncedShaOf(id));
    assertEquals(
        ReleaseRequests.EMPTY_WRAPPER_WITHDRAWN, request(wrapper[0], id).getString("detail"));
    assertTrue(executor.calls().isEmpty(), "nothing was tagged");
    assertTrue(cancellations.cancelledRequests().contains(id));
    assertEquals(
        List.of(
            new eu.wohlben.qits.projects.testsupport.RecordingReleasedBranchWorkspaces.Resolved(
                wrapper[0], "work", "withdrawn", null)),
        resolutions.calls(),
        "the named source is handed to cleanup; main is not");
  }

  /**
   * <b>While a member release is in flight the empty wrapper request is the vessel, and holds.</b>
   * In the everyday flow the wrapper is asked for right after its members, when its fold is still
   * main and its pins are fresh because no member has finalized. Withdrawing it then would leave
   * the members' pins nowhere to land. Once a member's pin is folded in, the fold carries
   * something and QA is asked for as ever.
   */
  @Test
  public void anEmptyWrapperFoldWaitsForAMemberReleaseInFlightAndThenGoesToQa() {
    String[] wrapper = wrapper();
    automations.answer(repoName, SCREENSHOTS, "RUNNING");
    String member = create("work");
    String memberQualified = request(member).getString("qualifiedId");
    automations.answer(wrapper[1], "estate-pins", "FRESH");
    foldChanges.empty(wrapper[0]);

    String id = create(wrapper[0], "work");
    releaseRequests.sweep();

    JsonPath held = request(wrapper[0], id);
    assertEquals("PENDING", held.getString("state"));
    assertEquals(
        "The fold adds nothing to main; waiting for member releases " + memberQualified,
        held.getString("detail"));
    assertEquals(List.of(), preRuns(id), "no QA for main's own head");
    assertNull(qaAnnouncedShaOf(id));

    // The member finalizes, and the estate pins' commit makes the wrapper's fold carry its pin.
    QuarkusTransaction.requiringNew()
        .run(
            () -> {
              ReleaseRequest row = ReleaseRequest.findById(member);
              row.state = ReleaseRequest.State.FINALIZED;
              row.updatedAt = Instant.now();
            });
    foldChanges.changes(wrapper[0], List.of(RecordingFoldChanges.gitlink("components/member")));
    releaseRequests.sweep();

    assertEquals(List.of("DONE"), preRuns(id));
    assertEquals(mergedShaOf(wrapper[0], id), qaAnnouncedShaOf(id));
    assertEquals("PENDING", request(wrapper[0], id).getString("state"));
  }

  /**
   * <b>A member that has only just finalized still holds the empty wrapper request.</b> Its finalize
   * moved its main, and qits-maintenance re-plans the wrapper's estate pins only after that; until
   * the re-plan reaches the ledger the pre-run reads FRESH at a fold about to get the member's pin.
   * Past the grace, a fold still empty carries nothing, and is withdrawn.
   */
  @Test
  public void anEmptyWrapperFoldHoldsThroughAMembersFinalizationGrace() {
    String[] wrapper = wrapper();
    automations.answer(repoName, SCREENSHOTS, "RUNNING");
    String member = create("work");
    String memberQualified = request(member).getString("qualifiedId");
    QuarkusTransaction.requiringNew()
        .run(
            () -> {
              ReleaseRequest row = ReleaseRequest.findById(member);
              row.state = ReleaseRequest.State.FINALIZED;
              row.updatedAt = Instant.now();
            });
    automations.answer(wrapper[1], "estate-pins", "FRESH");
    foldChanges.empty(wrapper[0]);

    String id = create(wrapper[0], "work");
    releaseRequests.sweep();

    JsonPath held = request(wrapper[0], id);
    assertEquals("PENDING", held.getString("state"));
    assertEquals(
        "The fold adds nothing to main; waiting for member releases "
            + memberQualified
            + " (finalized, pins re-planning)",
        held.getString("detail"));

    QuarkusTransaction.requiringNew()
        .run(
            () ->
                ReleaseRequest.<ReleaseRequest>findById(member).updatedAt =
                    Instant.now().minus(java.time.Duration.ofHours(1)));
    releaseRequests.sweep();

    awaitStateIn(wrapper[0], id, "WITHDRAWN");
    assertEquals(List.of(), preRuns(id));
    assertTrue(executor.calls().isEmpty());
  }

  /**
   * qits-150: a ticket whose wrapper branch adds nothing to main has nothing left to release, so
   * the empty-wrapper withdrawal of the request carrying it ends its delivery — the VERIFIED ticket
   * goes DONE, and its thread names the request and why.
   */
  @Test
  public void anEmptyWrapperWithdrawalClosesTheVerifiedTicketItCarries() {
    String[] wrapper = wrapper();
    String ticket = verifiedTicket();
    String branch = wrapperBranchOf(ticket);
    gitHost.gatedTree("refs/heads/" + branch, Map.of("README.md", "work"));
    automations.answer(wrapper[1], "estate-pins", "FRESH");
    foldChanges.empty(wrapper[0]);

    String id = create(wrapper[0], branch);
    awaitStateIn(wrapper[0], id, "WITHDRAWN");
    String qid = request(wrapper[0], id).getString("qualifiedId");

    awaitTicket(ticket, "DONE");
    assertTrue(
        threadOf(ticket).stream()
            .anyMatch(body -> body.contains("`" + qid + "`") && body.contains("adds nothing")),
        "the thread names the request and why: " + threadOf(ticket));
  }

  /**
   * qits-150: any other withdrawal is no ending of the delivery — the work on the branch may still
   * be released by a later request — so the ticket stays VERIFIED.
   */
  @Test
  public void anyOtherWithdrawalOfTheWrapperRequestLeavesTheTicketVerified() {
    String[] wrapper = wrapper();
    String ticket = verifiedTicket();
    String branch = wrapperBranchOf(ticket);
    gitHost.gatedTree("refs/heads/" + branch, Map.of("README.md", "work"));
    automations.answer(wrapper[1], "estate-pins", "RUNNING");

    String id = create(wrapper[0], branch);
    asMaintenance()
        .body("{\"reason\":\"not this time\"}")
        .post("/projects/api/repositories/" + wrapper[0] + "/release-requests/" + id + "/withdraw")
        .then()
        .statusCode(200)
        .body("request.state", org.hamcrest.Matchers.equalTo("WITHDRAWN"));

    for (int i = 0; i < 10; i++) {
      sleep(); // the ending's worker would have closed it by now
    }
    assertEquals("VERIFIED", ticketStatus(ticket), "a withdrawal with work on it ends nothing");
  }

  private String verifiedTicket() {
    String id =
        entities
            .create(
                eu.wohlben.qits.entities.entity.Archetype.TICKET,
                projectId,
                eu.wohlben.qits.entities.control.EntityWrite.ticket(
                        "Delivered", "it occurs", null, "BUG", null)
                    .withAcceptanceCriteria(List.of("It does what it says.")),
                "seed")
            .entity()
            .id;
    for (String step : List.of("REFINED", "READY_FOR_DEV", "IMPLEMENTED", "VERIFIED")) {
      entities.transition(
          eu.wohlben.qits.entities.entity.Archetype.TICKET,
          id,
          step,
          eu.wohlben.qits.entities.control.Mover.person("seed"));
    }
    return id;
  }

  /** {@code ticket/<qualified id>}, from the project's slug and the ticket's number. */
  private String wrapperBranchOf(String ticketId) {
    String slug =
        QuarkusTransaction.requiringNew().call(() -> Project.<Project>findById(projectId).slug);
    long number =
        QuarkusTransaction.requiringNew()
            .call(() -> entities.get(eu.wohlben.qits.entities.entity.Archetype.TICKET, ticketId))
            .number;
    return "ticket/" + slug + "-" + number;
  }

  private String ticketStatus(String ticketId) {
    return QuarkusTransaction.requiringNew()
        .call(() -> entities.get(eu.wohlben.qits.entities.entity.Archetype.TICKET, ticketId))
        .status;
  }

  private void awaitTicket(String ticketId, String status) {
    long deadline = System.currentTimeMillis() + 10_000;
    while (System.currentTimeMillis() < deadline && !status.equals(ticketStatus(ticketId))) {
      sleep();
    }
    assertEquals(status, ticketStatus(ticketId));
  }

  private List<String> threadOf(String ticketId) {
    return QuarkusTransaction.requiringNew()
        .call(() -> comments.listComments(ticketId).stream().map(c -> c.body).toList());
  }

  /** <b>Only the estate wrapper</b>: an ordinary repository's empty fold keeps qits-760's hold. */
  @Test
  public void anEmptyFoldOfAnOrdinaryRepositoryStillGoesToQa() {
    automations.answer(repoName, BUMP, "FRESH");
    foldChanges.empty(repoId);

    String id = create("work");

    assertEquals(List.of("DONE"), preRuns(id));
    assertEquals("PENDING", request(id).getString("state"));
  }

  // -----------------------------------------------------------------------------------------
  // One DONE per fold (qits-1133, request b4dc3310 on 2026-10-10)
  // -----------------------------------------------------------------------------------------

  /**
   * The live duplicate, replayed: an evaluation stamps {@code qa_announced_sha} under its row lock
   * and is caught before it commits; a re-fold of the SAME content (a redelivered head frame) runs
   * its write half meanwhile. That write used to read the row unlocked and write every column back
   * after the evaluation committed — the stamp went back behind the fold, the state and detail with
   * it, and the re-fold's own evaluation announced DONE a second time. Now the write waits for the
   * lock and reads the stamp, and the fold is announced DONE exactly once.
   */
  @Test
  public void aFoldWriteRacingTheStampingEvaluationDoesNotAnnounceDoneTwice() throws Exception {
    automations.answer(repoName, BUMP, "FRESH");
    String id = create("work");
    String merged = mergedShaOf(id);
    // The stamp behind the fold, as it was at 12:39:13: the next evaluation owes the one DONE.
    QuarkusTransaction.requiringNew()
        .run(() -> ReleaseRequest.<ReleaseRequest>findById(id).qaAnnouncedSha = "an-older-fold");
    announcer.reset();
    // Vouched but still in flight: the evaluation stops PENDING without releasing anything, and the
    // probe it asks — after the stamp, under the lock — is where it is held.
    activeBuilds.answer(Optional.of(1));
    FakeActiveBuilds.Hold hold = activeBuilds.holdNext();
    // The re-fold rebuilds the same content: same sha, so the write half moves nothing.
    merger.answer(
        eu.wohlben.qits.projects.control.BackingBranchMerger.Outcome.merged(
            merged, List.of("refs/heads/main", "refs/heads/work")));

    java.util.concurrent.ExecutorService threads =
        java.util.concurrent.Executors.newFixedThreadPool(2);
    try {
      java.util.concurrent.Future<?> evaluation = threads.submit(() -> verdict(merged));
      assertTrue(
          hold.entered().await(10, java.util.concurrent.TimeUnit.SECONDS),
          "the evaluation reached the probe, stamped and uncommitted");
      assertEquals(
          "an-older-fold", qaAnnouncedShaOf(id), "its stamp is not committed while it is held");

      java.util.concurrent.Future<?> refold = threads.submit(() -> headMoved("work"));
      awaitALockWait(refold);
      hold.release().countDown();
      evaluation.get(20, java.util.concurrent.TimeUnit.SECONDS);
      refold.get(20, java.util.concurrent.TimeUnit.SECONDS);
    } finally {
      hold.release().countDown();
      threads.shutdownNow();
      merger.answerFreshMerges();
    }

    assertEquals(merged, mergedShaOf(id), "the re-fold moved nothing");
    assertEquals(List.of("DONE"), preRuns(id), "one DONE for one fold, so one QA run");
    assertEquals(merged, qaAnnouncedShaOf(id), "the stamp survived the fold write");
    JsonPath after = request(id);
    assertEquals("PENDING", after.getString("state"));
    assertEquals(
        "1 CI run(s) are still in flight for " + merged.substring(0, 10),
        after.getString("detail"),
        "and what the evaluation said was not written over either");
  }

  /**
   * The bus path that lined the race up: a head frame through the eventstream library's REAL claim
   * ({@link eu.wohlben.qits.eventstream.control.DurableFunnel#offer}), whose re-fold refreshes the
   * automations and so reads what the fold changed — a read that looks the repository row up in the
   * {@code projects} datasource. Inside the claim's transaction that was a second local resource:
   * Narayana refused it (ARJUNA016045), the paths went out null and the claim rolled back, to be
   * redelivered every 30 seconds. In a transaction of its own the paths reach qits-maintenance and
   * the claim commits.
   */
  @Test
  public void aRefoldFromTheBusClaimStillReadsWhatTheFoldChanged() throws Exception {
    automations.answer(repoName, SCREENSHOTS, "RUNNING");
    String id = create("work");
    String first = mergedShaOf(id);
    foldChanges.between(repoId, List.of("README.md"));
    foldChanges.readsTheRepositoryRow(repoId);

    eu.wohlben.qits.eventstream.control.DurableFunnel real =
        io.quarkus.arc.ClientProxy.unwrap(funnel);
    java.lang.reflect.Field enabled =
        eu.wohlben.qits.eventstream.control.DurableFunnel.class.getDeclaredField("enabled");
    enabled.setAccessible(true);
    enabled.setBoolean(real, true);
    eu.wohlben.qits.eventstream.control.DurableFunnel.Result result;
    try {
      result = funnel.offer(headListener, headFrame("work"));
    } finally {
      enabled.setBoolean(real, false);
    }

    assertEquals(
        eu.wohlben.qits.eventstream.control.DurableFunnel.Result.HANDLED,
        result,
        "the claim committed — FAILED here is the 30-second redelivery (see the log for"
            + " ARJUNA016045)");
    String second = mergedShaOf(id);
    assertNotEquals(first, second);
    FakeReleaseRequestAutomations.Asked asked =
        automations.askedAbout(id).stream()
            .filter(ask -> second.equals(ask.foldSha()))
            .findFirst()
            .orElseThrow();
    assertEquals(
        List.of("README.md"),
        asked.changedSincePrevious(),
        "the paths were read, so an outcome can be carried over the re-fold");
  }

  // -----------------------------------------------------------------------------------------
  // Driving it
  // -----------------------------------------------------------------------------------------

  private static io.restassured.specification.RequestSpecification asMaintenance() {
    return given()
        .header("Authorization", ContractBearers.caller("dev-qits-maintenance", "qits:system"))
        .contentType(ContentType.JSON);
  }

  private String base() {
    return "/projects/api/repositories/" + repoId + "/release-requests";
  }

  private String create(String branch) {
    String id =
        given()
            .header("Authorization", ContractBearers.caller("ada", "qits:admin"))
            .contentType(ContentType.JSON)
            .body("{\"branch\":\"" + branch + "\",\"summary\":\"a release\"}")
            .post(base())
            .then()
            .statusCode(200)
            .extract()
            .path("request.id");
    requestIds.add(id);
    return id;
  }

  /**
   * The project's estate wrapper, beside the fixture's repository: its id and its name (the fake
   * automations are scripted by name).
   */
  private String[] wrapper() {
    String wrapperId = repoId + "-wrapper";
    String wrapperName = repoName + "-wrapper";
    QuarkusTransaction.requiringNew()
        .run(
            () -> {
              Project project = Project.findById(projectId);
              Repository repository = new Repository();
              repository.id = wrapperId;
              repository.project = project;
              repository.mainBranch = "main";
              repository.archetype = RepositoryArchetype.PROJECT;
              repository.persist();
              RepositoryName name = new RepositoryName();
              name.project = project;
              name.repository = repository;
              name.name = wrapperName;
              name.persist();
            });
    return new String[] {wrapperId, wrapperName};
  }

  private String create(String inRepo, String branch) {
    String id =
        given()
            .header("Authorization", ContractBearers.caller("ada", "qits:admin"))
            .contentType(ContentType.JSON)
            .body("{\"branch\":\"" + branch + "\",\"summary\":\"a release\"}")
            .post("/projects/api/repositories/" + inRepo + "/release-requests")
            .then()
            .statusCode(200)
            .extract()
            .path("request.id");
    requestIds.add(id);
    return id;
  }

  private JsonPath request(String inRepo, String id) {
    return given()
        .get("/projects/api/repositories/" + inRepo + "/release-requests/" + id)
        .then()
        .statusCode(200)
        .extract()
        .jsonPath()
        .setRootPath("request");
  }

  private String mergedShaOf(String inRepo, String id) {
    return request(inRepo, id).getString("mergedSha");
  }

  private void awaitStateIn(String inRepo, String id, String expected) {
    long deadline = System.currentTimeMillis() + 10_000;
    String last = null;
    while (System.currentTimeMillis() < deadline) {
      last = request(inRepo, id).getString("state");
      if (expected.equals(last)) {
        return;
      }
      sleep();
    }
    fail("request " + id + " never reached " + expected + "; last seen " + last);
  }

  /** The preRun of every announcement about one request, oldest first. */
  private List<String> preRuns(String id) {
    return announcer.announcedFor(id).stream()
        .map(RecordingReleaseRequestAnnouncer.Announced::preRun)
        .map(
            preRun ->
                preRun == null
                    ? "absent"
                    : ReleaseRequestAnnouncer.PRE_RUN_DONE.equals(preRun) ? "DONE" : preRun)
        .toList();
  }

  private JsonPath request(String id) {
    return given()
        .get(base() + "/" + id)
        .then()
        .statusCode(200)
        .extract()
        .jsonPath()
        .setRootPath("request");
  }

  private String mergedShaOf(String id) {
    return request(id).getString("mergedSha");
  }

  private String qaAnnouncedShaOf(String id) {
    return QuarkusTransaction.requiringNew()
        .call(() -> ReleaseRequest.<ReleaseRequest>findById(id).qaAnnouncedSha);
  }

  private Instant qaAnnouncedAtOf(String id) {
    return QuarkusTransaction.requiringNew()
        .call(() -> ReleaseRequest.<ReleaseRequest>findById(id).qaAnnouncedAt);
  }

  /** Past {@code qa-reannounce-after}, so the sweep's next pass may announce again (qits-3184). */
  private void backdateQaAnnouncement(String id) {
    Instant longAgo = Instant.now().minus(java.time.Duration.ofHours(1));
    QuarkusTransaction.requiringNew()
        .run(() -> ReleaseRequest.update("qaAnnouncedAt = ?1 where id = ?2", longAgo, id));
  }

  private String rejectingRunIdOf(String id) {
    return QuarkusTransaction.requiringNew()
        .call(() -> ReleaseRequest.<ReleaseRequest>findById(id).rejectingRunId);
  }

  private void waive(String requestId, String mergedSha) {
    QuarkusTransaction.requiringNew()
        .run(
            () -> {
              ReleaseRequestAutomationWaiver waiver = new ReleaseRequestAutomationWaiver();
              waiver.id = UUID.randomUUID().toString();
              waiver.requestId = requestId;
              waiver.mergedSha = mergedSha;
              waiver.actor = "ada";
              waiver.reason = "the baselines are wrong and this is their fix";
              waiver.waivedAt = Instant.now();
              waiver.persist();
            });
  }

  private void verdict(String sha) {
    frame("BuildSuccessful", sha, "");
  }

  private void redVerdict(String sha) {
    frame("BuildFailed", sha, ",\"outcome\":\"FAILED\"");
  }

  private void frame(String name, String sha, String extra) {
    listener.onFrame(
        new EventFrame(
            UUID.randomUUID().toString(),
            name,
            Instant.now(),
            "{\"branch\":\"" + BackingBranches.atFold(repoId, sha) + "\",\"commitSha\":\""
                + sha
                + "\",\"repoId\":\""
                + repoId
                + "\",\"runId\":\"run-"
                + UUID.randomUUID()
                + "\""
                + extra
                + "}",
            null,
            null,
            null));
  }

  private void headMoved(String branch) {
    headListener.onFrame(headFrame(branch));
  }

  private EventFrame headFrame(String branch) {
    return new EventFrame(
            UUID.randomUUID().toString(),
            "SCMPublishCommit",
            Instant.now(),
            "{\"branch\":\""
                + branch
                + "\",\"repoId\":\""
                + repoId
                + "\",\"sha\":\""
                + UUID.randomUUID().toString().replace("-", "")
                + "\"}",
            null,
            null,
            null);
  }

  /**
   * Wait until some session of this database is waiting on a lock — the re-fold's write half,
   * queued behind the held evaluation's row lock. Before the fix it queued at its UPDATE, after the
   * read it had already made; now it queues at the read. Either way it waits, so this is the moment
   * the evaluation may commit and the order of the race is the live one.
   */
  private void awaitALockWait(java.util.concurrent.Future<?> refold) {
    long deadline = System.currentTimeMillis() + 10_000;
    while (System.currentTimeMillis() < deadline) {
      if (refold.isDone()) {
        fail("the re-fold finished while the evaluation held the row; it never waited for it");
      }
      Number waiting =
          QuarkusTransaction.requiringNew()
              .call(
                  () ->
                      (Number)
                          ReleaseRequest.getEntityManager()
                              .createNativeQuery(
                                  "select count(*) from pg_stat_activity"
                                      + " where datname = current_database()"
                                      + " and wait_event_type = 'Lock'")
                              .getSingleResult());
      if (waiting.longValue() > 0) {
        return;
      }
      sleep();
    }
    fail("the re-fold never queued behind the evaluation's row lock");
  }

  private void awaitFoldToMove(String id, String previousFold) {
    long deadline = System.currentTimeMillis() + 10_000;
    String last = null;
    while (System.currentTimeMillis() < deadline) {
      last = mergedShaOf(id);
      if (last != null && !last.equals(previousFold)) {
        // The fold is applied before it is announced: wait for the announcement too.
        long settle = System.currentTimeMillis() + 2_000;
        while (System.currentTimeMillis() < settle
            && announcer.announcedFor(id).stream().noneMatch(a -> a.mergedSha().equals(mergedShaOf(id)))) {
          sleep();
        }
        assertNotEquals(previousFold, last);
        return;
      }
      sleep();
    }
    fail("request " + id + " never re-folded past " + previousFold + "; last seen " + last);
  }

  private void awaitState(String id, String expected) {
    long deadline = System.currentTimeMillis() + 10_000;
    String last = null;
    while (System.currentTimeMillis() < deadline) {
      last = request(id).getString("state");
      if (expected.equals(last)) {
        return;
      }
      sleep();
    }
    fail("request " + id + " never reached " + expected + "; last seen " + last);
  }

  private static void sleep() {
    try {
      Thread.sleep(50);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      fail("interrupted");
    }
  }
}
