package eu.wohlben.qits.projects.desktriggers;

import eu.wohlben.qits.entities.entity.WorkEntity;
import eu.wohlben.qits.eventstream.control.EventFrame;
import eu.wohlben.qits.projects.api.QualifiedEntityIds;
import eu.wohlben.qits.projects.control.WorkspaceAgentLookup;
import eu.wohlben.qits.projects.control.WorkspaceAgentLookup.ActiveAgent;
import eu.wohlben.qits.projects.control.WorkspaceAgentLookup.AgentWait;
import eu.wohlben.qits.projects.entity.DeskTriggerEvent;
import eu.wohlben.qits.projects.entity.Project;
import io.quarkus.narayana.jta.QuarkusTransaction;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;
import org.eclipse.microprofile.config.inject.ConfigProperty;

/**
 * <b>An agent has had no turn for two hours</b> (qits-1756). Nothing says "an agent went quiet", and
 * qits-workspaces' own nudge (qits-1460) leaves out an agent on an OPEN wait, so an agent on a wait
 * that can never fire would sit unseen. Like {@link RequestStalledSource}, this source reads no bus
 * event: {@link #scan} runs on every {@link DeskTriggerSweep} pass and reads the ACTIVE agents
 * through {@link WorkspaceAgentLookup#active()}.
 *
 * <p><b>Who counts.</b> An ACTIVE agent whose {@code activity} is not {@code BUSY} — {@code
 * WAITING}, {@code IDLE}, {@code ENDED} and none at all (yielded, or no daemon) count — and whose
 * {@code lastActivityAt} is at least {@link #THRESHOLD} ago. BUSY is left out however stale its
 * {@code lastActivityAt}: hooks fire only at turn boundaries, so a long turn's stamp ages while it
 * works, and {@code activity} is the only sign that a turn runs. An agent on an open wait counts,
 * and so does one on a blocked item. An agent with no {@code lastActivityAt} is never idle.
 *
 * <p><b>The item is this service's own row</b>: the agent's {@code workId} names a {@link
 * WorkEntity}, which gives the project, the qualified id, the title, the status and the block. An
 * agent whose item this service does not know is skipped. A list that cannot be read
 * (qits-workspaces away, the port absent) raises nothing on that pass.
 *
 * <p><b>Raised again while the stretch lasts</b> (qits-3096). A stretch starts at the agent's
 * {@code lastActivityAt}, which qits-workspaces stamps at every turn boundary and nothing else
 * moves. A line's event id is a name-based UUID of (agent, {@code lastActivityAt}) ({@link
 * #idleKey}), keyed again by its raise ordinal ({@link DeskTriggerRaises}: raise 0 at the
 * threshold, one more every {@code qits.projects.desk-triggers.reraise.every}), and a raise some
 * window already holds is not raised again; the row in {@code desk_trigger_event} is the mark, so
 * it survives a restart. The label's {@code idle 4h 1m} says how long. A later turn is a new {@code
 * lastActivityAt}, a new key, and a new line once it, too, has lasted the threshold.
 *
 * <p><b>An agent stuck coming up</b> (qits-3096): one whose {@code phase} is QUEUED, PROVISIONING
 * or STARTING has no turn at all, so it is never idle; once that phase has stood for {@link
 * #STUCK_THRESHOLD} from {@link #stuckSince} (clamped like a stretch) it is a line of this
 * source too, under its own heading, labelled {@code PROVISIONING for 54h 2m since <instant>;
 * <title>; <STATUS>}, keyed {@link #stuckKey} by (agent, phase, {@code phaseSince}, raise) and
 * raised again on the same cadence. A new phase or a new {@code phaseSince} ends it. Such an agent
 * is left out of the idle reading. {@link #stuckSince} is the later of {@code phaseSince} and
 * {@code lastActivityAt} (qits-3096): qits-workspaces reports PROVISIONING with {@code phaseSince}
 * pinned at placement whenever its daemon's control socket is momentarily unreachable, so an agent
 * that has reported activity since it was placed has come up and a phase reading taken during that
 * blip is not "stuck coming up". A daemon genuinely gone for hours is still reported, counted from
 * the agent's last activity rather than from its placement.
 *
 * <p><b>Measured from the desk's arrival</b>, {@link RequestStalledSource}'s rule: threshold and
 * {@link #MAX_AGE} count from the later of {@code lastActivityAt} and {@code
 * project.delivery_enabled_at}, so a desk turned on is not told of every agent that went quiet
 * while it was off. The clamp never enters the key; the label's duration is the agent's real idle
 * time. Nothing causes idleness, so no principal.
 *
 * <p><b>Still holds</b> (qits-2501, {@link #resolved}) while {@link WorkspaceAgentLookup#active()}
 * still lists the agent ({@code item_id}) as ACTIVE, not BUSY, at the same {@code lastActivityAt}
 * the line's {@link #idleKey} was made from, at any raise up to the current one: a turn since, or
 * an agent gone, is over. A stuck line holds while the agent is at the same phase and {@code
 * phaseSince}. A list that cannot be read resolves nothing.
 */
