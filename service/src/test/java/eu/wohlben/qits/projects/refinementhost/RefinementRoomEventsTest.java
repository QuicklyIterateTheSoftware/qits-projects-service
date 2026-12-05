package eu.wohlben.qits.projects.refinementhost;

import static io.restassured.RestAssured.given;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import eu.wohlben.qits.entities.api.WorkRequests;
import eu.wohlben.qits.projects.api.ProjectController;
import eu.wohlben.qits.projects.api.ProjectRequests;
import eu.wohlben.qits.projects.bus.RecordingRefinementRoomAnnouncer;
import eu.wohlben.qits.projects.bus.RefinementRoomChanged;
import eu.wohlben.qits.projects.control.ProjectService;
import eu.wohlben.qits.projectsdaemon.protocol.SessionReport;
import io.quarkus.narayana.jta.QuarkusTransaction;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.security.TestSecurity;
import io.restassured.http.ContentType;
import jakarta.inject.Inject;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.Test;

/**
 * A refinement room's changes reach qits-events as {@code RefinementRoomChanged} (qits-3088), one
 * kind per thing that moved — the room opened and discarded ({@code ROOM}), its session asked for,
 * stopped and reported on ({@code SESSION}), the command its conversation runs on ({@code CHAT}),
 * its draft ({@code DRAFT}), images ({@code IMAGES}) and designs ({@code DESIGNS}) — each naming the
 * project, the work item and the room, and carrying no body. Driven through the real doors and
 * services; the announcer is the suite's recording double.
 */
@QuarkusTest
@TestSecurity(user = "dev", roles = "qits:admin")
class RefinementRoomEventsTest {

  private static final String PNG =
      "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mNk+M9QDwADhgGAWjR9awAAAABJRU5ErkJggg==";

  @Inject RecordingRefinementRoomAnnouncer announced;

  @Inject RefinementPromptAttachments attachments;

  @Inject RefinementSessions sessions;

  @Inject ProjectService projects;

  private String createProject(String name) {
    return given()
        .contentType(ContentType.JSON)
        .body(
            new ProjectController.CreateProjectRequest(name, null, null, null, ProjectRequests.DNS))
        .when()
        .post("/projects/api/projects")
        .then()
        .statusCode(200)
        .extract()
        .path("project.id");
  }

  private static long open(String epicId) {
    Number id =
        given()
            .contentType(ContentType.JSON)
            .body(Map.of())
            .when()
            .post("/projects/api/work/" + epicId + "/refinement")
            .then()
            .statusCode(200)
            .extract()
            .path("refinement.id");
    return id.longValue();
  }

  /** Polls {@code condition} for up to ten seconds; the announcement is made off-thread. */
  private static void eventually(BooleanSupplier condition, String what) {
    long deadline = System.nanoTime() + Duration.ofSeconds(10).toNanos();
    while (!condition.getAsBoolean()) {
      if (System.nanoTime() > deadline) {
        throw new AssertionError("never announced: " + what);
      }
      try {
        Thread.sleep(25);
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        throw new AssertionError(e);
      }
    }
  }

  /** Waits until {@code kind} has been announced about {@code room}, and answers that event. */
  private RefinementRoomChanged awaitKind(long room, String kind) {
    eventually(() -> announced.kindsOf(room).contains(kind), kind + " of room " + room);
    return announced.of(room).stream().filter(e -> e.kind().equals(kind)).findFirst().orElseThrow();
  }

