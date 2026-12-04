package eu.wohlben.qits.projects.desktriggers;

import eu.wohlben.qits.eventstream.control.EventFrame;
import eu.wohlben.qits.projects.bus.ReleaseRequestStateChanged;
import eu.wohlben.qits.projects.control.WorkspaceAgentDispatch;
import eu.wohlben.qits.projects.control.BranchDeliveryNotices;
import eu.wohlben.qits.projects.control.FoldAttempt;
import eu.wohlben.qits.projects.control.gate.FoldFailure;
import eu.wohlben.qits.projects.entity.BranchDelivery;
import eu.wohlben.qits.projects.entity.BranchDeliveryNotice;
import eu.wohlben.qits.projects.entity.DeskTriggerEvent;
import eu.wohlben.qits.projects.entity.ReleaseRequest;
import eu.wohlben.qits.projects.entity.ReleaseRequestApproval;
import eu.wohlben.qits.projects.entity.ReleaseRequestParticipant;
import io.quarkus.narayana.jta.QuarkusTransaction;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.jboss.logging.Logger;

/**
 * <b>A release request failed, and no active agent was told</b> (qits-1689).
 *
 * <p>Reads this service's own {@link ReleaseRequestStateChanged} at {@code REJECTED}, {@code
 * CONFLICTED} or {@code FAILED}. The desk is the overseer of what nobody else owns, so it is told
 * only when no active agent was: qits-1722 tells the agent owning each branch of a request when a
 * build fails it ({@code branch_delivery_notice}, which replaced qits-1672's request-keyed {@code
 * release_request_failure_notice}), and that agent can raise an {@code @desk} comment itself. So
 * the source reads the fold's notices — those of the fold's step ({@link #noticeStep}: {@code
 * FAILED} for a rejection or a failed release, {@code CONFLICTED} for a conflict), one per branch:
 *
 * <ul>
 *   <li><b>None:</b> no agent will be told (a maintenance bump or a request carrying no named
 *       branch, a failed release, a decline, a conflict whose heads are no followed branch). The
 *       desk is told now.
 *   <li><b>Still owed:</b> not decided yet. {@link #scan} decides on a later sweep, once every
 *       notice of the fold is settled.
 *   <li><b>All settled:</b> decided by liveness, now. A told notice ({@code DELIVERED}, {@code
 *       LAUNCHED}, {@code RESUMED}) counts only while its agent is still ACTIVE ({@link
 *       WorkspaceAgentDispatch#agentsFor} on the told notices' work items, the reading {@code
 *       RunningItems} makes, matched on the notice's agent id): that agent owns it, and nothing is
 *       said here. With none ACTIVE — its agent has since gone OBSOLETE or REMOVED, none was told
 *       ({@code NO_AGENT}: no ACTIVE agent owns the branch; {@code GAVE_UP}; qits-1672's {@code
 *       NOT_ACTIVE}), or the read failed or has no workspaces context to ask — the desk is told.
 * </ul>
 *
 * <p><b>A conflict and a missing source are read by fold attempt, not by sha</b> (qits-1725). For
 * CONFLICTED, and for REJECTED by the fold ({@code rejectingGate} {@link FoldFailure#KIND}), the
 * notices are those of the request's <i>current</i> attempt — the {@code fold_attempt} of its
 * newest {@code branch_delivery} row at that step — read by their keys' {@link
 * BranchDeliveryNotices#attemptPrefix}: qits-1725 tells a conflict's heads and a missing branch's
 * owner directly. A failed attempt lands no fold, so the merged sha is the last fold that did: read
 * by sha, a build's notice there silenced a later conflict, and a second conflict read as the
 * first. The line's why is {@code no agent owns <branch>} — the heads, or the missing branch, whose
 * notices found no owner, comma-joined ({@link #noOwnerPhrase}); its synthetic id is {@link
 * #foldKey} of the attempt.
 *
 * <p>Liveness rather than the notices' outcomes, because a fold can be rejected twice without moving
 * sha (qits-1694): {@code reconsider} and {@code reopenAutomationRejection} reopen it at the same
 * {@code mergedSha}, the next red gate rejects it again, and no new notice is owed for a fold
 * already noted (the ledger holds the step, and the notice key is once per fold and branch). The second rejection is therefore read against the first's settled notices,
 * and an agent told of the first that has gone since reaches nobody unless the desk is told.
 *
 * <p>The notices are written in the transaction that rejects the fold, and the event is published
 * after it commits, so the event never arrives before them.
 *
 * <p><b>Once per rejection.</b> A line decided from notices carries a synthetic event id, a
 * name-based UUID of (request, fold) ({@link #foldKey}), while that key is free: the fold's first
 * rejection, so the event path and the sweep can never both admit it. Once a window holds it, a
 * line from the event path carries the bus event's id — a re-rejection at the same fold, which is
 * its own line by the no-notice rule. No timestamps are compared. The source answers nothing for an
 * event id some window already holds, so a replay of a frame that admitted under its own id adds
 * nothing; the one frame the store cannot tell from a re-rejection is the fold's first, redelivered
 * after its line was admitted under the fold key (by the sweep, or by an admit that committed under
 * a claim that then rolled back), and that costs one redundant line rather than a silent failure.
 * {@link #scan} still reports only folds none of whose notices told an agent, under {@link #foldKey}.
 *
 * <p><b>Raised again while it stays failed</b> (qits-3096). A failure the desk was told of is told
 * again by {@link #scan} every {@code qits.projects.desk-triggers.reraise.every} ({@link
 * DeskTriggerRaises}) while the request still stands failed on the same fold — no new push: the
 * newest first line of the request that still {@link #holds}, admitted since the request was last
 * armed (and, for a state read by attempt, since its current attempt was recorded), is the anchor;
 * the repeat restates its label with {@code ; still <state> for 4h 0m}, measured from the anchor's
 * {@code admitted_at}. Only lines already admitted are repeated, so a failure an ACTIVE told agent
 * owns, never told to the desk, stays untold. Nothing is repeated past {@link #NOTICE_HORIZON}.
 * A repeat's id is {@link #foldKey} of the current fold and the anchor's id, keyed by the raise
 * ordinal: a re-rejection at the same fold is its own line, so its repeats are its own too.
 *
 * <p>The label is {@code <state>: <detail>; <why no agent>}. The principal is the person or desk
 * whose decline rejected the fold, so the desk's own decline is dropped; a build, an automation or a
 * conflict has none. The cause is that principal, else {@code fold <sha8>}.
 *
 * <p><b>Still holds</b> (qits-2501, {@link #holds}) while the request is in the state the label
 * opens with and has not moved past the line: for a state read by sha, its {@code merged_sha} is
 * still the cause's fold; for one read by attempt ({@link #byAttempt}), the line is not keyed to an
 * attempt other than the current one ({@link #foldKey}). A newer line of the same request in a
 * window supersedes the older ones, and a live approval-needed line of it supersedes them all.
 */
