package eu.wohlben.qits.projects.desktriggers;

import static eu.wohlben.qits.projects.desktriggers.DeskTriggerTestFrames.requirement;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import eu.wohlben.qits.projects.control.ReleaseRequestNumbers;
import eu.wohlben.qits.projects.entity.DeskTriggerEvent;
import eu.wohlben.qits.projects.entity.Project;
import eu.wohlben.qits.projects.entity.ReleaseRequest;
import eu.wohlben.qits.projects.entity.ReleaseRequestApprovalNotice;
import eu.wohlben.qits.projects.entity.Repository;
import io.quarkus.narayana.jta.QuarkusTransaction;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * <b>approval-needed, raised again</b> (qits-3096): a request still waiting on an approval the desk
 * may give is told again an hour after the requirement opened, then every {@code reraise.every},
 * saying how long it has waited — until the requirement is settled or the request folds again.
 */
@QuarkusTest
class ApprovalNeededSourceTest {

  private static final String SHA = "412911eb" + "0".repeat(32);

  private static final String SHA_B = "bbbbbbbb" + "0".repeat(32);

  private static final String REQUIREMENT = "manual-review";

  @Inject DeskTriggerListener listener;

  @Inject DeskTriggerSweep sweep;

  @Inject ReleaseRequestNumbers numbers;

  private final List<String> projects = new ArrayList<>();

  private final List<String> requests = new ArrayList<>();

  @AfterEach
  void drop() {
    QuarkusTransaction.requiringNew()
        .run(() -> requests.forEach(id -> ReleaseRequestApprovalNotice.delete("requestId", id)));
    requests.clear();
    DeskTriggerFixtures.drop(projects);
    projects.clear();
  }

  /** Reproduction B, and the two-hour cadence after the first repeat. */
  @Test
  void aWaitIsToldAgainAnHourAfterItOpenedThenEveryTwoHours() {
    String projectId = project();
    Instant now = Instant.now().truncatedTo(ChronoUnit.MICROS);
    ReleaseRequest row = request(projectId, SHA);
    open(row, SHA, now);

    listener.onFrame(
        requirement(
            projectId,
            row.id,
            row.qualifiedId,
            REQUIREMENT,
            "why",
            List.of("person", "desk"),
            "OPEN"));
    sweep.sweep(now.plus(Duration.ofMinutes(16)));
    assertEquals(1, lines(projectId).size(), "the event's line; the first repeat is due at 1h");

    sweep.sweep(now.plus(Duration.ofHours(2)));
    sweep.sweep(now.plus(Duration.ofHours(2)).plusSeconds(30));

    List<DeskTriggerEvent> lines = lines(projectId);
    assertEquals(2, lines.size(), lines.toString());
    DeskTriggerEvent repeat = lines.get(1);
    assertEquals("approval-needed", repeat.source);
    assertEquals(row.qualifiedId, repeat.itemRef);
    assertEquals(row.id, repeat.itemId);
    assertTrue(repeat.label.endsWith("; waits on manual-review for 2h 0m: why"), repeat.label);
    assertEquals("fold 412911eb", repeat.cause);
    assertEquals(ApprovalNeededSource.waitKey(row.id, REQUIREMENT, SHA), repeat.eventId);
    assertEquals(null, repeat.droppedReason, "a repeat holds while the request waits");

    sweep.sweep(now.plus(Duration.ofHours(3)));

    lines = lines(projectId);
    assertEquals(3, lines.size(), "the next raise two hours after the first repeat: " + lines);
    assertTrue(
        lines.get(2).label.endsWith("; waits on manual-review for 3h 0m: why"), lines.get(2).label);
    assertEquals(
        DeskTriggerRaises.key(ApprovalNeededSource.waitKey(row.id, REQUIREMENT, SHA), 1),
        lines.get(2).eventId);
  }

