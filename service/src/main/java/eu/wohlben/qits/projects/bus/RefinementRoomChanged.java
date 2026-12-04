package eu.wohlben.qits.projects.bus;

import eu.wohlben.qits.eventstream.QitsEvent;
import eu.wohlben.qits.id.Ids;
import java.time.Instant;
import java.util.UUID;

/**
 * <b>{@code RefinementRoomChanged}</b> (qits-3088): something in a work item's refinement room
 * changed, so a page following the room on the one shared domain-event subscription reads it again
 * through the room's REST doors. It carries no bodies: no draft text, no image, no design document,
 * no transcript — only which room and what kind of thing moved.
 *
 * <p>Published by {@link RefinementRoomAnnouncer}, from {@code refinementhost/RefinementRoomEvents}:
 * once for each hint the room's own stream ({@code /refinements/{id}/events}) emits — after the
 * same per-(room, topic) debounce, so a burst of draft saves is one event a second at most — and
 * directly for the two facts that stream never carried, the room coming or going ({@code ROOM}) and
 * its session's command moving ({@code CHAT}). The class lives here, not in a vocabulary jar, for
 * {@code RepositoryRenamed}'s reason; a consumer decodes it into a record of its own. No field spells
 * an envelope word: {@code changedAt} is the envelope's {@code occurredAt}.
 *
 * <p>The work item is {@code workId}, not {@code entityId}, on purpose: it is the key the landing
 * app's payload reader already collects a work item by ({@code payloadIds(event).workIds}).
 *
 * @param projectId the room's project
 * @param workId the refined work item's row id (an epic or a ticket)
 * @param qualifiedId its qualified id ({@code <project-slug>-<number>}), or null when it cannot be
 *     read
 * @param refinementId the room's row id, as {@code /refinements/{id}} takes it
 * @param kind what moved: {@code ROOM} (opened or discarded — re-read whether there is a room),
 *     {@code SESSION} (its session's state, detail or demand), {@code CHAT} (the command its
 *     conversation runs on), {@code DRAFT} (the prompt draft), {@code IMAGES} (the prompt
 *     attachments) or {@code DESIGNS}
 * @param changedAt when the change was announced
 */
public record RefinementRoomChanged(
    UUID eventId,
    String projectId,
    String workId,
    String qualifiedId,
    long refinementId,
    String kind,
    Instant changedAt)
    implements QitsEvent {

  public RefinementRoomChanged {
    if (eventId == null) {
      eventId = Ids.newId();
    }
  }

  @Override
  public Instant occurredAt() {
    return changedAt;
  }
}
