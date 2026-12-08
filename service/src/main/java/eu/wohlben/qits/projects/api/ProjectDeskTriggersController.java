package eu.wohlben.qits.projects.api;

import eu.wohlben.qits.projects.control.ProjectService;
import eu.wohlben.qits.projects.desktriggers.DeskTriggerHistory;
import eu.wohlben.qits.projects.entity.DeskTriggerEvent;
import eu.wohlben.qits.projects.entity.DeskTriggerWindow;
import eu.wohlben.qits.projects.error.BadRequestException;
import eu.wohlben.qits.projects.security.AgentAccess;
import io.quarkus.security.identity.SecurityIdentity;
import jakarta.inject.Inject;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.QueryParam;
import jakarta.ws.rs.core.MediaType;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.eclipse.microprofile.openapi.annotations.Operation;
import org.eclipse.microprofile.openapi.annotations.media.Schema;

/**
 * <b>What the project's delivery desk was told, and whether it took it</b> (epic qits-1604, task
 * qits-1612): the desk trigger windows of one project, newest first, each with the message it
 * became and the lines it collected. The audit of the trigger engine ({@code desktriggers/}): an
 * OPEN window is what is collecting now, an OWED one says in {@code attempts}, {@code lastStatus}
 * and {@code lastDetail} why the desk has not taken it yet, SENT and QUEUED name the desk command it
 * was typed into or queued for, DELIVERED that the desk's transcript shows its turn ({@code
 * confirmedAt}, qits-2839), UNDELIVERED that it never did and which {@code issue} says so, FAILED
 * says it never will be sent, and REDUNDANT that none of its lines still held when it was due to be
 * sent (qits-2501). Every line is answered, the dropped ones too, with when
 * and why the sweep dropped it from the message ({@code droppedAt}, {@code droppedReason}).
 *
 * <p>The roles match {@link ProjectReleaseRequestsController}'s: a person, an admin agent, a
 * platform service and a plain agent. The last matters most — the delivery desk's own token holds
 * {@code qits:agent}, and this is how the desk, or an agent verifying it, reads what it was sent;
 * the desk's transcript is not readable on that credential, so the window's {@code acceptedAt} and
 * {@code commandId} are the evidence of delivery. Every caller but {@code qits:admin}, {@code
 * qits:admin-agent} and {@code qits:system} reads only its own project's messages ({@link
 * AgentAccess#requireCallerProject}, qits-3454): another project's is a 403, after the 404.
 *
 * <p>An unknown project is a 404 rather than an empty list, {@link
 * ProjectReleaseRequestsController}'s reasoning: "nothing was sent" must not be something a
 * mistyped id can say.
 *
 * <p>The three schemas are <b>named</b> ({@code DeskTriggerMessages}, {@code DeskTriggerMessage},
 * {@code DeskTriggerEvent}), so no anonymous {@code Response} schema in {@code docs/openapi.yml} is
 * renumbered by their arrival — {@link ProjectReleaseRequestsController.GetProjectReleaseRequest}'s
 * reason. Every member is always present; one with no value is {@code null}, never left out.
 */
@Path("/projects/{projectId}/desk-triggers")
@Produces(MediaType.APPLICATION_JSON)
@jakarta.annotation.security.RolesAllowed({"qits:admin", "qits:admin-agent", "qits:desk-admin", "qits:system", "qits:agent"})
public class ProjectDeskTriggersController {

  /** How many windows a read answers when it names no {@code limit}. */
  static final int DEFAULT_LIMIT = 20;

  /** The most a read may ask for. */
  static final int MAX_LIMIT = 100;

  @Inject DeskTriggerHistory history;

  @Inject ProjectService projects;

  @Inject SecurityIdentity identity;

  /** The read's envelope. */
  @Schema(
      name = "DeskTriggerMessages",
      description = "A project's desk trigger messages, newest first by openedAt.")
  public record Messages(List<Message> messages) {}

