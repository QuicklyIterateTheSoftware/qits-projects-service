package eu.wohlben.qits.projects.bus;

import eu.wohlben.qits.eventstream.QitsEvent;
import eu.wohlben.qits.id.Ids;
import java.time.Instant;
import java.util.UUID;

/**
 * <b>{@code IdeaUpdated}</b> (qits-1387): An idea's fields were edited, or its derived status moved because a work write changed the work naming it (then <code>statusBefore</code> is set).
 *
 * <p>One of four idea events, all the same shape, published by {@link IdeaEventAnnouncer} after
 * the write committed. The class lives here, not in a vocabulary jar, for {@code RepositoryRenamed}'s
 * reason; a consumer decodes it into a record of its own. No field spells an envelope word ({@code
 * name}, {@code eventId}'s own accessor aside, {@code occurredAt}, {@code signature}):
 * {@code changedAt} is the envelope's {@code occurredAt}.
 *
 * @param ideaId the idea
 * @param projectId its project
 * @param title its title as the change left it
 * @param status its derived status as the change left it: PLANNED, QUEUED or DONE
 * @param statusBefore the status before, when this change moved it; absent otherwise
 * @param archived whether it is archived now
 * @param archiveReason why, while it is
 * @param changedBy who made the change
 * @param changedByName the readable twin of {@code changedBy} (qits-2952): a person's username, an
 *     agent's or a service's own name unchanged; absent when qits-idp could not be asked
 */
public record IdeaUpdated(
    UUID eventId,
    String ideaId,
    String projectId,
    String title,
    String status,
    String statusBefore,
    boolean archived,
    String archiveReason,
    String changedBy,
    String changedByName,
    Instant changedAt)
    implements QitsEvent {

  public IdeaUpdated {
    if (eventId == null) {
      eventId = Ids.newId();
    }
  }

  /** The shape before the readable twins (qits-2952): {@code changedByName} left out. */
  public IdeaUpdated(
      UUID eventId,
      String ideaId,
      String projectId,
      String title,
      String status,
      String statusBefore,
      boolean archived,
      String archiveReason,
      String changedBy,
      Instant changedAt) {
    this(
        eventId, ideaId, projectId, title, status, statusBefore, archived, archiveReason,
        changedBy, null, changedAt);
  }

  @Override
  public Instant occurredAt() {
    return changedAt;
  }
}
