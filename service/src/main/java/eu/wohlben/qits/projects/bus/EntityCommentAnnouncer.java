package eu.wohlben.qits.projects.bus;

import eu.wohlben.qits.entities.control.EntityQualifier;
import eu.wohlben.qits.entities.control.NeededBy;
import eu.wohlben.qits.entities.dto.CommentDto;
import eu.wohlben.qits.entities.entity.WorkEntity;
import eu.wohlben.qits.eventstream.QitsEventBus;
import io.quarkus.arc.DefaultBean;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;
import java.time.Instant;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Publishes {@link EntityCommented} for a comment the comment door wrote (qits-1660). The door calls
 * it after the write commits, and a failure here never fails the comment.
 *
 * <p>{@code @DefaultBean}, like every announcer here: the suite's {@code
 * RecordingEntityCommentAnnouncer} overrides {@link #publish} alone, so no test reaches the bus.
 */
@ApplicationScoped
@DefaultBean
public class EntityCommentAnnouncer {

  /**
   * {@code @name}, not inside a word or an e-mail address. A name may hold {@code -} or {@code .}
   * between its characters, so {@code @desk-admin} is not {@code @desk}, and {@code @desk.} is.
   */
  private static final Pattern MENTION =
      Pattern.compile("(?<![\\w@.])@([A-Za-z0-9_]+(?:[-.][A-Za-z0-9_]+)*)");

  @Inject QitsEventBus bus;

  @Inject UserNames names;

  @Inject ProjectSlugs slugs;

  @Inject Instance<EntityQualifier> qualifier;

  /** Who needs the item (qits-3023); unresolvable in a suite without it, then nobody. */
  @Inject Instance<NeededBy> neededBy;

  /**
   * @param rootEntityId the entity's root work item ({@code WorkEntityService.auditRootOf})
   * @param authorName the author's display name ({@code CallerDisplayName}); where that fell back
   *     to the principal, a person's account id, the event names them by username (qits-2952)
   */
  public void onCommented(
      WorkEntity entity,
      String rootEntityId,
      CommentDto comment,
      String authorName,
      String changedBy) {
    publish(
        event(
            entity,
            rootEntityId,
            comment,
            names.displayName(authorName, changedBy),
            changedBy,
            qualifiedId(entity),
            names.orNull(changedBy),
            slugs,
            neededBy(entity)));
  }

  /** The roots needing the item, read after the comment committed; empty when unknown. */
  private List<String> neededBy(WorkEntity entity) {
    if (entity == null || !neededBy.isResolvable()) {
      return List.of();
    }
    return neededBy.get().roots(entity.id);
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
  protected void publish(EntityCommented event) {
    bus.publish(event);
  }

  static EntityCommented event(
      WorkEntity entity,
      String rootEntityId,
      CommentDto comment,
      String authorName,
      String changedBy) {
    return event(
        entity, rootEntityId, comment, authorName, changedBy, null, null, ProjectSlugs.NONE);
  }

  /**
   * The event with its readable twins (qits-2952): {@code qualifiedId} beside {@code entityId}, and
   * {@code changedByName} beside {@code changedBy}; each null when it could not be had.
   */
  static EntityCommented event(
      WorkEntity entity,
      String rootEntityId,
      CommentDto comment,
      String authorName,
      String changedBy,
      String qualifiedId,
      String changedByName) {
    return event(
        entity,
        rootEntityId,
        comment,
        authorName,
        changedBy,
        qualifiedId,
        changedByName,
        ProjectSlugs.NONE);
  }

  /** The event with {@code projectId} as the project's slug (qits-2952), where it can be read. */
  static EntityCommented event(
      WorkEntity entity,
      String rootEntityId,
      CommentDto comment,
      String authorName,
      String changedBy,
      String qualifiedId,
      String changedByName,
      ProjectSlugs slugs) {
    return event(
        entity,
        rootEntityId,
        comment,
        authorName,
        changedBy,
        qualifiedId,
        changedByName,
        slugs,
        List.of());
  }

  /** The event with {@code neededBy} (qits-3023): the roots of the items that need it. */
  static EntityCommented event(
      WorkEntity entity,
      String rootEntityId,
      CommentDto comment,
      String authorName,
      String changedBy,
      String qualifiedId,
      String changedByName,
      ProjectSlugs slugs,
      List<String> neededBy) {
    return new EntityCommented(
        null,
        comment.id(),
        entity.id,
        rootEntityId == null ? entity.id : rootEntityId,
        slugs.orId(entity.projectId),
        entity.archetype == null ? null : entity.archetype.name(),
        entity.number,
        entity.title,
        comment.author(),
        authorName,
        comment.authorAgentOf(),
        changedBy,
        qualifiedId,
        changedByName,
        mentions(comment.body()),
        comment.createdAt() == null ? Instant.now() : comment.createdAt(),
        neededBy);
  }

  /** Every {@code @name} in {@code body}, lower case, in order, each once. */
  static List<String> mentions(String body) {
    if (body == null) {
      return List.of();
    }
    Set<String> found = new LinkedHashSet<>();
    Matcher matcher = MENTION.matcher(body);
    while (matcher.find()) {
      found.add(matcher.group(1).toLowerCase(Locale.ROOT));
    }
    return List.copyOf(found);
  }
}
