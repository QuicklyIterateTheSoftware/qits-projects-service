package eu.wohlben.qits.projects.bus;

import eu.wohlben.qits.eventstream.QitsEvent;
import eu.wohlben.qits.id.Ids;
import java.time.Instant;
import java.util.UUID;

/**
 * A work item was created (qits-2976): an epic, a ticket, a feature, a task or an issue, through
 * any create door.
 *
 * <p>Published once per create, after the commit — what lets a reader keyed on a project's open
 * issues (the landing app's desk badge) re-read when a new one appears, where until now only a move
 * said anything. Ids are strings and the archetype is its declared word, for {@link
 * EntityTransitioned}'s reason; {@code projectId} names the project by its slug, as on every other
 * work-item event here (qits-2952), and by its id only when the slug could not be read. {@code createdAt} is the record's {@link #occurredAt}, named for the fact so {@code
 * CanonicalJson}'s mix-in does not drop it. Registered in {@link EventWireReflection}.
 *
 * @param entityId the item
 * @param rootEntityId the item's root work item: the item itself for an epic, a ticket or an issue,
 *     its epic for a feature or a task
 * @param projectId the item's project
 * @param archetype the item's archetype, as the declared word
 * @param number the item's per-project number, the {@code <n>} of {@code <project-slug>-<n>}
 * @param qualifiedId {@code <project-slug>-<number>}, absent when the slug could not be read
 * @param title the item's title
 * @param status the item's status as created ({@code REPORTED} for a lifecycle kind), absent for a
 *     kind with no lifecycle
 * @param changedBy the principal that created it
 * @param changedByName the readable twin of {@code changedBy} (qits-2952): a person's username, an
 *     agent's or a service's own name unchanged; absent when qits-idp could not be asked
 * @param createdAt when the item was created
 */
public record EntityCreated(
    UUID eventId,
    String entityId,
    String rootEntityId,
    String projectId,
    String archetype,
    long number,
    String qualifiedId,
    String title,
    String status,
    String changedBy,
    String changedByName,
    Instant createdAt)
    implements QitsEvent {

  public EntityCreated {
    if (eventId == null) {
      eventId = Ids.newId();
    }
  }

  @Override
  public Instant occurredAt() {
    return createdAt;
  }
}
