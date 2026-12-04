package eu.wohlben.qits.projects.desktriggers;

import static eu.wohlben.qits.projects.desktriggers.DeskTriggerTestFrames.agentWaitClosed;
import static eu.wohlben.qits.projects.desktriggers.DeskTriggerTestFrames.commented;
import static eu.wohlben.qits.projects.desktriggers.DeskTriggerTestFrames.entity;
import static eu.wohlben.qits.projects.desktriggers.DeskTriggerTestFrames.frameOf;
import static eu.wohlben.qits.projects.desktriggers.DeskTriggerTestFrames.oomKilled;
import static eu.wohlben.qits.projects.desktriggers.DeskTriggerTestFrames.requirement;
import static eu.wohlben.qits.projects.desktriggers.DeskTriggerTestFrames.transitioned;
import static eu.wohlben.qits.projects.desktriggers.DeskTriggerTestFrames.waitClosed;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import eu.wohlben.qits.eventstream.control.EventFrame;
import eu.wohlben.qits.projects.bus.EntityCommented;
import eu.wohlben.qits.projects.bus.ReleaseRequestStateChanged;
import eu.wohlben.qits.projects.control.ReleaseRequestNumbers;
import eu.wohlben.qits.projects.entity.DeskTriggerEvent;
import eu.wohlben.qits.projects.entity.DeskTriggerWindow;
import eu.wohlben.qits.projects.entity.ReleaseRequest;
import io.quarkus.narayana.jta.QuarkusTransaction;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.function.BiFunction;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * <b>An event may name its project by UUID or by slug</b> (qits-3077, epic qits-2909 phase B): the
 * publishers move {@code projectId} from the project's UUID to its slug, and events already on the
 * bus keep the UUID. Every desk trigger source is fed the same event once in each form, and both
 * reach the one desk window, keyed by the project's UUID — never a second window under the slug.
 */
@QuarkusTest
class DeskTriggerProjectFormsTest {

  private static final String SHA = "412911eb" + "0".repeat(32);

  @Inject DeskTriggerListener listener;

  @Inject ReleaseRequestNumbers numbers;

  private final List<String> projects = new ArrayList<>();

  @AfterEach
  void drop() {
    DeskTriggerFixtures.drop(projects);
    projects.clear();
  }

  private String project(boolean deliveryEnabled) {
    String id = DeskTriggerFixtures.project(deliveryEnabled);
    projects.add(id);
    return id;
  }

  /**
   * Feeds {@code frame} once naming the project by its UUID and once by its slug, and asserts both
   * lines of {@code source} sit in the project's one window and none under the slug. The frame
   * function's second argument ({@code 1} for the UUID form, {@code 2} for the slug's) tells the two
   * apart, so the window's one-line rule (V63: item, label) does not fold them into one.
   */
  private List<DeskTriggerEvent> bothFormsReachOneWindow(
      String projectId, String source, BiFunction<String, Integer, EventFrame> frame) {
    String slug = DeskTriggerFixtures.slugOf(projectId);

    listener.onFrame(frame.apply(projectId, 1));
    listener.onFrame(frame.apply(slug, 2));

    List<DeskTriggerWindow> windows = DeskTriggerFixtures.windows(projectId);
    assertEquals(1, windows.size(), "both forms join the project's one window");
    assertTrue(DeskTriggerFixtures.windows(slug).isEmpty(), "no window is keyed by the slug");
    List<DeskTriggerEvent> lines =
        DeskTriggerFixtures.events(windows.get(0).id).stream()
            .filter(line -> line.source.equals(source))
            .toList();
    assertEquals(2, lines.size(), source + ": a line for each form: " + lines);
    return lines;
  }

  @Test
  void workVerifiedReadsTheUuidAndTheSlug() {
    String projectId = project(true);
    String slug = DeskTriggerFixtures.slugOf(projectId);

    List<DeskTriggerEvent> lines =
        bothFormsReachOneWindow(
            projectId,
            "work-verified",
            (named, n) ->
                transitioned(
                    entity(named, "TICKET", 1580 + n, "Ship it", "VERIFYING", "VERIFIED", "dana")));

    assertEquals(
        List.of(slug + "-1581", slug + "-1582"),
        lines.stream().map(line -> line.itemRef).sorted().toList());
  }

  @Test
  void issueAnsweredReadsTheUuidAndTheSlugOnAResolveAndOnAComment() {
    String projectId = project(true);
    String slug = DeskTriggerFixtures.slugOf(projectId);

    listener.onFrame(
        transitioned(entity(projectId, "ISSUE", 12, "Needs a person", "OPEN", "RESOLVED", "ada")));
    listener.onFrame(
        transitioned(entity(slug, "ISSUE", 13, "Needs a person", "OPEN", "RESOLVED", "ada")));
    listener.onFrame(issueComment(projectId, 14));
    listener.onFrame(issueComment(slug, 15));

    List<DeskTriggerWindow> windows = DeskTriggerFixtures.windows(projectId);
    assertEquals(1, windows.size());
    assertTrue(DeskTriggerFixtures.windows(slug).isEmpty());
    List<String> refs =
        DeskTriggerFixtures.events(windows.get(0).id).stream()
            .filter(line -> line.source.equals("issue-answered"))
            .map(line -> line.itemRef)
            .sorted()
            .toList();
    assertEquals(List.of(slug + "-12", slug + "-13", slug + "-14", slug + "-15"), refs);
  }

