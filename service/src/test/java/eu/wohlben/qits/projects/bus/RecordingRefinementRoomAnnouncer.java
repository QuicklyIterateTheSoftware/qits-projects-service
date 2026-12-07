package eu.wohlben.qits.projects.bus;

import jakarta.enterprise.context.ApplicationScoped;
import java.util.ArrayList;
import java.util.List;

/**
 * The suite's {@link RefinementRoomAnnouncer} (qits-3088): records each {@link
 * RefinementRoomChanged} instead of publishing it. An ordinary bean over the {@code @DefaultBean},
 * so it wins the injection point; the qualified id is still rendered by the real announcer.
 *
 * <p><b>It does not hand the event on to the bus</b> (qits-3314), unlike the other recording
 * announcers: every production path reaches it from {@code refinementhost/RefinementRoomEvents}, on
 * a virtual thread of its own after an asynchronous, debounced hint, so the event races the
 * response of the door that caused it — and lands in later requests' windows. Forwarded, {@code
 * GoldenMasterRecordingTest}'s {@code publishes} would name it on some runs and not on others; an
 * event published after the response is not recorded, and this one is never ordered before it.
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
