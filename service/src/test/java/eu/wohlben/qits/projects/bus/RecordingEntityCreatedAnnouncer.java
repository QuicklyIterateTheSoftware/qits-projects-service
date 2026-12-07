package eu.wohlben.qits.projects.bus;

import jakarta.enterprise.context.ApplicationScoped;
import java.util.ArrayList;
import java.util.List;

/**
 * The suite's {@link EntityCreatedAnnouncer} (qits-2976): records each {@link EntityCreated}
 * instead of publishing it. An ordinary bean over the {@code @DefaultBean}, so it wins the injection
 * point; the mapping and the readable twins still run.
 */
@ApplicationScoped
public class RecordingEntityCreatedAnnouncer extends EntityCreatedAnnouncer {

  private final List<EntityCreated> published = new ArrayList<>();

  @Override
  protected synchronized void publish(EntityCreated event) {
    published.add(event);
    super.publish(event); // on to the bus, dark in %test: only its PublishObservers see it
  }

  /**
   * Every {@link EntityCreated} recorded about {@code projectId}, in order: named by the
   * project's slug since qits-2952, so an id is matched by its slug too.
   */
  public synchronized List<EntityCreated> of(String projectId) {
    return published.stream().filter(event -> named(projectId, event.projectId())).toList();
  }

  private boolean named(String projectId, String eventProjectId) {
    return projectId.equals(eventProjectId) || slugs.orId(projectId).equals(eventProjectId);
  }

  public synchronized void reset() {
    published.clear();
  }
}
