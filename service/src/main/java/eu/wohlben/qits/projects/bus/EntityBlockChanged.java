package eu.wohlben.qits.projects.bus;

import eu.wohlben.qits.eventstream.QitsEvent;
import eu.wohlben.qits.id.Ids;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * An epic's or a ticket's explicit block flag changed (qits-2674): the block door ({@code POST
 * /work/{qualifiedId}/blocked}) set or cleared it, or a transition cleared a block that stood.
 *
 * <p>Published once per row and transaction, after the commit, and only when the flag differs from
 * the one the row held before — an idempotent re-block, and a transition of a row that was not
 * blocked, publish nothing. The derived agent-waiting block is a reading, not a write, and is never
 * published. Ids are strings and the archetype is its declared word, for {@link
 * EntityTransitioned}'s reason. {@code changedAt} is the record's {@link #occurredAt}, named for the
 * fact so {@code CanonicalJson}'s mix-in does not drop it. Registered in {@link
 * EventWireReflection}.
 *
 * @param entityId the item
 * @param projectId the item's project
 * @param archetype the item's archetype, as the declared word ({@code EPIC} or {@code TICKET})
 * @param number the item's per-project number
 * @param qualifiedId {@code <project-slug>-<number>}, absent when the slug could not be read
 * @param status the item's status after the change
 * @param blocked the flag now
 * @param reason the stated blocker of a block; the stated reason of an unblock, absent when none was
 *     given; {@code cleared by transition to <STATUS>} when a transition cleared it
 * @param changedBy the principal that made the change
 * @param changedByName the readable twin of {@code changedBy} (qits-2952): a person's username, an
 *     agent's or a service's own name unchanged; absent when qits-idp could not be asked
 * @param changedAt when the change committed
 * @param createdBy the principal that filed the item (qits-3085); absent when unrecorded
 * @param neededBy the root items of every item whose needs name this one (qits-3085), as entity
 *     ids, distinct; empty when nothing needs it — who a project agent holds and is told about
 */
public record EntityBlockChanged(
    UUID eventId,
    String entityId,
    String projectId,
    String archetype,
    long number,
    String qualifiedId,
    String status,
    boolean blocked,
    String reason,
    String changedBy,
    String changedByName,
    Instant changedAt,
    String createdBy,
    List<String> neededBy)
    implements QitsEvent {

  public EntityBlockChanged {
    if (eventId == null) {
      eventId = Ids.newId();
    }
    neededBy = neededBy == null ? List.of() : List.copyOf(neededBy);
  }

  /** The shape before qits-3085: {@code createdBy} and {@code neededBy} left out. */
  public EntityBlockChanged(
      UUID eventId,
      String entityId,
      String projectId,
      String archetype,
      long number,
      String qualifiedId,
      String status,
      boolean blocked,
      String reason,
      String changedBy,
      String changedByName,
      Instant changedAt) {
    this(
        eventId, entityId, projectId, archetype, number, qualifiedId, status, blocked, reason,
        changedBy, changedByName, changedAt, null, List.of());
  }

  /** The shape before the readable twins (qits-2952): {@code changedByName} left out. */
  public EntityBlockChanged(
      UUID eventId,
      String entityId,
      String projectId,
      String archetype,
      long number,
      String qualifiedId,
      String status,
      boolean blocked,
      String reason,
      String changedBy,
      Instant changedAt) {
    this(
        eventId, entityId, projectId, archetype, number, qualifiedId, status, blocked, reason,
        changedBy, null, changedAt, null, List.of());
  }

  @Override
  public Instant occurredAt() {
    return changedAt;
  }
}