@ApplicationScoped
public class AgentIdleSource implements DeskTriggerSource {

  /** Storage — see {@link DeskTriggerSource#id()}. */
  static final String ID = "agent-idle";

  /** How long an agent goes without a turn before the desk hears of it; not a setting (owner). */
  static final Duration THRESHOLD = Duration.ofHours(2);

  /** A stretch older than this from its clamp has been seen: {@code …stall.max-age}'s value. */
  static final Duration MAX_AGE = Duration.ofDays(7);

  /** How long an agent may stand coming up before the desk hears of it (qits-3096). */
  static final Duration STUCK_THRESHOLD = Duration.ofHours(1);

  /** The phases of an agent on its way to a running harness (qits-workspaces' {@code AgentDto}). */
  static final Set<String> COMING_UP = Set.of("QUEUED", "PROVISIONING", "STARTING");

  /** How often a stretch or a stuck phase that lasts is raised again (qits-3096). */
  @ConfigProperty(name = DeskTriggerRaises.EVERY, defaultValue = "PT2H")
  Duration every = DeskTriggerRaises.DEFAULT_EVERY;

  /** The activity of an agent whose turn runs. */
  static final String BUSY = "BUSY";

  /** {@code 2026-10-30T07:03Z}: an instant to the minute; {@link ShipMissingSource}'s cause too. */
  static final DateTimeFormatter MINUTES =
      DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm'Z'").withZone(ZoneOffset.UTC);

  /** The agent's item as this source reads it, out of the epics transaction. */
  private record Item(
      String id,
      String projectId,
      long number,
      String title,
      String status,
      boolean blocked,
      String blockedReason) {}

  @Inject Instance<WorkspaceAgentLookup> lookup;

  @Override
  public String id() {
    return ID;
  }

  @Override
  public int order() {
    return 55;
  }

  /** None: an idle agent is found by {@link #scan}. */
  @Override
  public Set<String> signatures() {
    return Set.of();
  }

  @Override
  public List<DeskTrigger> qualify(EventFrame frame) {
    return List.of();
  }

  @Override
  public List<DeskTrigger> scan(Instant now) {
    if (!lookup.isResolvable()) {
      return List.of();
    }
    Optional<List<ActiveAgent>> listed = lookup.get().active();
    if (listed.isEmpty()) {
      return List.of();
    }
    List<ActiveAgent> quiet =
        listed.get().stream()
            .filter(agent -> agent.workId() != null && agent.lastActivityAt() != null)
            .filter(agent -> !comingUp(agent))
            .filter(agent -> !BUSY.equals(agent.activity()))
            .filter(agent -> !agent.lastActivityAt().plus(THRESHOLD).isAfter(now))
            .toList();
    List<ActiveAgent> stuck =
        listed.get().stream()
            .filter(agent -> agent.workId() != null && comingUp(agent))
            .filter(agent -> stuckSince(agent) != null)
            .filter(agent -> !stuckSince(agent).plus(STUCK_THRESHOLD).isAfter(now))
            .toList();
    if (quiet.isEmpty() && stuck.isEmpty()) {
      return List.of();
    }
    Map<String, Item> items =
        items(
            java.util.stream.Stream.concat(quiet.stream(), stuck.stream())
                .map(ActiveAgent::workId)
                .distinct()
                .toList());
    Map<String, Optional<Project>> projects = new HashMap<>();
    List<DeskTrigger> triggers = new ArrayList<>();
    for (ActiveAgent agent : stuck) {
      Item item = items.get(agent.workId());
      Project project = item == null ? null : projectOf(projects, item);
      if (project != null) {
        DeskTrigger trigger = stuck(agent, item, project, now);
        if (trigger != null) {
          triggers.add(trigger);
        }
      }
    }
    for (ActiveAgent agent : quiet) {
      Item item = items.get(agent.workId());
      if (item == null || item.projectId() == null) {
        continue;
      }
      Project project = projectOf(projects, item);
      if (project == null) {
        continue;
      }
      DeskTrigger trigger = idle(agent, item, project, now);
      if (trigger != null) {
        triggers.add(trigger);
      }
    }
    return triggers;
  }

