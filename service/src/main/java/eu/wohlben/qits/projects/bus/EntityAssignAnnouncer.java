package eu.wohlben.qits.projects.bus;

import eu.wohlben.qits.entities.control.AssigneeAnnouncer;
import eu.wohlben.qits.entities.control.AssigneeChange;
import eu.wohlben.qits.eventstream.QitsEventBus;
import io.quarkus.arc.DefaultBean;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.util.List;

/**
 * Publishes {@link EntityAssigned} for the {@code entities} port {@link AssigneeAnnouncer}
 * (qits-2518). The port is told by {@code AssigneeWrites}, the one writer of the assignee, after the
 * transaction committed — so the create, the PATCH, the PUT-shaped transition and the dispatch are
 * all covered without any of them announcing.
 *
 * <p>{@code changedByName} is the one {@code AssigneeWrites} read inside the write through {@code
 * AssignerNames} ({@code entities/api/CallerAssignerNames}): {@code "<qualified id>'s agent"} for a
 * workspace agent's bearer whose work item resolves, as a comment's author reads (qits-1448); the
 * caller's display name for any other request by {@code changedBy}; {@code changedBy} otherwise.
 * Where that is a person's bare account id, the event carries their username instead (qits-2952).
 *
 * <p>{@code @DefaultBean}, like every announcer here: the suite's {@code
 * RecordingEntityAssignAnnouncer} overrides {@link #publish} alone, so no test reaches the bus.
 */
@ApplicationScoped
@DefaultBean
public class EntityAssignAnnouncer implements AssigneeAnnouncer {

  @Inject QitsEventBus bus;

  @Inject UserNames names;

  @Inject ProjectSlugs slugs;

  @Override
  public void onAssigneeChanged(AssigneeChange change) {
    publish(event(change, names, slugs, change.neededBy()));
  }

  /** The bus half. Overridden by the suite's recording double, and by nothing else. */
  protected void publish(EntityAssigned event) {
    bus.publish(event);
  }

  static EntityAssigned event(AssigneeChange change) {
    return event(change, UserNames.NONE);
  }

  /**
   * The event with {@code changedByName} made readable (qits-2952): where the display name fell back
   * to the principal, a person's account id, it is that person's username ({@link
   * UserNames#displayName}).
   */
  static EntityAssigned event(AssigneeChange change, UserNames names) {
    return event(change, names, ProjectSlugs.NONE);
  }

  /** The event with {@code projectId} as the project's slug (qits-2952), where it can be read. */
  static EntityAssigned event(AssigneeChange change, UserNames names, ProjectSlugs slugs) {
    return event(change, names, slugs, List.of());
  }

  /** The event with {@code neededBy} (qits-3023): the roots of the items that need it. */
  static EntityAssigned event(
      AssigneeChange change, UserNames names, ProjectSlugs slugs, List<String> neededBy) {
    String changedByName = names.displayName(change.changedByName(), change.changedBy());
    return new EntityAssigned(
        null,
        change.entityId(),
        slugs.orId(change.projectId()),
        change.archetype() == null ? null : change.archetype().name(),
        change.number(),
        change.qualifiedId(),
        change.title(),
        change.status(),
        change.assignee(),
        change.previousAssignee(),
        change.claimed(),
        change.changedBy(),
        changedByName == null ? change.changedBy() : changedByName,
        change.changedAt(),
        neededBy);
  }
}
