package eu.wohlben.qits.projects.desktriggers;

import eu.wohlben.qits.eventstream.control.EventFrame;
import eu.wohlben.qits.projects.entity.Project;
import eu.wohlben.qits.projects.targethost.SystemLeases;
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
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Collectors;
import org.jboss.logging.Logger;

/**
 * <b>A target came online or went offline</b> (qits-3249), so the desk hears that a node — and the
 * workspace slots on it — appeared or vanished, with what it can run and whether its harness is
 * signed in.
 *
 * <p><b>A scan, not an event.</b> qits-system's {@code TargetConnectionChanged} names neither slots
 * nor login, and flaps: a runner upgrade or handover publishes several off/on pairs within a
 * second. So this source reads {@code GET /system/api/targets} ({@link SystemLeases#targets}) once
 * per sweep pass and keeps, in memory, each target's last <em>confirmed</em> connection. A target
 * whose state differs from it on two consecutive passes has flipped; anything shorter is never
 * seen. The first pass after a restart only seeds, so a restart raises nothing; a listing that
 * cannot be read forgets the half-seen flips and keeps the confirmed states.
 *
 * <p><b>One line per flip and delivery-enabled project</b>: targets are estate-wide, so every such
 * project's desk is told. The line reads {@code - workstation online since 20:24Z: ws 0/1, claude
 * PRESENT} or {@code - workstation offline since 20:24Z: ws 1/1, claude PRESENT}: {@code item_ref}
 * the target's name (its id when it has none), {@code item_id} its id, the label the rest. Online
 * is since {@code connectedSince}, offline since {@code lastSeenAt}; a time more than a day before
 * the pass carries its date. {@code ws} is the WORKSPACE leases the target holds over its
 * WORKSPACE maximum, else its total slots; the login is {@code login.claude}, {@code UNKNOWN} when
 * unset. The event id derives from the project, target, state and that instant, so a replay adds
 * nothing. Nothing the desk does causes it: no principal.
 *
 * <p><b>Only the latest holds.</b> A newer line about the same target supersedes the older ones in
 * a window, and a line whose state the target's confirmed connection no longer matches resolves
 * ({@link #resolved}); with nothing confirmed (a restart) it holds.
 *
 * <p><b>An upgrading runner is online</b> (qits-3630). While a runner drains toward its successor
 * at the pin, qits-system reports {@code connectionState} {@code UPGRADING} and {@code connected}
 * false (it takes no new leases). This source reads {@link SystemLeases.Target#reachable}, so an
 * upgrade is no offline/online pair; a line about a target that is upgrading says {@code online
 * (upgrading from X to Y)}. A qits-system that does not report the state is read off {@code
 * connected}, as before.
 *
 * <p>{@link CapacityOpenedSource} reads {@link #onlineSince} for its scan's key, so a target that
 * comes (back) online able to grant a workspace lease announces the slot again.
 */
@ApplicationScoped
public class TargetConnectivitySource implements DeskTriggerSource {

  private static final Logger LOG = Logger.getLogger(TargetConnectivitySource.class);

  /** Storage — see {@link DeskTriggerSource#id()}. */
  static final String ID = "target-connectivity";

  static final String ONLINE = "online";

  static final String OFFLINE = "offline";

  private static final DateTimeFormatter TIME =
      DateTimeFormatter.ofPattern("HH:mm'Z'").withZone(ZoneOffset.UTC);

  private static final DateTimeFormatter DATE_TIME =
      DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm'Z'").withZone(ZoneOffset.UTC);

  @Inject Instance<SystemLeases> system;

  /** Each target's last confirmed connection, by target id. */
  private final Map<UUID, Boolean> confirmed = new ConcurrentHashMap<>();

  /** The state a target was seen in on the last pass, where it differs from {@link #confirmed}. */
  private final Map<UUID, Boolean> pending = new ConcurrentHashMap<>();

  /** The connected targets' {@code connectedSince}, by name, as the last readable pass saw them. */
  private volatile Map<String, Instant> online = Map.of();

  @Override
  public String id() {
    return ID;
  }