  /** The item's project, read once per pass; null when it names none this service knows. */
  private static Project projectOf(Map<String, Optional<Project>> projects, Item item) {
    if (item.projectId() == null) {
      return null;
    }
    return projects
        .computeIfAbsent(
            item.projectId(), id -> Optional.ofNullable(Project.<Project>findById(id)))
        .orElse(null);
  }

  /** Whether the agent is on its way to a running harness: QUEUED, PROVISIONING or STARTING. */
  static boolean comingUp(ActiveAgent agent) {
    return agent.phase() != null && COMING_UP.contains(agent.phase());
  }

  /** One read of the active agents for the window's lines; a failed read resolves nothing. */
  @Override
  public Set<DeskTriggerEventRow> resolved(
      String projectId, List<DeskTriggerEventRow> lines, Instant now) {
    Map<String, ActiveAgent> active = activeById(lookup);
    if (active == null) {
      return Set.of();
    }
    Set<DeskTriggerEventRow> resolved = new HashSet<>();
    for (DeskTriggerEventRow line : lines) {
      ActiveAgent agent = line.itemId() == null ? null : active.get(line.itemId());
      if (agent == null
          || !(stuck(line) ? stuckHolds(agent, line, now) : idleHolds(agent, line, now))) {
        resolved.add(line);
      }
    }
    return resolved;
  }

  /** The agent is still idle in the stretch the line's key was made from, at any raise so far. */
  private boolean idleHolds(ActiveAgent agent, DeskTriggerEventRow line, Instant now) {
    if (BUSY.equals(agent.activity()) || agent.lastActivityAt() == null) {
      return false;
    }
    // The unclamped stretch is the earliest the clamp can make it: its ordinal is never short.
    return DeskTriggerRaises.keys(
            idleKey(agent.agentId(), agent.lastActivityAt()),
            DeskTriggerRaises.ordinal(agent.lastActivityAt().plus(THRESHOLD), now, every))
        .contains(line.eventId());
  }

  /** The agent still stands in the phase, since the instant, the line's key was made from. */
  private boolean stuckHolds(ActiveAgent agent, DeskTriggerEventRow line, Instant now) {
    if (!comingUp(agent) || stuckSince(agent) == null) {
      return false;
    }
    long upTo =
        Math.max(
            0, DeskTriggerRaises.ordinal(stuckSince(agent).plus(STUCK_THRESHOLD), now, every));
    for (long n = 0; n <= upTo; n++) {
      if (stuckKey(agent.agentId(), agent.phase(), stuckSince(agent), n).equals(line.eventId())) {
        return true;
      }
    }
    return false;
  }

  /** Whether {@code line} is about an agent stuck coming up rather than an idle one. */
  static boolean stuck(DeskTriggerEventRow line) {
    String label = line.label();
    return label != null && COMING_UP.stream().anyMatch(phase -> label.startsWith(phase + " for "));
  }

