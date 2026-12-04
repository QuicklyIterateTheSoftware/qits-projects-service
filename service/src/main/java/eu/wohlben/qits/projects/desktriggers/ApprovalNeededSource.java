package eu.wohlben.qits.projects.desktriggers;

import eu.wohlben.qits.eventstream.control.EventFrame;
import eu.wohlben.qits.projects.bus.ApprovalRequirementChanged;
import eu.wohlben.qits.projects.control.ReleaseRequests;
import eu.wohlben.qits.projects.entity.DeskTriggerEvent;
import eu.wohlben.qits.projects.entity.Project;
import eu.wohlben.qits.projects.entity.ReleaseRequest;
import eu.wohlben.qits.projects.entity.ReleaseRequestApprovalNotice;
import io.quarkus.narayana.jta.QuarkusTransaction;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import org.eclipse.microprofile.config.inject.ConfigProperty;

/**
 * <b>A release request waits on an approval the desk may give</b> (epic qits-1604).
 *
 * <p>Reads this service's own {@link ApprovalRequirementChanged}. It qualifies when the requirement
 * is {@code OPEN} and its {@code admits} names {@code desk}: that list already reflects the
 * project's {@code front_desk.delivery.approves} ({@code ApprovalPolicy.admitDesk}), so there is no
 * second policy to consult here. One line per (request, requirement) — two open requirements of one
 * fold are two lines, because the label names the requirement.
 *
 * <p>The label is what the request is about — its items' text, derived from its sources now
 * ({@link ReleaseRequests#textOf}; left out for a request that is gone) — then
 * what it waits on. The cause is {@code fold <sha8>}: a fold has no actor, and the phrase can never
 * equal a desk's subject.
 *
 * <p><b>Raised again while it waits</b> (qits-3096). The event is said once, and a request can
 * wait on the desk all night, so {@link #scan} reads {@code release_request_approval_notice} on
 * every sweep pass: a requirement announced OPEN, admitting {@code desk}, at the fold the request
 * is PENDING at now, and settled by no later notice of that fold. Its first repeat is due an hour
 * after the notice ({@link #FIRST_REPEAT}), then one every {@code
 * qits.projects.desk-triggers.reraise.every} ({@link DeskTriggerRaises}), each keyed by {@link
 * #waitKey} and its raise ordinal and labelled with how long it has waited ({@code <summary>;
 * waits on <requirement> for 3h 0m: <reason>}). A new fold or a settled notice ends the repeats;
 * nothing is repeated past {@code qits.projects.desk-triggers.stall.max-age}, and both clocks run
 * from the later of the notice and {@code project.delivery_enabled_at}, {@link
 * RequestStalledSource}'s rule.
 *
 * <p><b>Still holds</b> (qits-2501, {@link #holds}) while the request is PENDING — the one state a
 * request held by the approval gate is in — its current {@code merged_sha} is still the line's
 * fold, and the requirement the label names has not been settled at that fold (no SATISFIED,
 * DECLINED or VOID in {@code release_request_approval_notice}, the ledger {@code
 * RequestStalledSource} reads for the same question). It reads only this service's rows. A newer
 * line of the same request in a window supersedes the older ones, and supersedes the request's
 * request-failed lines too ({@link RequestFailedSource#supersededBy}).
 */
@ApplicationScoped
public class ApprovalNeededSource implements DeskTriggerSource {

  /** Storage — see {@link DeskTriggerSource#id()}. */
  static final String ID = "approval-needed";

  private static final String OPEN = "OPEN";

  /** {@code ApprovalRole.DESK_WORD}, as {@code admits} renders the desk. */
  private static final String DESK = "desk";

  /** When the first repeat of a wait is due, after the notice that opened it (qits-3096). */
  static final Duration FIRST_REPEAT = Duration.ofHours(1);

  /** {@code waits on <requirement> for 3h 0m}: a repeat's duration, read back off the label. */
  private static final Pattern WAITED = Pattern.compile(" for \\d+(h \\d+)?m$");

  /** Derives what a request is about; null on an instance built outside CDI, which leaves it out. */
  @Inject ReleaseRequests requests;

  /** How often a wait that lasts is raised again (qits-3096). */
  @ConfigProperty(name = DeskTriggerRaises.EVERY, defaultValue = "PT2H")
  Duration every = DeskTriggerRaises.DEFAULT_EVERY;

  /** No repeat of a wait older than this: {@link RequestStalledSource}'s cap. */
  @ConfigProperty(name = "qits.projects.desk-triggers.stall.max-age", defaultValue = "P7D")
  Duration maxAge = Duration.ofDays(7);

  @Override
  public String id() {
    return ID;
  }