  /** After the idle agents (55), just before a slot opening (60): the node it opened on. */
  @Override
  public int order() {
    return 58;
  }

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
    if (system.isUnsatisfied()) {
      return List.of();
    }
    List<SystemLeases.Target> targets;
    try {
      targets = system.get().targets();
    } catch (RuntimeException e) {
      LOG.warnf("The targets could not be listed (%s); looked at again next pass", e.toString());
      pending.clear();
      return List.of();
    }
    return observe(targets, now);
  }

  /** One pass over a readable listing: the flips it confirms, as lines for each project. */
  List<DeskTrigger> observe(List<SystemLeases.Target> targets, Instant now) {
    Map<String, Instant> nowOnline = new HashMap<>();
    Set<UUID> seen = new HashSet<>();
    List<SystemLeases.Target> flipped = new ArrayList<>();
    for (SystemLeases.Target target : targets) {
      if (target.id() == null) {
        continue;
      }
      seen.add(target.id());
      if (target.connected() && target.name() != null) {
        nowOnline.put(target.name(), target.connectedSince());
      }
      boolean reachable = target.reachable();
      Boolean before = confirmed.putIfAbsent(target.id(), reachable);
      if (before == null || before == reachable) {
        pending.remove(target.id());
      } else if (Boolean.valueOf(reachable).equals(pending.get(target.id()))) {
        confirmed.put(target.id(), reachable);
        pending.remove(target.id());
        flipped.add(target);
      } else {
        pending.put(target.id(), reachable);
      }
    }
    confirmed.keySet().retainAll(seen);
    pending.keySet().retainAll(seen);
    online = Map.copyOf(nowOnline);
    if (flipped.isEmpty()) {
      return List.of();
    }
    List<Project> projects = Project.<Project>list("deliveryEnabled = true");
    List<DeskTrigger> triggers = new ArrayList<>();
    for (SystemLeases.Target target : flipped) {
      Instant since = since(target);
      String label = label(target, now);
      String itemRef = target.name() == null ? target.id().toString() : target.name();
      for (Project project : projects) {
        triggers.add(
            new DeskTrigger(
                project.id,
                itemRef,
                target.id().toString(),
                "target " + target.id().toString().substring(0, 8),
                label,
                key(project.id, target.id(), target.reachable(), since),
                since == null ? now : since,
                null,
                null));
      }
    }
    return triggers;
  }

  /**
   * {@code online since 20:24Z: ws 0/1, claude PRESENT}; the {@code since} part left out when the
   * instant is unknown, and dated when it is more than a day before {@code now}. An upgrading
   * target reads {@code online (upgrading from X to Y) since …}.
   */
  static String label(SystemLeases.Target target, Instant now) {
    Instant since = since(target);
    String when =
        since == null
            ? ""
            : " since "
                + (since.isBefore(now.minus(Duration.ofDays(1)))
                    ? DATE_TIME.format(since)
                    : TIME.format(since));
    int capacity =
        target.workspaceMaximum() != null ? target.workspaceMaximum() : target.slotsTotal();
    return (target.reachable() ? ONLINE : OFFLINE)
        + upgrading(target)
        + when
        + ": ws "
        + target.workspaceUsed()
        + "/"
        + capacity
        + ", claude "
        + (target.claudeLogin() == null ? "UNKNOWN" : target.claudeLogin());
  }

  /** Online since {@code connectedSince}, offline since {@code lastSeenAt}. */
  private static Instant since(SystemLeases.Target target) {
    return target.reachable() ? target.connectedSince() : target.lastSeenAt();
  }

  /** {@code " (upgrading from X to Y)"} for an upgrading target, else empty. */
  private static String upgrading(SystemLeases.Target target) {
    if (!SystemLeases.Target.UPGRADING.equals(target.state())) {
      return "";
    }
    return " (upgrading from "
        + (target.upgradingFrom() == null ? "?" : target.upgradingFrom())
        + " to "
        + (target.upgradingTo() == null ? "?" : target.upgradingTo())
        + ")";
  }

  /** The line's event id: one per project, target, state and the instant it holds since. */
  static UUID key(String projectId, UUID targetId, boolean connected, Instant since) {
    return UUID.nameUUIDFromBytes(
        (ID
                + "|"
                + projectId
                + "|"
                + targetId
                + "|"
                + connected
                + "|"
                + (since == null ? "" : since.truncatedTo(ChronoUnit.SECONDS)))
            .getBytes(StandardCharsets.UTF_8));
  }

  /**
   * When the connected target {@code name} connected, as the last readable pass saw it; empty when
   * it was not connected then, or connected with no instant on record.
   */
  public Optional<Instant> onlineSince(String name) {
    return Optional.ofNullable(online.get(name));
  }

  @Override
  public boolean supersedesOlderLinesOfItsItem() {
    return true;
  }

  /** A line holds while its target's confirmed connection is what it reports, or is unknown. */
  @Override
  public boolean holds(DeskTriggerEventRow line, Instant now) {
    if (line.itemId() == null || line.label() == null) {
      return true;
    }
    UUID targetId;
    try {
      targetId = UUID.fromString(line.itemId());
    } catch (IllegalArgumentException notAUuid) {
      return true;
    }
    Boolean state = confirmed.get(targetId);
    return state == null || state == line.label().startsWith(ONLINE);
  }

  @Override
  public String render(String projectSlug, List<DeskTriggerEventRow> events) {
    return "Targets that came online or went offline:\n"
        + events.stream()
            .map(event -> "- " + event.itemRef() + " " + event.label())
            .collect(Collectors.joining("\n"));
  }
}