  @Test
  void deskMentionedReadsTheUuidAndTheSlug() {
    String projectId = project(true);
    String slug = DeskTriggerFixtures.slugOf(projectId);

    List<DeskTriggerEvent> lines =
        bothFormsReachOneWindow(
            projectId,
            "desk-mentioned",
            (named, n) ->
                commented(named, 770, "Desk triggers", "tok-agent", "qits-12", "tok-agent", "desk"));

    assertTrue(lines.stream().allMatch(line -> line.itemRef.equals(slug + "-770")));
  }

  @Test
  void approvalNeededReadsTheUuidAndTheSlug() {
    String projectId = project(true);
    String requestId = UUID.randomUUID().toString();

    bothFormsReachOneWindow(
        projectId,
        "approval-needed",
        (named, n) ->
            requirement(
                named,
                requestId,
                "p-rr-1",
                "manual-review-" + n,
                "why",
                List.of("desk"),
                "OPEN"));
  }

  @Test
  void requestFailedReadsTheUuidAndTheSlug() {
    String projectId = project(true);
    DeskTriggerFixtures.request(
        numbers, projectId, "qits-qits", ReleaseRequest.State.REJECTED, "ticket/qits-9001");
    ReleaseRequest row =
        QuarkusTransaction.requiringNew()
            .call(() -> ReleaseRequest.<ReleaseRequest>find("projectId", projectId).firstResult());

    bothFormsReachOneWindow(
        projectId,
        "request-failed",
        (named, n) ->
            frameOf(
                new ReleaseRequestStateChanged(
                    row.id,
                    row.qualifiedId,
                    named,
                    row.repoId,
                    row.repoName,
                    row.backingBranch,
                    "REJECTED",
                    "PENDING",
                    Instant.now(),
                    SHA,
                    null,
                    "Run r" + n + " finished FAILED",
                    List.of("main"))));
  }

  @Test
  void waitBrokenReadsTheUuidAndTheSlug() {
    String projectId = project(true);

    bothFormsReachOneWindow(
        projectId,
        "wait-broken",
        (named, n) ->
            agentWaitClosed(
                "11112222-3333-4444-5555-666677778888",
                null,
                named,
                UUID.randomUUID().toString(),
                "BROKEN",
                "ci run ws-proof " + n,
                "the runner is gone"));
  }

  @Test
  void waitClosedReadsTheUuidAndTheSlug() {
    String projectId = project(false);

    bothFormsReachOneWindow(
        projectId,
        WaitClosedSource.ID,
        (named, n) ->
            waitClosed(named, UUID.randomUUID().toString(), "approve", "MATCHED", "Go on."));
  }

  @Test
  void targetOomKilledReadsTheUuidAndTheSlugUnderOneDedupeKey() {
    String projectId = project(true);

    bothFormsReachOneWindow(
        projectId,
        "target-oom-killed",
        (named, n) -> oomKilled(UUID.randomUUID().toString(), "ws-proof", 295L, null, n, named));

    // One event naming the project in both forms is one project: one line, keyed by the UUID.
    String other = project(true);
    EventFrame both =
        oomKilled(
            UUID.randomUUID().toString(),
            "ws-proof",
            295L,
            null,
            3,
            DeskTriggerFixtures.slugOf(other),
            other);
    listener.onFrame(both);
    listener.onFrame(both);

    List<DeskTriggerEvent> lines = DeskTriggerFixtures.eventsOf(other);
    assertEquals(1, lines.size(), "the slug and the UUID dedupe to one line: " + lines);
    assertEquals(
        TargetOomKilledSource.oomKey(UUID.fromString(both.id()), other), lines.get(0).eventId);
  }

  @Test
  void aSlugNoProjectHoldsAdmitsNothing() {
    String projectId = project(true);

    listener.onFrame(
        commented(
            "no-such-slug-" + UUID.randomUUID(), 1, "t", "tok-agent", "qits-12", "tok-agent", "desk"));

    assertTrue(DeskTriggerFixtures.windows(projectId).isEmpty());
  }

  /** An {@code EntityCommented} by a person on an ISSUE of the project named {@code projectId}. */
  private static EventFrame issueComment(String projectId, long number) {
    return frameOf(
        new EntityCommented(
            null,
            UUID.randomUUID().toString(),
            UUID.randomUUID().toString(),
            null,
            projectId,
            "ISSUE",
            number,
            "Needs a person",
            "ada",
            "ada",
            null,
            "tok-ada",
            List.of(),
            Instant.now()));
  }
}