  @Override
  public int order() {
    return 20;
  }

  @Override
  public Set<String> signatures() {
    return Set.of(ApprovalRequirementChanged.class.getSimpleName());
  }

  @Override
  public List<DeskTrigger> qualify(EventFrame frame) {
    ApprovalRequirementChanged changed =
        DeskTriggerFrames.decode(frame, ApprovalRequirementChanged.class);
    if (!OPEN.equals(changed.state())
        || changed.projectId() == null
        || !changed.admits().contains(DESK)
        || changed.releaseRequestQualifiedId() == null) {
      return List.of();
    }
    Instant occurredAt = changed.changedAt() == null ? frame.occurredAt() : changed.changedAt();
    return List.of(
        new DeskTrigger(
            changed.projectId(),
            changed.releaseRequestQualifiedId(),
            changed.releaseRequestId(),
            "fold " + sha8(changed.mergedSha()),
            label(changed),
            DeskTriggerFrames.eventIdOf(frame),
            occurredAt));
  }

  /**
   * The waits that still wait, raised again (qits-3096): one line per (request, requirement) whose
   * OPEN notice admits the desk at the fold the request is PENDING at, unsettled there, once its
   * current raise is due and no window holds it yet.
   */
  @Override
  public List<DeskTrigger> scan(Instant now) {
    List<ReleaseRequestApprovalNotice> notices =
        ReleaseRequestApprovalNotice.list("announcedAt > ?1", now.minus(maxAge));
    Set<List<String>> settled = new HashSet<>();
    for (ReleaseRequestApprovalNotice notice : notices) {
      if (!OPEN.equals(notice.state)) {
        settled.add(List.of(notice.requestId, notice.mergedSha, notice.requirementId));
      }
    }
    Map<String, Optional<ReleaseRequest>> rows = new HashMap<>();
    Map<String, Optional<Instant>> enabledAt = new HashMap<>();
    List<DeskTrigger> triggers = new ArrayList<>();
    for (ReleaseRequestApprovalNotice notice : notices) {
      if (!OPEN.equals(notice.state)
          || !admitsDesk(notice.admits)
          || settled.contains(List.of(notice.requestId, notice.mergedSha, notice.requirementId))) {
        continue;
      }
      ReleaseRequest row =
          rows.computeIfAbsent(
                  notice.requestId,
                  id -> Optional.ofNullable(ReleaseRequest.<ReleaseRequest>findById(id)))
              .orElse(null);
      if (row == null
          || row.state != ReleaseRequest.State.PENDING
          || row.projectId == null
          || row.qualifiedId == null
          || !notice.mergedSha.equals(row.mergedSha)) {
        continue;
      }
      Instant clamp =
          enabledAt
              .computeIfAbsent(
                  row.projectId,
                  id -> {
                    Project project = Project.findById(id);
                    return Optional.ofNullable(project == null ? null : project.deliveryEnabledAt);
                  })
              .orElse(null);
      Instant since =
          clamp != null && clamp.isAfter(notice.announcedAt) ? clamp : notice.announcedAt;
      if (!since.plus(maxAge).isAfter(now)) {
        continue;
      }
      long raise = DeskTriggerRaises.ordinal(since.plus(FIRST_REPEAT), now, every);
      if (raise < 0) {
        continue;
      }
      UUID key =
          DeskTriggerRaises.key(
              waitKey(row.id, notice.requirementId, notice.mergedSha), raise);
      if (DeskTriggerEvent.count("source = ?1 and eventId = ?2", ID, key) > 0) {
        continue;
      }
      triggers.add(
          new DeskTrigger(
              row.projectId,
              row.qualifiedId,
              row.id,
              "fold " + sha8(notice.mergedSha),
              label(
                  summaryOf(row.id),
                  notice.requirementId,
                  RequestStalledSource.human(Duration.between(since, now)),
                  notice.reason),
              key,
              now));
    }
    return triggers;
  }

  /**
   * The synthetic event id of one wait's repeats (qits-3096): the request, the requirement and the
   * fold. The first line, from the event, keeps the event's id.
   */
  static UUID waitKey(String requestId, String requirementId, String sha) {
    return UUID.nameUUIDFromBytes(
        (ID + "|" + requestId + "|" + requirementId + "|" + sha).getBytes(StandardCharsets.UTF_8));
  }

  /** Whether a notice's rendered, space-separated {@code admits} names {@link #DESK}. */
  private static boolean admitsDesk(String admits) {
    return admits != null && Arrays.asList(admits.strip().split("\\s+")).contains(DESK);
  }

  /** A newer approval line of the same request names it at its current fold. */
  @Override
  public boolean supersedesOlderLinesOfItsItem() {
    return true;
  }

