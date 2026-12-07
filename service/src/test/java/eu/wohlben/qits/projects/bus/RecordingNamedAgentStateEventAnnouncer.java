package eu.wohlben.qits.projects.bus;

import eu.wohlben.qits.eventstream.QitsEvent;
import jakarta.enterprise.context.ApplicationScoped;
import java.util.ArrayList;
import java.util.List;

/**
 * The suite's {@link NamedAgentStateEventAnnouncer} (qits-2157): records each {@link
 * NamedAgentStateChanged} instead of publishing it, so a test can see what a named agent's state
 * change announced. An ordinary bean over the {@code @DefaultBean}, so it wins the injection point;
 * the wire mapping ({@link NamedAgentStateEventAnnouncer#event}) still runs.
 *
 * <p><b>It does not hand the event on to the bus</b> (qits-3314), unlike the other recording
 * announcers: every production path reaches it from {@code NamedAgentHost.observeLater}, on a
 * virtual thread of its own, so the event races the response of the door that caused it — and lands in later requests' windows. Forwarded, {@code
 * GoldenMasterRecordingTest}'s {@code publishes} would name it on some runs and not on others; an
 * event published after the response is not recorded, and this one is never ordered before it.
 */
@ApplicationScoped
public class RecordingNamedAgentStateEventAnnouncer extends NamedAgentStateEventAnnouncer {

  private final List<QitsEvent> published = new ArrayList<>();

  @Override
  protected synchronized void publish(QitsEvent event) {
    published.add(event);
  }

  /**
   * Every {@link NamedAgentStateChanged} recorded about {@code projectId}, in order: named by the
   * project's slug since qits-2952, so an id is matched by its slug too.
   */
  public synchronized List<NamedAgentStateChanged> of(String projectId) {
    return published.stream()
        .filter(NamedAgentStateChanged.class::isInstance)
        .map(NamedAgentStateChanged.class::cast)
        .filter(
            event ->
                projectId.equals(event.projectId())
                    || slugs.orId(projectId).equals(event.projectId()))
        .toList();
  }

  public synchronized void reset() {
    published.clear();
  }
}