@ApplicationScoped
public class RequestFailedSource implements DeskTriggerSource {

  /** Storage — see {@link DeskTriggerSource#id()}. */
  static final String ID = "request-failed";

  /** The states this source reports. */
  static final Set<String> FAILED_STATES = Set.of("REJECTED", "CONFLICTED", "FAILED");

  /** The notices' outcomes that mean an agent was told. */
  static final Set<String> TOLD = BranchDeliveryNotices.TOLD;

  private static final Logger LOG = Logger.getLogger(RequestFailedSource.class);

  @Inject Instance<WorkspaceAgentDispatch> dispatch;

  /**
   * How old a notice the sweep still looks at: the delivery gives up on older ones anyway. Also
   * how long a failure the desk was told of is raised again (qits-3096).
   */
  static final Duration NOTICE_HORIZON = Duration.ofDays(2);

  /** How often a failure that stays is raised again (qits-3096). */
  @ConfigProperty(name = DeskTriggerRaises.EVERY, defaultValue = "PT2H")
  Duration every = DeskTriggerRaises.DEFAULT_EVERY;

  /** A detail is cut here, so a long log line stays one line. */
  static final int DETAIL_MAX = 300;

  @Override
  public String id() {
    return ID;
  }

  @Override
  public int order() {
    return 40;
  }