  @Test
  void everyKindOfRoomChangeIsAnnouncedNamingTheProjectTheItemAndTheRoom() {
    String projectId = createProject("Room Events");
    String epicId = WorkRequests.epic(projectId, "Room Events Epic");

    long room = open(epicId);
    RefinementRoomChanged opened = awaitKind(room, "ROOM");
    String slug = QuarkusTransaction.requiringNew().call(() -> projects.get(projectId).slug);
    assertEquals(slug, opened.projectId(), "the project named by its slug (qits-2952)");
    assertEquals(epicId, opened.workId());
    assertEquals(room, opened.refinementId());
    assertNotNull(opened.qualifiedId(), "the item's qualified id rides along");
    assertTrue(opened.qualifiedId().matches(".+-\\d+"), opened.qualifiedId());
    assertEquals(opened.changedAt(), opened.occurredAt());

    // The session: stop clears the demand the open stamped.
    given().when().post("/projects/api/refinements/" + room + "/stop").then().statusCode(200);
    awaitKind(room, "SESSION");

    // The chat: a report moves the command the conversation runs on.
    sessions.onReport(
        projectId,
        new SessionReport(
            List.of(new SessionReport.Session(epicId, "RUNNING", "cmd-1", "sess-1", null))));
    awaitKind(room, "CHAT");

    given()
        .contentType(ContentType.JSON)
        .body(Map.of("content", "{\"text\":\"a draft\"}"))
        .when()
        .put("/projects/api/refinements/" + room + "/prompt-draft")
        .then()
        .statusCode(200);
    awaitKind(room, "DRAFT");

    attachments.add(room, "sketch", "PASTE", PNG);
    awaitKind(room, "IMAGES");

    given()
        .contentType(ContentType.JSON)
        .body(
            Map.of(
                "title", "Checkout",
                "html", "<!doctype html><html><body>Checkout</body></html>",
                "sourceRoute", "/checkout",
                "truncated", false))
        .when()
        .post("/projects/api/refinements/" + room + "/designs")
        .then()
        .statusCode(201);
    awaitKind(room, "DESIGNS");

    int before = (int) announced.kindsOf(room).stream().filter("ROOM"::equals).count();
    given().when().post("/projects/api/refinements/" + room + "/discard").then().statusCode(200);
    eventually(
        () -> announced.kindsOf(room).stream().filter("ROOM"::equals).count() > before,
        "the discard's ROOM");

    for (RefinementRoomChanged event : announced.of(room)) {
      assertEquals(slug, event.projectId(), event.toString());
      assertEquals(epicId, event.workId(), event.toString());
    }
  }

  @Test
  void aReportThatLeavesTheCommandWhereItWasAnnouncesNoChat() {
    String projectId = createProject("Room Events Quiet");
    String epicId = WorkRequests.epic(projectId, "Room Events Quiet Epic");
    long room = open(epicId);
    SessionReport report =
        new SessionReport(
            List.of(new SessionReport.Session(epicId, "RUNNING", "cmd-7", "sess-7", null)));
    sessions.onReport(projectId, report);
    awaitKind(room, "CHAT");
    sessions.onReport(
        projectId,
        new SessionReport(
            List.of(new SessionReport.Session(epicId, "FAILED", "cmd-7", "sess-7", "boom"))));
    awaitKind(room, "SESSION");
    try {
      Thread.sleep(500); // what would come, comes off-thread at once
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
    assertEquals(
        1L, announced.kindsOf(room).stream().filter("CHAT"::equals).count(), "one command move");
  }

  @Test
  void aTopicThatIsNoRoomChangeOfItsOwnAnnouncesNothing() {
    assertNull(RefinementRoomEvents.kindOf(RefinementChangeHint.Topic.GIT_STATUS));
    assertNull(RefinementRoomEvents.kindOf(RefinementChangeHint.Topic.FILES));
    assertEquals(
        RefinementRoomEvents.Kind.SESSION,
        RefinementRoomEvents.kindOf(RefinementChangeHint.Topic.PROCESS));
    assertEquals(
        RefinementRoomEvents.Kind.DRAFT,
        RefinementRoomEvents.kindOf(RefinementChangeHint.Topic.PROMPT_DRAFT));
    assertEquals(
        RefinementRoomEvents.Kind.IMAGES,
        RefinementRoomEvents.kindOf(RefinementChangeHint.Topic.PROMPT_ATTACHMENTS));
    assertEquals(
        RefinementRoomEvents.Kind.DESIGNS,
        RefinementRoomEvents.kindOf(RefinementChangeHint.Topic.DESIGNS));
  }
}