  @Test
  void aSettledRequirementOrANewFoldEndsTheRepeats() {
    String projectId = project();
    Instant now = Instant.now().truncatedTo(ChronoUnit.MICROS);
    ReleaseRequest settled = request(projectId, SHA);
    open(settled, SHA, now.minus(Duration.ofHours(2)));
    ReleaseRequest refolded = request(projectId, SHA);
    open(refolded, SHA, now.minus(Duration.ofHours(2)));

    sweep.sweep(now);
    assertEquals(2, lines(projectId).size());

    notice(settled, SHA, "SATISFIED", now);
    QuarkusTransaction.requiringNew()
        .run(() -> ReleaseRequest.<ReleaseRequest>findById(refolded.id).mergedSha = SHA_B);
    sweep.sweep(now.plus(Duration.ofHours(3)));

    // Waiting on nothing now, both stalled PENDING: request-stalled's lines, not these.
    List<DeskTriggerEvent> lines =
        lines(projectId).stream().filter(l -> l.source.equals(ApprovalNeededSource.ID)).toList();
    assertEquals(2, lines.size(), "neither waits any more: " + lines);
    assertTrue(lines.stream().allMatch(l -> DeskTriggerEvent.RESOLVED.equals(l.droppedReason)));
  }

  @Test
  void onlyARequirementTheDeskMayAnswerAndNoneOlderThanTheMaxAgeIsRepeated() {
    String projectId = project();
    Instant now = Instant.now().truncatedTo(ChronoUnit.MICROS);
    ReleaseRequest personal = request(projectId, SHA);
    ReleaseRequestApprovalNotice notice = open(personal, SHA, now.minus(Duration.ofHours(2)));
    QuarkusTransaction.requiringNew()
        .run(
            () ->
                ReleaseRequestApprovalNotice.update(
                    "admits = 'person' where requestId = ?1", notice.requestId));
    ReleaseRequest aging = request(projectId, SHA);
    open(aging, SHA, now.minus(Duration.ofDays(7)).plus(Duration.ofHours(1)));

    sweep.sweep(now);
    assertEquals(1, lines(projectId).size(), "the person's requirement is not the desk's");
    assertEquals(aging.id, lines(projectId).get(0).itemId);

    sweep.sweep(now.plus(Duration.ofHours(3)));
    assertEquals(1, lines(projectId).size(), "7d 2h after it opened is past the max age");
  }

  @Test
  void theRequirementIsReadOffARepeatsLabel() {
    assertEquals(
        "manual-review",
        ApprovalNeededSource.requirementOf("fix it; waits on manual-review for 3h 0m: why"));
    assertEquals("no-changes", ApprovalNeededSource.requirementOf("waits on no-changes for 45m"));
    assertEquals("no-changes", ApprovalNeededSource.requirementOf("waits on no-changes: r"));
  }

  // -------------------------------------------------------------------------------------------

  private static List<DeskTriggerEvent> lines(String projectId) {
    return DeskTriggerFixtures.eventsOf(projectId);
  }

  private String project() {
    String id = DeskTriggerFixtures.project(true);
    projects.add(id);
    return id;
  }

  /** A PENDING request of a fresh repository of the project, at {@code sha}. */
  private ReleaseRequest request(String projectId, String sha) {
    String id = UUID.randomUUID().toString();
    requests.add(id);
    return QuarkusTransaction.requiringNew()
        .call(
            () -> {
              Repository repository = new Repository();
              repository.id = "desk-trigger-repo-" + UUID.randomUUID();
              repository.project = Project.findById(projectId);
              repository.mainBranch = "main";
              repository.persist();
              ReleaseRequest row = new ReleaseRequest();
              row.id = id;
              row.repoId = repository.id;
              row.projectId = projectId;
              // Its own name, so two requests of one test are two item refs.
              row.repoName = "qits-" + id.substring(0, 8);
              row.state = ReleaseRequest.State.PENDING;
              row.retryable = false;
              row.armedAt = Instant.now();
              row.mergedSha = sha;
              row.createdAt = Instant.now();
              row.updatedAt = Instant.now();
              row.name(numbers.next(row.repoId));
              row.persist();
              return row;
            });
  }

  /** The requirement announced OPEN at {@code sha}, admitting a person and the desk. */
  private static ReleaseRequestApprovalNotice open(ReleaseRequest row, String sha, Instant at) {
    return notice(row, sha, "OPEN", at);
  }

  private static ReleaseRequestApprovalNotice notice(
      ReleaseRequest row, String sha, String state, Instant at) {
    return QuarkusTransaction.requiringNew()
        .call(
            () -> {
              ReleaseRequestApprovalNotice notice = new ReleaseRequestApprovalNotice();
              notice.requestId = row.id;
              notice.mergedSha = sha;
              notice.requirementId = REQUIREMENT;
              notice.state = state;
              notice.reason = "why";
              notice.admits = "person desk";
              notice.announcedAt = at;
              notice.persist();
              return notice;
            });
  }
}
