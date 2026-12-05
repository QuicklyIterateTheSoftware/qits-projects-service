package eu.wohlben.qits.projects.bus;

import eu.wohlben.qits.projects.control.ProjectService;
import io.quarkus.narayana.jta.QuarkusTransaction;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import org.jboss.logging.Logger;

/**
 * {@link ProjectSlugs} answered from {@code domain}'s project table (qits-2952).
 *
 * <p><b>Its own transaction, always</b>, as {@code api/ProjectSlugEntityQualifier} reads the same
 * row: an announcer may run inside an {@code entities} write or after a commit, and the two
 * datasources are local and non-XA, so the read is {@code requiringNew}.
 *
 * <p><b>A slug once read is kept.</b> A project's slug is written once, when the project is created,
 * and never changes; a new project with an old slug has a new id. So the cache needs no expiry, and
 * only a miss (an id naming no project, or a read that failed) is asked again next time.
 */
@ApplicationScoped
public class DomainProjectSlugs implements ProjectSlugs {

  private static final Logger LOG = Logger.getLogger(DomainProjectSlugs.class);

  @Inject ProjectService projects;

  private final Map<String, String> slugs = new ConcurrentHashMap<>();

  @Override
  public Optional<String> of(String projectId) {
    if (projectId == null || projectId.isBlank()) {
      return Optional.empty();
    }
    String known = slugs.get(projectId);
    if (known != null) {
      return Optional.of(known);
    }
    try {
      String slug =
          QuarkusTransaction.requiringNew()
              .call(() -> projects.slugsByIds(Set.of(projectId)).get(projectId));
      if (slug == null || slug.isBlank()) {
        return Optional.empty();
      }
      slugs.put(projectId, slug);
      return Optional.of(slug);
    } catch (RuntimeException e) {
      LOG.debugf(e, "Could not read the slug of project %s", projectId);
      return Optional.empty();
    }
  }
}