  @Override
  public Set<String> signatures() {
    return Set.of(ReleaseRequestStateChanged.class.getSimpleName());
  }

  @Override
  public List<DeskTrigger> qualify(EventFrame frame) {
    ReleaseRequestStateChanged changed =
        DeskTriggerFrames.decode(frame, ReleaseRequestStateChanged.class);
    if (!FAILED_STATES.contains(changed.state())
        || changed.state().equals(changed.previousState())
        || changed.projectId() == null
        || changed.releaseRequestQualifiedId() == null
        || changed.releaseRequestId() == null) {
      return List.of();
    }
    UUID eventId = DeskTriggerFrames.eventIdOf(frame);
    if (admitted(eventId)) {
      return List.of();
    }
    ReleaseRequest row = ReleaseRequest.findById(changed.releaseRequestId());
    String sha = changed.mergedSha() != null ? changed.mergedSha() : row == null ? null : row.mergedSha;
    boolean byAttempt = byAttempt(changed.state(), row);
    String attempt =
        byAttempt ? currentAttempt(changed.releaseRequestId(), noticeStep(changed.state())) : null;
    List<BranchDeliveryNotice> notices =
        byAttempt
            ? noticesOfAttempt(changed.releaseRequestId(), noticeStep(changed.state()), attempt)
            : noticesOf(changed.releaseRequestId(), sha, noticeStep(changed.state()));
    Instant occurredAt = changed.changedAt() == null ? frame.occurredAt() : changed.changedAt();
    String detail = changed.detail();
    if (isBlank(detail) && row != null) {
      detail = "CONFLICTED".equals(changed.state()) ? row.conflictDetail : row.detail;
    }
    String why;
    if (notices.isEmpty()) {
      why = byAttempt ? noOwnerPhrase(attempt, notices) : noAgentPhrase(row);
    } else {
      if (notices.stream().anyMatch(n -> n.outcome == null)) {
        return List.of();
      }
      List<BranchDeliveryNotice> told =
          notices.stream().filter(n -> TOLD.contains(n.outcome)).toList();
      if (told.isEmpty()) {
        why = byAttempt ? noOwnerPhrase(attempt, notices) : notToldPhrase(notices);
      } else {
        Liveness liveness = livenessOf(told);
        if (liveness == Liveness.ACTIVE) {
          return List.of();
        }
        why = liveness.why;
      }
      UUID fold = foldKey(changed.releaseRequestId(), byAttempt ? attempt : sha);
      if (!admitted(fold)) {
        eventId = fold;
      }
    }
    String principal = declinedBy(row, changed.state(), sha);
    return List.of(
        new DeskTrigger(
            changed.projectId(),
            changed.releaseRequestQualifiedId(),
            changed.releaseRequestId(),
            principal != null ? principal : "fold " + sha8(sha),
            label(changed.state(), detail, why),
            eventId,
            occurredAt,
            null,
            principal));
  }

