package eu.wohlben.qits.projects.bus;

import eu.wohlben.qits.entities.control.CreationAnnouncer;
import eu.wohlben.qits.entities.control.EntityQualifier;
import eu.wohlben.qits.entities.entity.WorkEntity;
import eu.wohlben.qits.eventstream.QitsEventBus;
import io.quarkus.arc.DefaultBean;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;
import java.time.Instant;
import org.jboss.logging.Logger;

/**
 * Publishes {@link EntityCreated} for the {@code entities} port {@link CreationAnnouncer}
 * (qits-2976). {@code WorkEntityService.create} tells it after the write committed, so every create
 * door is covered without any of them announcing.
 *
 * <p><b>It never throws</b>: a failed publish is a WARN here, and the create it reports has already
 * committed. {@code publish} attempts the PUT inline and leaves delivery to the outbox after the
 * publish timeout, as every announcer here does.
 *
 * <p>{@code @DefaultBean}, like every announcer here: the suite's {@code
 * RecordingEntityCreatedAnnouncer} overrides {@link #publish} alone, so no test reaches the bus.
 */
@ApplicationScoped
@DefaultBean
public class EntityCreatedAnnouncer implements CreationAnnouncer {

  private static final Logger LOG = Logger.getLogger(EntityCreatedAnnouncer.class);

  @Inject QitsEventBus bus;

  @Inject UserNames names;

  @Inject ProjectSlugs slugs;

  @Inject Instance<EntityQualifier> qualifier;

  @Override
  public void onCreated(WorkEntity entity, String rootEntityId, String changedBy) {
    if (entity == null) {
      return;
    }
    try {
      publish(
          event(
              entity,
              rootEntityId,
              changedBy,
              qualifiedId(entity),
              names.orNull(changedBy),
              slugs));
    } catch (RuntimeException e) {
      LOG.warnf(e, "Could not announce the creation of %s %s", entity.archetype, entity.id);
    }
  }

  /** The bus half. Overridden by the suite's recording double, and by nothing else. */
  protected void publish(EntityCreated event) {
    bus.publish(event);
  }

  /** {@code <project-slug>-<number>}, or null: a decoration, never a failure. */
  private String qualifiedId(WorkEntity entity) {
    if (qualifier.isUnsatisfied()) {
      return null;
    }
    try {
      return qualifier.get().qualifiedId(entity);
    } catch (RuntimeException e) {
      return null;
    }
  }

  /**
   * The event for a created row — static and package-visible so a test can state what would have
   * crossed the wire without reaching the bus.
   */
  static EntityCreated event(
      WorkEntity entity,
      String rootEntityId,
      String changedBy,
      String qualifiedId,
      String changedByName) {
    return event(entity, rootEntityId, changedBy, qualifiedId, changedByName, ProjectSlugs.NONE);
  }

  /** The event with {@code projectId} as the project's slug (qits-2952), where it can be read. */
  static EntityCreated event(
      WorkEntity entity,
      String rootEntityId,
      String changedBy,
      String qualifiedId,
      String changedByName,
      ProjectSlugs slugs) {
    return new EntityCreated(
        null,
        entity.id,
        rootEntityId == null ? entity.id : rootEntityId,
        slugs.orId(entity.projectId),
        entity.archetype == null ? null : entity.archetype.name(),
        entity.number,
        qualifiedId,
        entity.title,
        entity.status,
        changedBy,
        changedByName,
        entity.createdAt == null ? Instant.now() : entity.createdAt);
  }
}
