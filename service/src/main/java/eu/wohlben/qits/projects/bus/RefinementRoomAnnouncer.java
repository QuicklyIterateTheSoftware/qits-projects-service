package eu.wohlben.qits.projects.bus;

import eu.wohlben.qits.entities.control.EntityQualifier;
import eu.wohlben.qits.entities.entity.WorkEntity;
import eu.wohlben.qits.eventstream.QitsEventBus;
import io.quarkus.arc.DefaultBean;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;
import java.time.Instant;

/**
 * Publishes {@link RefinementRoomChanged} (qits-3088). Called by {@code
 * refinementhost/RefinementRoomEvents}, which decides when a room changed and reads the row; this
 * only renders the qualified id and publishes.
 *
 * <p>{@code @DefaultBean}, like every announcer here: the suite's {@code
 * RecordingRefinementRoomAnnouncer} overrides {@link #publish} alone, so no test reaches the bus.
 * {@code QitsEventBus.publish} never throws (an undelivered event goes to its outbox), and the
 * caller catches anything that does.
 */
@ApplicationScoped
@DefaultBean
public class RefinementRoomAnnouncer {

  @Inject QitsEventBus bus;

  @Inject ProjectSlugs slugs;

  @Inject Instance<EntityQualifier> qualifier;

  /**
   * One change of one room.
   *
   * @param entity the refined work item, or null when it could not be read (a discard racing its
   *     item's delete): the event then goes out without a qualified id
   */
  public void onRoomChanged(
      String projectId, String workId, WorkEntity entity, long refinementId, String kind) {
    publish(
        new RefinementRoomChanged(
            null, slugs.orId(projectId), workId, qualifiedId(entity), refinementId, kind, Instant.now()));
  }

  /** {@code <project-slug>-<number>}, or null: a decoration, never a failure. */
  private String qualifiedId(WorkEntity entity) {
    if (entity == null || qualifier.isUnsatisfied()) {
      return null;
    }
    try {
      return qualifier.get().qualifiedId(entity);
    } catch (RuntimeException e) {
      return null;
    }
  }

  /** The bus half. Overridden by the suite's recording double, and by nothing else. */
  protected void publish(RefinementRoomChanged event) {
    bus.publish(event);
  }
}