  /**
   * The folds whose notices have all settled since the event, with none told: the case {@link
   * #qualify} left open. A request that has since left its failed state, or moved to another fold,
   * is not reported. Then the failures already told that still stand, raised again (qits-3096).
   */
  @Override
  public List<DeskTrigger> scan(Instant now) {
    Map<List<String>, List<BranchDeliveryNotice>> byFold = new LinkedHashMap<>();
    Map<List<String>, List<BranchDeliveryNotice>> byAttempt = new LinkedHashMap<>();
    for (BranchDeliveryNotice notice :
        BranchDeliveryNotice.<BranchDeliveryNotice>list(
            "createdAt > ?1 and step in ?2 order by createdAt",
            now.minus(NOTICE_HORIZON),
            List.of("FAILED", "CONFLICTED"))) {
      String attempt = BranchDeliveryNotices.attemptOf(notice.noticeKey, notice.requestId);
      if (attempt != null) {
        byAttempt
            .computeIfAbsent(
                List.of(notice.requestId, attempt, notice.step), k -> new ArrayList<>())
            .add(notice);
      } else if (notice.foldSha != null && "FAILED".equals(notice.step)) {
        byFold
            .computeIfAbsent(
                List.of(notice.requestId, notice.foldSha, notice.step), k -> new ArrayList<>())
            .add(notice);
      }
    }
    List<DeskTrigger> triggers = new ArrayList<>();
    scanByFold(byFold, now, triggers);
    scanByAttempt(byAttempt, now, triggers);
    scanRepeats(now, triggers);
    return triggers;
  }

  /**
   * The failures the desk was told of within {@link #NOTICE_HORIZON} whose request still stands
   * failed on the same fold, each at its current raise when no window holds that yet (qits-3096).
   */
  private void scanRepeats(Instant now, List<DeskTrigger> triggers) {
    // The requests told within the horizon; each with every line of it, so a repeat whose first
    // line is older than the horizon is still known for a repeat and never anchors one.
    List<String> told =
        DeskTriggerEvent.<DeskTriggerEvent>list(
                "source = ?1 and itemId is not null and admittedAt > ?2",
                ID,
                now.minus(NOTICE_HORIZON))
            .stream()
            .map(event -> event.itemId)
            .distinct()
            .toList();
    for (String requestId : told) {
      List<DeskTriggerEventRow> lines =
          DeskTriggerEvent.<DeskTriggerEvent>list(
                  "source = ?1 and itemId = ?2 order by admittedAt", ID, requestId)
              .stream()
              .map(DeskTriggerEventRow::of)
              .toList();
      ReleaseRequest row = ReleaseRequest.findById(requestId);
      if (row == null
          || row.projectId == null
          || row.state == null
          || !FAILED_STATES.contains(row.state.name())) {
        continue;
      }
      String state = row.state.name();
      boolean attempted = byAttempt(state, row);
      String fold = attempted ? currentAttempt(row.id, noticeStep(state)) : row.mergedSha;
      if (fold == null) {
        continue;
      }
      UUID foldKey = foldKey(row.id, fold);
      DeskTriggerEventRow anchor = anchorOf(row, foldKey, attempted, lines, now);
      if (anchor == null || !anchor.admittedAt().plus(NOTICE_HORIZON).isAfter(now)) {
        continue;
      }
      long raise = DeskTriggerRaises.ordinal(anchor.admittedAt(), now, every);
      if (raise < 1) {
        continue;
      }
      UUID key = DeskTriggerRaises.key(repeatKey(foldKey, anchor.eventId()), raise);
      if (admitted(key)) {
        continue;
      }
      triggers.add(
          new DeskTrigger(
              row.projectId,
              anchor.itemRef(),
              row.id,
              anchor.cause(),
              anchor.label()
                  + "; still "
                  + state
                  + " for "
                  + RequestStalledSource.human(Duration.between(anchor.admittedAt(), now)),
              key,
              now,
              null,
              null));
    }
  }