  /** One window: the message it became, how its delivery went, and the lines it collected. */
  @Schema(
      name = "DeskTriggerMessage",
      description =
          "One desk trigger window of the project: what it collected, the message it became and"
              + " how its delivery to the delivery desk went.")
  public record Message(
      UUID id,
      @Schema(
              description =
                  "OPEN, OWED, SENT (typed, its turn not yet in the desk's transcript), QUEUED"
                      + " (behind a running turn, not typed yet), DELIVERED (the transcript shows"
                      + " its turn, at confirmedAt), UNDELIVERED (typed and given a lone Enter, never"
                      + " taken; see issue), FAILED or REDUNDANT (closed without a prompt: none of"
                      + " its lines still held at the close or before a delivery attempt)")
          String state,
      @Schema(description = "When the first trigger opened the window") Instant openedAt,
      @Schema(description = "When it stops admitting; set at the open and never moved")
          Instant closesAt,
      @Schema(description = "When it was closed and its message rendered; null while OPEN",
          nullable = true)
          Instant closedAt,
      @Schema(description = "When the desk's daemon took the message; null until it did",
          nullable = true)
          Instant acceptedAt,
      @Schema(description = "How many deliveries were tried") int attempts,
      @Schema(description = "The HTTP status of the last attempt; null before the first",
          nullable = true)
          Integer lastStatus,
      @Schema(description = "Why the last attempt was refused or failed; null when it was not",
          nullable = true)
          String lastDetail,
      @Schema(description = "The desk command the message was given to; null until accepted",
          nullable = true)
          String commandId,
      @Schema(description = "Its place in the desk's prompt queue when QUEUED, else null",
          nullable = true)
          Integer queuePosition,
      @Schema(
              description =
                  "When the desk's daemon typed it, from which the confirmation bound runs; null"
                      + " until it did",
              nullable = true)
          Instant sentAt,
      @Schema(
              description =
                  "When the one lone Enter was sent because the turn was not taken in time; null"
                      + " if it was not needed",
              nullable = true)
          Instant nudgedAt,
      @Schema(
              description =
                  "When the desk's transcript shows the user turn carrying this window; null"
                      + " until it does, and for a window counted delivered by a daemon too old to"
                      + " confirm it",
              nullable = true)
          Instant confirmedAt,
      @Schema(
              description =
                  "The qualified id of the issue filed when it went UNDELIVERED, else null",
              nullable = true)
          String issue,
      @Schema(
              description =
                  "The exact text last sent, or about to be sent, to the desk: re-rendered from"
                      + " the lines still live before every attempt. Null while OPEN, and for a"
                      + " window that went REDUNDANT at its close",
              nullable = true)
          String message,
      @Schema(
              description =
                  "The lines it collected, by admittedAt then itemRef, the dropped ones included")
          List<Event> events) {

    static Message of(DeskTriggerHistory.Entry entry) {
      DeskTriggerWindow window = entry.window();
      return new Message(
          window.id,
          window.state.name(),
          window.openedAt,
          window.closesAt,
          window.closedAt,
          window.acceptedAt,
          window.attempts,
          window.lastStatus,
          window.lastDetail,
          window.commandId,
          window.queuePosition,
          window.sentAt,
          window.nudgedAt,
          window.confirmedAt,
          window.issue,
          window.message,
          entry.events().stream().map(Event::of).toList());
    }
  }

  /** One line of a window's message. */
  @Schema(
      name = "DeskTriggerEvent",
      description = "One item a desk trigger source admitted into a window.")
  public record Event(
      @Schema(
              description =
                  "The source that admitted it: wait, work-verified, approval-needed,"
                      + " desk-mentioned, issue-answered, request-failed, target-oom-killed,"
                      + " request-stalled, agent-idle, verified-unshipped, wait-broken or"
                      + " capacity-opened")
          String source,
      @Schema(description = "The item as the desk is shown it, e.g. qits-1580") String itemRef,
      @Schema(description = "The item's own id, when the source knows one; for capacity-opened, the agent's id", nullable = true)
          String itemId,
      @Schema(description = "What follows the item in brackets", nullable = true) String label,
      @Schema(description = "Who or what caused it", nullable = true) String cause,
      @Schema(
              description =
                  "The comment it came from, for desk-mentioned; null for the other sources",
              nullable = true)
          String commentId,
      @Schema(description = "The bus event that carried it") UUID eventId,
      @Schema(description = "When it happened") Instant occurredAt,
      @Schema(
              description =
                  "When the sweep dropped it from the message because it no longer held; null"
                      + " while it is live",
              nullable = true)
          Instant droppedAt,
      @Schema(
              description =
                  "Why it was dropped: resolved (what it reported is over) or superseded (a newer"
                      + " line of the same request in the window says it); null while it is live",
              nullable = true)
          String droppedReason) {

    static Event of(DeskTriggerEvent event) {
      return new Event(
          event.source,
          event.itemRef,
          event.itemId,
          event.label,
          event.cause,
          event.commentId,
          event.eventId,
          event.occurredAt,
          event.droppedAt,
          event.droppedReason);
    }
  }

  /**
   * @param limit how many windows, newest first: 20 when omitted, 1 to 100; anything else is a 400
   */
  @GET
  @Operation(
      operationId = "listDeskTriggerMessages",
      summary = "The messages the project's delivery desk was sent by its desk triggers",
      description =
          "Newest first by openedAt, every state: OPEN (collecting), OWED (closed, not yet taken —"
              + " attempts, lastStatus and lastDetail say why), SENT or QUEUED (typed or queued,"
              + " with acceptedAt and commandId), DELIVERED (the desk's transcript shows its turn,"
              + " at confirmedAt), UNDELIVERED (never taken, with the issue filed for it), FAILED"
              + " (never to be delivered) and REDUNDANT (closed"
              + " without a prompt: no line still held). Each carries the lines it collected, by"
              + " admittedAt then itemRef, the dropped ones included with droppedAt and"
              + " droppedReason. limit defaults to 20 and may be 1 to 100. An unknown project is"
              + " a 404.")
  public Messages list(
      @PathParam("projectId") String projectId, @QueryParam("limit") Integer limit) {
    int n = limit == null ? DEFAULT_LIMIT : limit;
    if (n < 1 || n > MAX_LIMIT) {
      throw new BadRequestException(
          "limit must be between 1 and " + MAX_LIMIT + ", was " + limit);
    }
    projects.get(projectId); // 404 if the project does not exist
    AgentAccess.requireCallerProject(identity, projectId);
    return new Messages(history.recent(projectId, n).stream().map(Message::of).toList());
  }
}
