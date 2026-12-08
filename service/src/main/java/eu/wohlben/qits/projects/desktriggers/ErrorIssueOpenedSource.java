package eu.wohlben.qits.projects.desktriggers;

import eu.wohlben.qits.eventstream.control.EventFrame;
import jakarta.enterprise.context.ApplicationScoped;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * <b>qits-observability stored an error it had never seen</b> (qits-3555), so the desk can file a
 * ticket for a developer, handle it, or dismiss it.
 *
 * <p>Reads qits-observability's {@code ErrorIssueOpened}. That service folds every ERROR log of a
 * platform service by a fingerprint (service, exception type, code location, normalised message)
 * into one stored issue, and publishes the event once, when a flush inserts the issue. So the
 * detection and the dedupe are that service's: a repeat of a known error raises its count and
 * publishes nothing, and this source adds no state of its own.
 *
 * <p><b>A dismissed error stays quiet.</b> One seen again after a dismissal is published as {@code
 * ErrorIssueRegressed}, which this source does not read.
 *
 * <p><b>The platform project's desk is told</b> ({@link #PROJECT}): the event names no project, and
 * the services whose errors are stored are the platform's. The listener's shared rules drop it
 * while that project's delivery is off. No principal causes an error, and the cause {@code error
 * <fingerprint8>} can never equal a desk subject.
 *
 * <p>{@code item_ref} is {@code error <fingerprint>} and {@code item_id} the fingerprint, the
 * handle every {@code qits observe issues} command takes. The event's id is the bus event's, so
 * V65's {@code (source, event_id, item_ref)} makes a replay add nothing. The event carries no
 * count (it is the first sight); {@code qits observe issues show} prints it.
 *
 * <p>The payload is a local record ({@link WaitClosedSource}'s reasoning), registered for
 * native-image in {@code bus/EventWireReflection}.
 */
@ApplicationScoped
public class ErrorIssueOpenedSource implements DeskTriggerSource {

  /** Storage — see {@link DeskTriggerSource#id()}. */
  static final String ID = "error-opened";

  /** The wire name qits-observability publishes under. */
  static final String SIGNATURE = "ErrorIssueOpened";

  /** The slug of the project whose desk is told: the platform's own. */
  static final String PROJECT = "qits";

  /**
   * The fields this source reads of qits-observability's {@code ErrorIssueOpened}. {@code
   * occurredAt} is the issue's first seen; {@code location} is the code location (the logger or
   * the top in-app frame). Public so {@code bus/EventWireReflection} can name it.
   */
  public record ErrorIssueOpenedPayload(
      String fingerprint,
      String serviceName,
      String serviceVersion,
      String exceptionType,
      String location,
      String message,
      Instant occurredAt) {}

  @Override
  public String id() {
    return ID;
  }

  /** After the out-of-memory kills (45): a new error is often what one leaves behind. */
  @Override
  public int order() {
    return 46;
  }

  @Override
  public Set<String> signatures() {
    return Set.of(SIGNATURE);
  }

  @Override
  public List<DeskTrigger> qualify(EventFrame frame) {
    ErrorIssueOpenedPayload opened = DeskTriggerFrames.decode(frame, ErrorIssueOpenedPayload.class);
    if (isBlank(opened.fingerprint())) {
      return List.of();
    }
    String fingerprint = opened.fingerprint();
    Instant firstSeen = opened.occurredAt() == null ? frame.occurredAt() : opened.occurredAt();
    return List.of(
        new DeskTrigger(
            PROJECT,
            "error " + fingerprint,
            fingerprint,
            "error " + fingerprint.substring(0, Math.min(8, fingerprint.length())),
            label(opened, firstSeen),
            DeskTriggerFrames.eventIdOf(frame),
            firstSeen,
            null,
            null));
  }

  /**
   * {@code qits-ci 2026.1208.1: java.lang.IllegalStateException: no lease; at
   * eu.wohlben.qits.ci.Leases; first seen 2026-12-08T18:00:00Z}. A part the event lacks is left
   * out.
   */
  static String label(ErrorIssueOpenedPayload opened, Instant firstSeen) {
    StringBuilder label =
        new StringBuilder(isBlank(opened.serviceName()) ? "unknown service" : opened.serviceName());
    if (!isBlank(opened.serviceVersion())) {
      label.append(' ').append(opened.serviceVersion());
    }
    label.append(':');
    if (!isBlank(opened.exceptionType())) {
      label.append(' ').append(opened.exceptionType()).append(':');
    }
    label.append(' ').append(isBlank(opened.message()) ? "no message" : opened.message());
    if (!isBlank(opened.location())) {
      label.append("; at ").append(opened.location());
    }
    if (firstSeen != null) {
      label.append("; first seen ").append(firstSeen.truncatedTo(ChronoUnit.SECONDS));
    }
    return label.toString();
  }

  /** {@code - error <fingerprint>: <label>}, under a heading that says how to read and close it. */
  @Override
  public String render(String projectSlug, List<DeskTriggerEventRow> events) {
    return "New errors in qits-observability, each named once. Read one with `qits observe issues"
        + " show <fingerprint> --project "
        + projectSlug
        + "` (count, stack trace, its tickets) or live with `qits observe --filter"
        + " 'service=<service> level>=ERROR'`. Then file a ticket for a developer (`errorIssue`:"
        + " the fingerprint), handle it, or dismiss it with `qits observe issues dismiss"
        + " <fingerprint>`:\n"
        + events.stream()
            .map(
                event ->
                    "- " + event.itemRef() + (isBlank(event.label()) ? "" : ": " + event.label()))
            .collect(Collectors.joining("\n"));
  }

  private static boolean isBlank(String value) {
    return value == null || value.isBlank();
  }
}