  /**
   * The line a repeat restates: the newest of {@code lines} (oldest first) that is no repeat
   * itself, was admitted since the request was last armed (and, read by attempt, since its current
   * attempt was recorded), and still holds; null when none does.
   */
  private DeskTriggerEventRow anchorOf(
      ReleaseRequest row,
      UUID foldKey,
      boolean attempted,
      List<DeskTriggerEventRow> lines,
      Instant now) {
    Set<UUID> repeats = new HashSet<>();
    for (DeskTriggerEventRow line : lines) {
      UUID base = repeatKey(foldKey, line.eventId());
      repeats.addAll(
          DeskTriggerRaises.keys(base, DeskTriggerRaises.ordinal(line.admittedAt(), now, every)));
      repeats.remove(base);
    }
    Instant since = row.armedAt;
    if (attempted) {
      BranchDelivery newest =
          BranchDelivery.<BranchDelivery>find(
                  "requestId = ?1 and step = ?2 and foldAttempt is not null"
                      + " order by changedAt desc",
                  row.id,
                  noticeStep(row.state.name()))
              .firstResult();
      if (newest != null
          && newest.changedAt != null
          && (since == null || newest.changedAt.isAfter(since))) {
        since = newest.changedAt;
      }
    }
    DeskTriggerEventRow anchor = null;
    for (DeskTriggerEventRow line : lines) {
      if (!repeats.contains(line.eventId())
          && (since == null || !line.admittedAt().isBefore(since))
          && holdsNow(line)) {
        anchor = line;
      }
    }
    return anchor;
  }

  /**
   * The base of a told failure's repeats (qits-3096): {@link #foldKey} of the fold or attempt the
   * request stands at, and the id of the line repeated.
   */
  static UUID repeatKey(UUID foldKey, UUID anchorEventId) {
    return UUID.nameUUIDFromBytes(
        (foldKey + "|" + anchorEventId).getBytes(StandardCharsets.UTF_8));
  }

  /** A build's or a release's failed fold, its notices keyed by the fold sha. */
  private void scanByFold(
      Map<List<String>, List<BranchDeliveryNotice>> byFold,
      Instant now,
      List<DeskTrigger> triggers) {
    for (Map.Entry<List<String>, List<BranchDeliveryNotice>> fold : byFold.entrySet()) {
      if (decide(fold.getValue()) != Decision.NOBODY_TOLD) {
        continue;
      }
      String requestId = fold.getKey().get(0);
      String sha = fold.getKey().get(1);
      UUID key = foldKey(requestId, sha);
      if (admitted(key)) {
        continue;
      }
      ReleaseRequest row = ReleaseRequest.findById(requestId);
      if (row == null
          || row.projectId == null
          || row.state == null
          || !FAILED_STATES.contains(row.state.name())
          || byAttempt(row.state.name(), row)
          || !fold.getKey().get(2).equals(noticeStep(row.state.name()))
          || !sha.equals(row.mergedSha)) {
        continue;
      }
      String principal = declinedBy(row, row.state.name(), sha);
      triggers.add(
          new DeskTrigger(
              row.projectId,
              row.qualifiedId,
              row.id,
              principal != null ? principal : "fold " + sha8(sha),
              label(
                  row.state.name(),
                  row.state == ReleaseRequest.State.CONFLICTED ? row.conflictDetail : row.detail,
                  notToldPhrase(fold.getValue())),
              key,
              row.updatedAt == null ? now : row.updatedAt,
              null,
              principal));
    }
  }

  /**
   * A conflict's or a missing source's notices (qits-1725), keyed by the fold attempt: reported
   * only while the request still stands at that attempt — CONFLICTED, or REJECTED by the fold, with
   * its ledger rows at the same attempt.
   */
  private void scanByAttempt(
      Map<List<String>, List<BranchDeliveryNotice>> byAttempt,
      Instant now,
      List<DeskTrigger> triggers) {
    for (Map.Entry<List<String>, List<BranchDeliveryNotice>> fold : byAttempt.entrySet()) {
      if (decide(fold.getValue()) != Decision.NOBODY_TOLD) {
        continue;
      }
      String requestId = fold.getKey().get(0);
      String attempt = fold.getKey().get(1);
      String step = fold.getKey().get(2);
      UUID key = foldKey(requestId, attempt);
      if (admitted(key)) {
        continue;
      }
      ReleaseRequest row = ReleaseRequest.findById(requestId);
      if (row == null
          || row.projectId == null
          || row.state == null
          || !byAttempt(row.state.name(), row)
          || !step.equals(noticeStep(row.state.name()))
          || !attempt.equals(currentAttempt(requestId, step))) {
        continue;
      }
      triggers.add(
          new DeskTrigger(
              row.projectId,
              row.qualifiedId,
              row.id,
              "fold " + sha8(row.mergedSha),
              label(
                  row.state.name(),
                  row.state == ReleaseRequest.State.CONFLICTED ? row.conflictDetail : row.detail,
                  noOwnerPhrase(attempt, fold.getValue())),
              key,
              row.updatedAt == null ? now : row.updatedAt,
              null,
              null));
    }
  }