  /**
   * The request still waits at the line's fold on the requirement it names. A request this service
   * no longer has holds: there is nothing to read the answer from.
   */
  @Override
  public boolean holds(DeskTriggerEventRow line, Instant now) {
    if (line.itemId() == null) {
      return true;
    }
    return QuarkusTransaction.requiringNew().call(() -> holdsNow(line));
  }

  private static boolean holdsNow(DeskTriggerEventRow line) {
    ReleaseRequest row = ReleaseRequest.findById(line.itemId());
    if (row == null) {
      return true;
    }
    if (row.state != ReleaseRequest.State.PENDING) {
      return false;
    }
    String sha8 = foldOf(line.cause());
    if (sha8 != null && (row.mergedSha == null || !row.mergedSha.startsWith(sha8))) {
      return false;
    }
    if (row.mergedSha == null) {
      return true;
    }
    List<ReleaseRequestApprovalNotice> notices =
        ReleaseRequestApprovalNotice.list(
            "requestId = ?1 and mergedSha = ?2", row.id, row.mergedSha);
    String requirement = requirementOf(line.label());
    if (requirement != null) {
      return notices.stream()
          .noneMatch(
              notice ->
                  requirement.equals(notice.requirementId)
                      && !ReleaseRequestApprovalNotice.State.OPEN.name().equals(notice.state));
    }
    // No requirement to read off the label: any requirement still open and unsettled at the fold.
    if (notices.isEmpty()) {
      return true;
    }
    Set<String> settled =
        notices.stream()
            .filter(n -> !ReleaseRequestApprovalNotice.State.OPEN.name().equals(n.state))
            .map(n -> n.requirementId)
            .collect(Collectors.toSet());
    return notices.stream()
        .anyMatch(
            n ->
                ReleaseRequestApprovalNotice.State.OPEN.name().equals(n.state)
                    && !settled.contains(n.requirementId));
  }

  /** The sha8 of {@code fold <sha8>}; null for any other cause, or an unknown fold. */
  static String foldOf(String cause) {
    if (cause == null || !cause.startsWith("fold ")) {
      return null;
    }
    String sha8 = cause.substring("fold ".length()).strip();
    return sha8.isEmpty() || "unknown".equals(sha8) ? null : sha8;
  }

  /**
   * The requirement id of {@link #label}'s {@code waits on <requirement>[ for <duration>][:
   * <reason>]}, the last such clause; null when the label carries none. A repeat's duration
   * (qits-3096) is not part of the id.
   */
  static String requirementOf(String label) {
    if (label == null) {
      return null;
    }
    int at = label.lastIndexOf("waits on ");
    if (at < 0 || (at > 0 && !label.startsWith("; ", at - 2))) {
      return null;
    }
    String rest = label.substring(at + "waits on ".length());
    int colon = rest.indexOf(": ");
    String requirement =
        WAITED.matcher((colon < 0 ? rest : rest.substring(0, colon)).strip()).replaceFirst("");
    return requirement.isEmpty() ? null : requirement;
  }

  @Override
  public String render(String projectSlug, List<DeskTriggerEventRow> events) {
    return "Needs your approval:\n"
        + events.stream()
            .map(event -> event.line() + (event.cause() == null ? "" : ", " + event.cause()))
            .collect(Collectors.joining("\n"));
  }

  /** {@code <summary>; waits on <requirement>: <reason>}, each part left out when absent. */
  private String label(ApprovalRequirementChanged changed) {
    return label(
        summaryOf(changed.releaseRequestId()), changed.requirementId(), null, changed.reason());
  }

  /**
   * {@code <summary>; waits on <requirement>[ for <waited>]: <reason>}, each part left out when
   * absent; {@code waited} is a repeat's (qits-3096).
   */
  private static String label(String summary, String requirement, String waited, String reason) {
    String waits =
        "waits on "
            + requirement
            + (waited == null ? "" : " for " + waited)
            + (isBlank(reason) ? "" : ": " + reason);
    return isBlank(summary) ? waits : summary + "; " + waits;
  }

  /**
   * What the request is about: its items' labels joined (qits-1673), derived from the sources it
   * carries now, so the line names the work, not a typed sentence.
   */
  private String summaryOf(String releaseRequestId) {
    if (releaseRequestId == null || requests == null) {
      return null;
    }
    return requests.textOf(releaseRequestId);
  }

  private static String sha8(String sha) {
    if (sha == null) {
      return "unknown";
    }
    return sha.length() <= 8 ? sha : sha.substring(0, 8);
  }

  private static boolean isBlank(String value) {
    return value == null || value.isBlank();
  }
}