  /**
   * The ACTIVE agents by id, or null when they cannot be read: the port absent, an empty answer
   * (qits-workspaces away) or a throw. Shared with {@link WaitBrokenSource}.
   */
  static Map<String, ActiveAgent> activeById(Instance<WorkspaceAgentLookup> lookup) {
    if (lookup == null || !lookup.isResolvable()) {
      return null;
    }
    Optional<List<ActiveAgent>> listed;
    try {
      listed = lookup.get().active();
    } catch (RuntimeException e) {
      return null;
    }
    if (listed == null || listed.isEmpty()) {
      return null;
    }
    Map<String, ActiveAgent> byId = new HashMap<>();
    for (ActiveAgent agent : listed.get()) {
      if (agent.agentId() != null) {
        byId.put(agent.agentId(), agent);
      }
    }
    return byId;
  }

  /** Idle agents under their heading, then agents stuck coming up under theirs (qits-3096). */
  @Override
  public String render(String projectSlug, List<DeskTriggerEventRow> events) {
    List<String> sections = new ArrayList<>();
    List<DeskTriggerEventRow> idle = events.stream().filter(e -> !stuck(e)).toList();
    List<DeskTriggerEventRow> stuck = events.stream().filter(AgentIdleSource::stuck).toList();
    if (!idle.isEmpty()) {
      sections.add(
          "Agents idle for 2h or more:\n"
              + idle.stream().map(DeskTriggerEventRow::line).collect(Collectors.joining("\n")));
    }
    if (!stuck.isEmpty()) {
      sections.add(
          "Agents stuck coming up:\n"
              + stuck.stream().map(DeskTriggerEventRow::line).collect(Collectors.joining("\n")));
    }
    return String.join("\n\n", sections);
  }

  /** The synthetic event id of one idle stretch: the agent and the turn boundary it started at. */
  static UUID idleKey(String agentId, Instant lastActivityAt) {
    return UUID.nameUUIDFromBytes(
        (ID + "|" + agentId + "|" + lastActivityAt.truncatedTo(ChronoUnit.MICROS))
            .getBytes(StandardCharsets.UTF_8));
  }

  /**
   * The synthetic event id of raise {@code raise} of an agent stuck coming up (qits-3096): the
   * agent, the phase and the instant it entered it.
   */
  static UUID stuckKey(String agentId, String phase, Instant phaseSince, long raise) {
    return UUID.nameUUIDFromBytes(
        (ID
                + "|"
                + agentId
                + "|"
                + phase
                + "|"
                + phaseSince.truncatedTo(ChronoUnit.MICROS)
                + "|"
                + raise)
            .getBytes(StandardCharsets.UTF_8));
  }

  private DeskTrigger idle(ActiveAgent agent, Item item, Project project, Instant now) {
    Instant since = later(agent.lastActivityAt(), project.deliveryEnabledAt);
    if (since.plus(THRESHOLD).isAfter(now) || !since.plus(MAX_AGE).isAfter(now)) {
      return null;
    }
    UUID key =
        DeskTriggerRaises.key(
            idleKey(agent.agentId(), agent.lastActivityAt()),
            DeskTriggerRaises.ordinal(since.plus(THRESHOLD), now, every));
    if (DeskTriggerEvent.count("source = ?1 and eventId = ?2", ID, key) > 0) {
      return null;
    }
    return trigger(agent, item, project, label(agent, item, now), key, now);
  }

  /** An agent stuck coming up, at its current raise; null before it is due, or once told. */
  private DeskTrigger stuck(ActiveAgent agent, Item item, Project project, Instant now) {
    Instant stuckSince = stuckSince(agent);
    Instant since = later(stuckSince, project.deliveryEnabledAt);
    if (since.plus(STUCK_THRESHOLD).isAfter(now) || !since.plus(MAX_AGE).isAfter(now)) {
      return null;
    }
    UUID key =
        stuckKey(
            agent.agentId(),
            agent.phase(),
            stuckSince,
            DeskTriggerRaises.ordinal(since.plus(STUCK_THRESHOLD), now, every));
    if (DeskTriggerEvent.count("source = ?1 and eventId = ?2", ID, key) > 0) {
      return null;
    }
    StringBuilder label =
        new StringBuilder()
            .append(agent.phase())
            .append(" for ")
            .append(RequestStalledSource.human(Duration.between(stuckSince, now)))
            .append(" since ")
            .append(MINUTES.format(stuckSince));
    if (item.title() != null && !item.title().isBlank()) {
      label.append("; ").append(item.title().strip());
    }
    label.append("; ").append(item.status());
    return trigger(agent, item, project, label.toString(), key, now);
  }