  /** A newer failure line of the same request names it at what it says last. */
  @Override
  public boolean supersedesOlderLinesOfItsItem() {
    return true;
  }

  /** A request that waits on the desk's approval is told as that, not as failed. */
  @Override
  public Set<String> supersededBy() {
    return Set.of(ApprovalNeededSource.ID);
  }

  /**
   * The request still stands in the line's failed state, at the line's fold or attempt. A request
   * this service no longer has holds: there is nothing to read the answer from.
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
    if (row.state == null || !FAILED_STATES.contains(row.state.name())) {
      return false;
    }
    String state = stateOf(line.label());
    if (state != null && !state.equals(row.state.name())) {
      return false;
    }
    if (byAttempt(row.state.name(), row)) {
      // The merged sha does not move with a failed attempt: compare attempts. A line keyed to an
      // attempt of this request other than the current one is about an earlier fold attempt.
      String step = noticeStep(row.state.name());
      String current = currentAttempt(row.id, step);
      for (BranchDelivery delivery :
          BranchDelivery.<BranchDelivery>list(
              "requestId = ?1 and step = ?2 and foldAttempt is not null", row.id, step)) {
        if (!delivery.foldAttempt.equals(current)
            && foldKey(row.id, delivery.foldAttempt).equals(line.eventId())) {
          return false;
        }
      }
      return true;
    }
    String sha8 = ApprovalNeededSource.foldOf(line.cause());
    return sha8 == null || (row.mergedSha != null && row.mergedSha.startsWith(sha8));
  }

  /** The state {@link #label} opens with ({@code <STATE>: …} or {@code <STATE>; …}); else null. */
  static String stateOf(String label) {
    if (label == null) {
      return null;
    }
    int end = label.length();
    int colon = label.indexOf(':');
    int semicolon = label.indexOf(';');
    if (colon >= 0) {
      end = Math.min(end, colon);
    }
    if (semicolon >= 0) {
      end = Math.min(end, semicolon);
    }
    String state = label.substring(0, end).strip();
    return FAILED_STATES.contains(state) ? state : null;
  }

  @Override
  public String render(String projectSlug, List<DeskTriggerEventRow> events) {
    return "Release requests that failed, with no active agent told:\n"
        + events.stream().map(DeskTriggerEventRow::line).collect(Collectors.joining("\n"));
  }

  /**
   * The synthetic event id of a line decided from a fold's notices: {@code sha} is the fold's
   * merged sha, or for a conflict or a missing source its fold attempt (qits-1725), which a merged
   * sha that did not move cannot tell apart.
   */
  static UUID foldKey(String requestId, String sha) {
    return UUID.nameUUIDFromBytes(
        (ID + "|" + requestId + "|" + sha).getBytes(StandardCharsets.UTF_8));
  }

  private enum Decision {
    AGENT_TOLD,
    OWED,
    NOBODY_TOLD
  }

  private static Decision decide(List<BranchDeliveryNotice> notices) {
    if (notices.stream().anyMatch(n -> n.outcome != null && TOLD.contains(n.outcome))) {
      return Decision.AGENT_TOLD;
    }
    if (notices.stream().anyMatch(n -> n.outcome == null)) {
      return Decision.OWED;
    }
    return Decision.NOBODY_TOLD;
  }

