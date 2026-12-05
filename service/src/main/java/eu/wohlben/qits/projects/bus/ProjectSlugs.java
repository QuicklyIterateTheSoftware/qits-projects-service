package eu.wohlben.qits.projects.bus;

import java.util.Optional;

/**
 * The project's logical id, its slug, for the {@code projectId} an event carries (qits-2952, epic
 * qits-2909: the project is always named by its slug).
 *
 * <ul>
 *   <li>A project's id is answered with its slug.
 *   <li>Empty when there is no id, or the slug cannot be read right now. The announcer then keeps
 *       the id as it was handed over and publishes anyway: every consumer reads {@code projectId}
 *       as a UUID or a slug (qits-3077 to qits-3083, qits-3160), so a missing slug never stops an
 *       event.
 * </ul>
 *
 * <p>The lifecycle events of a project itself ({@code ProjectCreated}, {@code ProjectChanged},
 * {@code ProjectDeleted}) do not go through here: they are where a consumer learns which slug an id
 * has (qits-edge, qits-events), and they carry the slug beside the id already.
 */
public interface ProjectSlugs {

  /** No slugs at all: every id stays as it is. What a builder outside the application uses. */
  ProjectSlugs NONE = projectId -> Optional.empty();

  Optional<String> of(String projectId);

  /** The slug of {@code projectId}, else {@code projectId} unchanged; never throws. */
  default String orId(String projectId) {
    if (projectId == null || projectId.isBlank()) {
      return projectId;
    }
    try {
      return of(projectId).orElse(projectId);
    } catch (RuntimeException e) {
      return projectId;
    }
  }
}