  private static DeskTrigger trigger(
      ActiveAgent agent, Item item, Project project, String label, UUID key, Instant now) {
    String itemRef =
        project.slug == null || item.number() < 1
            ? item.id()
            : QualifiedEntityIds.render(project.slug, item.number());
    return new DeskTrigger(
        project.id,
        itemRef,
        agent.agentId(),
        "agent " + agent.agentId().substring(0, Math.min(8, agent.agentId().length())),
        label,
        key,
        now,
        null,
        null);
  }

  /**
   * {@code <title>; <STATUS>; idle 2h 19m since 2026-10-30T07:03Z; waits on: <label> (<subject
   * state or state>, expires <instant | never>)[; …] | no open wait[; blocked: <reason>]}.
   */
  private static String label(ActiveAgent agent, Item item, Instant now) {
    StringBuilder label = new StringBuilder();
    if (item.title() != null && !item.title().isBlank()) {
      label.append(item.title().strip()).append("; ");
    }
    label
        .append(item.status())
        .append("; idle ")
        .append(RequestStalledSource.human(Duration.between(agent.lastActivityAt(), now)))
        .append(" since ")
        .append(MINUTES.format(agent.lastActivityAt()))
        .append("; ");
    List<String> open =
        agent.waits().stream().filter(AgentWait::open).map(AgentIdleSource::wait).toList();
    label.append(open.isEmpty() ? "no open wait" : "waits on: " + String.join("; ", open));
    if (item.blocked()) {
      label
          .append("; ")
          .append(
              item.blockedReason() == null || item.blockedReason().isBlank()
                  ? "blocked"
                  : "blocked: " + RequestFailedSource.cut(item.blockedReason().strip()));
    }
    return label.toString();
  }

  /** {@code <label> (<subject state, else state>, expires <instant to the minute | never>)}. */
  private static String wait(AgentWait wait) {
    String state =
        wait.subjectState() == null || wait.subjectState().isBlank()
            ? wait.state()
            : wait.subjectState();
    return RequestFailedSource.cut(wait.label().strip())
        + " ("
        + state
        + ", expires "
        + (wait.expiresAt() == null ? "never" : MINUTES.format(wait.expiresAt()))
        + ")";
  }

  /**
   * The items of {@code workIds} this service knows, by id. Work items live in the epics
   * datasource: read in a transaction of their own, never in the sweep's projects one (one non-XA
   * resource per transaction).
   */
  private static Map<String, Item> items(List<String> workIds) {
    return QuarkusTransaction.requiringNew()
        .call(
            () ->
                WorkEntity.<WorkEntity>list("id in ?1", workIds).stream()
                    .map(
                        row ->
                            new Item(
                                row.id,
                                row.projectId,
                                row.number,
                                row.title,
                                row.status,
                                row.blocked,
                                row.blockedReason))
                    .collect(Collectors.toMap(Item::id, Function.identity())));
  }

  /** The later of a stretch's start and the clamp; the start when the clamp is null. */
  private static Instant later(Instant start, Instant clamp) {
    return clamp != null && clamp.isAfter(start) ? clamp : start;
  }

  /**
   * The instant a "stuck coming up" stretch is measured from (qits-3096): the later of {@code
   * phaseSince} and {@code lastActivityAt}, {@code lastActivityAt} null meaning {@code phaseSince}
   * alone, and {@code phaseSince} null meaning no stretch at all. qits-workspaces reports
   * PROVISIONING with {@code phaseSince} pinned at placement whenever its daemon's control socket
   * is momentarily unreachable, so an agent that has reported activity since placement has come up
   * and must not read "stuck" off a stale {@code phaseSince}.
   */
  static Instant stuckSince(ActiveAgent agent) {
    if (agent.phaseSince() == null) {
      return null;
    }
    return later(agent.phaseSince(), agent.lastActivityAt());
  }
}