  /** How the agents told of a fold stand now. */
  private enum Liveness {
    ACTIVE(null),
    NOT_ACTIVE("its agent is not active"),
    GONE("its agent is gone"),
    UNKNOWN("its agent could not be checked");

    final String why;

    Liveness(String why) {
      this.why = why;
    }
  }

  /**
   * Whether any told notice's agent is still ACTIVE: an agent on the notice's work item, and the
   * notice's own agent when it names one (a fresh agent on the item was not told). A read that
   * fails, or no workspaces context to ask, counts as not told.
   */
  private Liveness livenessOf(List<BranchDeliveryNotice> told) {
    List<String> workIds =
        told.stream().map(n -> n.workId).filter(id -> !isBlank(id)).distinct().toList();
    if (workIds.isEmpty()) {
      return Liveness.GONE;
    }
    if (dispatch.isUnsatisfied()) {
      return Liveness.UNKNOWN;
    }
    List<WorkspaceAgentDispatch.Agent> agents;
    try {
      agents = Objects.requireNonNullElse(dispatch.get().agentsFor(workIds), List.of());
    } catch (RuntimeException e) {
      LOG.debugf("Could not read the told agents of %s: %s", workIds, e.toString());
      return Liveness.UNKNOWN;
    }
    boolean listed = false;
    for (BranchDeliveryNotice notice : told) {
      for (WorkspaceAgentDispatch.Agent agent : agents) {
        boolean same =
            notice.workId != null
                && notice.workId.equals(agent.workId())
                && (isBlank(notice.agentId) || notice.agentId.equals(agent.agentId()));
        if (same && agent.active()) {
          return Liveness.ACTIVE;
        }
        listed |= same;
      }
    }
    return listed ? Liveness.NOT_ACTIVE : Liveness.GONE;
  }

  private static boolean admitted(UUID eventId) {
    return DeskTriggerEvent.count("source = ?1 and eventId = ?2", ID, eventId) > 0;
  }

  /**
   * The notices of one fold's step: every branch's, since a request's fold fails or conflicts for
   * all the branches it carries at once.
   */
  private static List<BranchDeliveryNotice> noticesOf(String requestId, String sha, String step) {
    if (sha == null) {
      return List.of();
    }
    return BranchDeliveryNotice.list(
        "requestId = ?1 and foldSha = ?2 and step = ?3", requestId, sha, step);
  }

  /**
   * Whether a request in {@code state} is told by fold attempt rather than by fold sha (qits-1725):
   * CONFLICTED, and REJECTED by the fold itself ({@link FoldFailure#KIND}, a missing source). Its
   * merged sha is the last fold that <i>landed</i>, so a build's notices at that sha are about an
   * earlier fold and must not count as telling anyone of this.
   */
  static boolean byAttempt(String state, ReleaseRequest row) {
    return "CONFLICTED".equals(state)
        || ("REJECTED".equals(state) && row != null && FoldFailure.KIND.equals(row.rejectingGate));
  }

  /**
   * The request's current fold attempt for {@code step}: the {@code fold_attempt} of its newest
   * ledger row at that step (the CONFLICTED rows, or the FAILED rows a missing source wrote; a
   * build's FAILED carries none). Null when the request carries no branch the ledger follows.
   */
  private static String currentAttempt(String requestId, String step) {
    BranchDelivery newest =
        BranchDelivery.<BranchDelivery>find(
                "requestId = ?1 and step = ?2 and foldAttempt is not null order by changedAt desc",
                requestId,
                step)
            .firstResult();
    return newest == null ? null : newest.foldAttempt;
  }

  /** The notices of one request's fold attempt at {@code step}, by their keys' prefix. */
  private static List<BranchDeliveryNotice> noticesOfAttempt(
      String requestId, String step, String attempt) {
    if (attempt == null) {
      return List.of();
    }
    String prefix = BranchDeliveryNotices.attemptPrefix(step, requestId, attempt);
    return BranchDeliveryNotice.<BranchDeliveryNotice>list(
            "requestId = ?1 and step = ?2", requestId, step)
        .stream()
        .filter(n -> n.noticeKey != null && n.noticeKey.startsWith(prefix))
        .toList();
  }

