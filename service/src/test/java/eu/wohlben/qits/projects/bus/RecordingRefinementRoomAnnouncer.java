package eu.wohlben.qits.projects.bus;

import jakarta.enterprise.context.ApplicationScoped;
import java.util.ArrayList;
import java.util.List;

/**
 * The suite's {@link RefinementRoomAnnouncer} (qits-3088): records each {@link
 * RefinementRoomChanged} instead of publishing it. An ordinary bean over the {@code @DefaultBean},
 * so it wins the injection point; the qualified id is still rendered by the real announcer.
 */
@ApplicationScoped
public class RecordingRefinementRoomAnnouncer extends RefinementRoomAnnouncer {

  private final List<RefinementRoomChanged> published = new ArrayList<>();

  @Override
  protected synchronized void publish(RefinementRoomChanged event) {
    published.add(event);
  }

  /** Every event recorded about {@code refinementId}, in order. */
  public synchronized List<RefinementRoomChanged> of(long refinementId) {
    return published.stream().filter(event -> event.refinementId() == refinementId).toList();
  }

  /** The kinds recorded about {@code refinementId}, in order. */
  public synchronized List<String> kindsOf(long refinementId) {
    return of(refinementId).stream().map(RefinementRoomChanged::kind).toList();
  }
}