  /**
   * Why nobody was told of a conflict or a missing source (qits-1725): {@code no agent owns
   * <branch>}, naming the branches whose notice found no owner (the conflict's heads, or the
   * missing branch), comma-joined. With no notice at all, the missing branch the attempt names,
   * else {@code it}. Notices that found an owner but could not reach it keep {@link
   * #notToldPhrase}.
   */
  static String noOwnerPhrase(String attempt, List<BranchDeliveryNotice> notices) {
    List<String> branches =
        notices.stream()
            .filter(n -> "NO_AGENT".equals(n.outcome))
            .map(n -> n.branch)
            .distinct()
            .toList();
    if (!branches.isEmpty()) {
      return "no agent owns " + String.join(", ", branches);
    }
    if (!notices.isEmpty()) {
      return notToldPhrase(notices);
    }
    String missing = FoldAttempt.branchOf(FoldAttempt.missingRef(attempt));
    return "no agent owns " + (missing != null ? missing : "it");
  }

  /**
   * The notice step that tells an agent of a request in {@code state}: {@code CONFLICTED} for a
   * conflict (qits-1725), {@code FAILED} otherwise — never a {@code MOVED}, which names
   * the request a branch moved to and says nothing of its fold.
   */
  static String noticeStep(String state) {
    return "CONFLICTED".equals(state) ? "CONFLICTED" : "FAILED";
  }

  /**
   * Why no agent was told, when no notice was owed — for a state not decided by attempt ({@link
   * #noOwnerPhrase} speaks for those). An agent "filed" the request where one of its
   * participants is a workspace agent's token subject (qits-1673) — an authenticated principal, so
   * no agent can claim another's request, and one that joined counts as much as one that opened.
   */
  private static String noAgentPhrase(ReleaseRequest row) {
    boolean agentFiled =
        row != null
            && ReleaseRequestParticipant.<ReleaseRequestParticipant>list("requestId", row.id).stream()
                .anyMatch(
                    participant ->
                        participant.principal != null
                            && participant.principal.startsWith("tok-workspace-agent-"));
    if (agentFiled) {
      return "its agent is not told of this";
    }
    return "no agent owns it";
  }

  /** Why the agents the notices were owed to were not told. */
  private static String notToldPhrase(List<BranchDeliveryNotice> notices) {
    Set<String> outcomes =
        notices.stream().map(n -> n.outcome).collect(Collectors.toCollection(java.util.TreeSet::new));
    if (outcomes.contains("NOT_ACTIVE")) {
      return "its agent is not active";
    }
    if (outcomes.contains("NO_AGENT")) {
      return "its agent is gone";
    }
    return "its agent could not be told";
  }

  /** The actor of the decline that rejected this fold; null when no person or desk rejected it. */
  private static String declinedBy(ReleaseRequest row, String state, String sha) {
    if (!"REJECTED".equals(state)
        || row == null
        || sha == null
        || row.rejectingRunId != null
        || row.rejectingGate != null) {
      return null;
    }
    ReleaseRequestApproval decline =
        ReleaseRequestApproval.<ReleaseRequestApproval>find(
                "requestId = ?1 and mergedSha = ?2 and decision = ?3 order by decidedAt desc",
                row.id,
                sha,
                ReleaseRequestApproval.Decision.DECLINED)
            .firstResult();
    return decline == null ? null : decline.actor;
  }

  private static String label(String state, String detail, String why) {
    String text = isBlank(detail) ? state : state + ": " + cut(detail.strip());
    return text + "; " + why;
  }

  /** One line, at most {@link #DETAIL_MAX} characters. */
  static String cut(String detail) {
    String oneLine = detail.replaceAll("\\s+", " ");
    return oneLine.length() <= DETAIL_MAX ? oneLine : oneLine.substring(0, DETAIL_MAX - 1) + "…";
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
