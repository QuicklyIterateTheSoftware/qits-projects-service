package eu.wohlben.qits.projects.agenthost;

import eu.wohlben.qits.projects.api.ProjectChangeHint;
import eu.wohlben.qits.projects.api.ProjectChangePublisher;
import eu.wohlben.qits.projectsdaemon.protocol.Ack;
import eu.wohlben.qits.projectsdaemon.protocol.AgentActivity;
import eu.wohlben.qits.projectsdaemon.protocol.CommandChunk;
import eu.wohlben.qits.projectsdaemon.protocol.CommandExit;
import eu.wohlben.qits.projectsdaemon.protocol.DaemonLog;
import eu.wohlben.qits.projectsdaemon.protocol.DaemonMessage;
import eu.wohlben.qits.projectsdaemon.protocol.DaemonProtocol;
import eu.wohlben.qits.projectsdaemon.protocol.Describe;
import eu.wohlben.qits.projectsdaemon.protocol.Heartbeat;
import eu.wohlben.qits.projectsdaemon.protocol.Hello;
import eu.wohlben.qits.projectsdaemon.protocol.OpenStream;
import eu.wohlben.qits.projectsdaemon.protocol.ProjectChanged;
import eu.wohlben.qits.projectsdaemon.protocol.ProjectInfo;
import eu.wohlben.qits.projectsdaemon.protocol.ProvisionFailed;
import eu.wohlben.qits.projectsdaemon.protocol.Provisioned;
import eu.wohlben.qits.projectsdaemon.protocol.RunCommand;
import eu.wohlben.qits.projectsdaemon.protocol.SessionCredentials;
import eu.wohlben.qits.projectsdaemon.protocol.SessionReport;
import eu.wohlben.qits.projectsdaemon.protocol.Sessions;
import io.quarkus.websockets.next.WebSocketConnection;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;
import java.time.Instant;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Predicate;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.jboss.logging.Logger;

/**
 * The host's live-{@code qits-projects-daemon} directory: which projects have an open control
 * socket, keyed by {@code projectId}, plus the build stamp each one announced and when it was last
 * heard from. The in-JVM half of the control plane — {@link AgentControlSocket} owns the WebSocket
 * lifecycle and forwards frames here. Adapted from qits-workspaces' {@code
 * WorkspaceDaemonRegistry}, and much smaller than it.
 *
 * <h2>What was trimmed, and why each one has no caller here</h2>
 *
 * <p>The reference correlates {@code RunCommand}/{@code Describe} round-trips, drives bootstrap
 * chains and dev-server supervision, and rolls agent activity up per workspace. None of that
 * applies: the browser drives this daemon over its own HTTP API through the reverse tunnel, so
 * nothing on the host sends a {@code RunCommand}, and a project agent runs no services and no
 * bootstrap chain. The frames those replies would arrive on are handled defensively below and
 * dropped, because a daemon must never be able to break this socket by saying something unexpected.
 *
 * <p>What is kept is exactly what the host needs: the handshake, the build stamp (so the UI can say
 * which daemon build a container is on), a last-heard-from stamp (so the idle sweep can stop a
 * container nobody is using), the change nudges, and {@link #requestStream} — the reverse tunnel's
 * one outbound message.
 */
@ApplicationScoped
public class AgentDaemonRegistry {

  private static final Logger LOG = Logger.getLogger(AgentDaemonRegistry.class);

  @Inject DaemonMessageCodec codec;

  @Inject ProjectChangePublisher changePublisher;

  /**
   * The reverse tunnel's host end. An {@code Instance<>} to break the cycle — {@link AgentTunnels}
   * asks this registry which daemons can serve a stream, and this registry tells it when one goes
   * away.
   */
  @Inject Instance<AgentTunnels> tunnels;

  /**
   * The harness capability relay, fired once per {@link Hello}. An {@code Instance<>} for the same
   * reason as {@link #tunnels}: it reaches back through {@link AgentTunnels} to this registry, and it
   * must be optional so a topology without it is a registry that still works.
   */
  @Inject Instance<AgentCapabilityRelay> capabilityRelay;

  /**
   * The front desk's demand (qits-767): a frame that evidences use is demand for the desk too,
   * stamped at most once a minute per project. Optional for the same reason the relay is.
   */
  @Inject Instance<eu.wohlben.qits.projects.deskhost.FrontDeskDemand> frontDeskDemand;

  /**
   * The desk's session credentials (qits-1482), pushed right after a {@link Hello} is accepted.
   * Optional for the same reason the relay is — and an {@code Instance<>} because it sends through
   * this registry.
   */
  @Inject Instance<eu.wohlben.qits.projects.deskhost.DeskSessionCredentials> sessionCredentials;

  /**
   * The first daemon capability that reads {@link SessionCredentials} (qits-1482). A fixed 2 rather
   * than {@link DaemonProtocol#CAPABILITY_VERSION}, which moves with every later bump; an older
   * daemon would drop the frame as an unknown type, so it is never sent one.
   */
  public static final int SESSION_CREDENTIALS_CAPABILITY = 2;

  /**
   * The refinement rooms' sessions (epic qits-770): their desired list is pushed right after the
   * credentials on a {@link Hello}, and a {@link SessionReport} is handed to it. Optional like the
   * other two, and an {@code Instance<>} because it sends through this registry.
   */
  @Inject Instance<eu.wohlben.qits.projects.refinementhost.RefinementSessions> refinementSessions;

  /**
   * The first daemon capability that reads {@link Sessions} and answers {@link SessionReport}
   * (epic qits-770). Fixed for {@link #SESSION_CREDENTIALS_CAPABILITY}'s reason: an older daemon
   * drops the frame as an unknown type, so it is never sent one.
   */
  public static final int SESSIONS_CAPABILITY = 3;

  /**
   * The first daemon capability that hosts <b>named agents</b> (qits-2154): an {@code agent:<name>}
   * key of {@link Sessions} is a kept session beside the front desk, and its loopback API serves
   * {@code /named-agents}. Fixed for {@link #SESSION_CREDENTIALS_CAPABILITY}'s reason: an older
   * daemon would run the key on its generic ladder but serve no route for it, so it is never asked
   * for one.
   */
  public static final int NAMED_AGENTS_CAPABILITY = 4;

  /**
   * The named agents (qits-2154): told after a {@link Hello} (once the sessions went out) and on
   * every {@link SessionReport}, so a prompt that waited for the desk's daemon is delivered; and
   * told of a session's {@link AgentActivity}, so an agent in use stays wanted. Optional and an
   * {@code Instance<>} for {@link #refinementSessions}' reasons.
   */
  @Inject Instance<eu.wohlben.qits.projects.deskhost.NamedAgentHost> namedAgents;

  private final ConcurrentHashMap<String, DaemonConnection> clients = new ConcurrentHashMap<>();

  /**
   * When each project's agent was last known to be doing something — a {@link Hello}, a {@link
   * Heartbeat}, an {@link AgentActivity} report, or a host-side start. Read by {@link
   * AgentIdleSweep} and by nothing else.
   *
   * <p>Deliberately <b>not</b> cleared on disconnect. A container whose daemon has dropped is still
   * a container the sweep has to be able to reason about, and forgetting when it was last useful
   * would make it either immortal or instantly reapable depending on which way the absence was
   * read. It is dropped only when the container is stopped.
   */
  private final ConcurrentHashMap<String, Instant> lastActivity = new ConcurrentHashMap<>();

  /**
   * When somebody last <em>used</em> each project's container — written for the four frames {@link
   * #evidencesUse} admits, and for no others.
   *
   * <h2>Why this is a second map and must never be collapsed into {@link #lastActivity}</h2>
   *
   * <p>The two answer different questions and only one of them can be answered by each map.
   * {@link #lastActivity} answers <b>"is this daemon alive"</b>, and it includes the heartbeat on
   * purpose — which is exactly what makes it useless for the other question. A project agent's daemon
   * heartbeats every twenty seconds unconditionally, for as long as its container runs, so
   * {@link #lastActivity} is never more than twenty seconds old on a container nobody has touched for
   * a month. Anything that asks "is anyone using this" against it gets "yes", for ever.
   *
   * <p>This map answers <b>"is a person or an agent doing something in here"</b>, which is strictly
   * narrower than "did a frame arrive". The membership rule and the argument for its direction are
   * {@link #evidencesUse}'s; read it before adding a writer.
   *
   * <p><b>Collapsing them is the defect this exists to end.</b> {@code deskhost/FrontDeskSweep}'s window never
   * elapsed because it reads {@link #lastActivity}, and that is correct for what it measures; making
   * the heartbeat stop writing that map would instead make every live container look reapable. Two
   * clocks, two readers, and neither one is a refinement of the other.
   *
   * <p>Not cleared on disconnect, for the same reason {@link #lastActivity} is not: a container whose
   * daemon has dropped is still a container a sweep has to reason about. It goes in {@link #forget}.
   */
  private final ConcurrentHashMap<String, Instant> lastAgentActivity = new ConcurrentHashMap<>();

  /**
   * Per-project, per-session agent lifecycle state, rolled up by {@link #agentActivity}.
   *
   * <p>The same shape {@code RefinementDaemonRegistry} carries on the other axis, deliberately: both
   * hosts are answering "is an agent running in this container right now" from the same
   * {@link AgentActivity} frame, and a second design for one question would be a second thing to keep
   * true. Sessions rather than one value per project because a container serves several at once and
   * the busiest of them is the answer — see {@link #activityRank}.
   */
  private final ConcurrentHashMap<String, ConcurrentHashMap<String, ActivityEntry>> agentActivity =
      new ConcurrentHashMap<>();

  /**
   * How long an {@code ENDED} session keeps a say in the rollup, mirroring {@code
   * qits.projects.refinement.ended-activity-ttl-ms} and shipped at the same half hour. Long enough
   * that a session somebody is reading the tail of still reads as this container's most recent state,
   * short enough that a container whose last agent ended before lunch is not still described by it.
   */
  @ConfigProperty(name = "qits.projects.agent.ended-activity-ttl-ms", defaultValue = "1800000")
  long endedActivityTtlMs;

  /**
   * How long an entry of <b>any</b> state keeps a say in the rollup — the horizon past which a
   * session stops being evidence that anything is live. Four hours, and it is the fix for a defect
   * this rollup shipped with.
   *
   * <h2>Why an entry that is not {@code ENDED} has to expire too</h2>
   *
   * <p>{@link #endedActivityTtlMs} alone ages out only the sessions that <em>announced</em> they were
   * over, which means a {@code BUSY} or {@code WAITING} entry was immortal. A session whose agent
   * died, was killed, or whose container was replaced before its {@code Stop}/{@code SessionEnd} hook
   * fired leaves a {@code BUSY} nothing ever takes back — and the control socket's reconnect adoption
   * re-reports the daemon's retained per-command state, so the dead session is re-asserted every time
   * this service restarts. Observed live on 2026-09-18: {@code deskhost/FrontDeskSpecRoll} named the same
   * stale container in a WARN on three consecutive passes and could never stop it, because this fold
   * answered {@code BUSY} for a session that had not existed for hours.
   *
   * <p><b>The shape was copied from {@code RefinementDaemonRegistry} and the copy was right; the
   * consequence is what differs.</b> There the rollup is drawn in a UI, where a stuck {@code BUSY} is
   * a chip somebody ignores. Here it <em>gates an action</em>, so a stuck {@code BUSY} is a permanent
   * veto — and it vetoes hardest on exactly the long-lived containers the sweep exists to reach.
   *
   * <h2>Why four hours, and why it must be longer than the quiet window</h2>
   *
   * <p>It is a bound on <b>how long a single agent turn can plausibly be</b>, not a guess at how long
   * a session lasts. The daemon's hooks fire at turn boundaries — {@code SessionStart}, {@code
   * UserPromptSubmit}, {@code Stop}, {@code Notification}, {@code SessionEnd} — so a live session
   * refreshes its entry at every boundary and an agent working all day is a stream of entries, never
   * one old one. The only thing this horizon can cut short is a <em>single turn</em> still running
   * four hours after it began, and the action it would release is lossless anyway: the container is
   * stopped, never removed, and the checkout is on a volume nothing here can discard.
   *
   * <p><b>It must be strictly longer than {@code qits.projects.agent-stale-quiet-window}.</b> At
   * equal values the fold could never veto anything the stamp had not already vetoed — every entry
   * old enough to survive as evidence would also be a stamp inside the window — and the rollup's
   * whole reason for existing is the case the stamp gets wrong: an agent thinking silently between
   * two frames. Setting them equal deletes that, silently and with every test still green.
   * {@code startup/AgentActivityHorizonAudit} reports a breach of this at boot, loudly — an ERROR,
   * never a refusal.
   */
  @ConfigProperty(name = "qits.projects.agent.stale-activity-ttl-ms", defaultValue = "14400000")
  long staleActivityTtlMs;

  /** One session's last reported state and when it said so. */
  private record ActivityEntry(String state, long atMillis) {}

  /**
   * Why each project's last {@link ProvisionFailed} said its {@code /workspace} is not there.
   *
   * <p>A sibling map next to {@link #lastActivity} rather than a field on the connection, and that
   * is the whole point: a daemon that cannot provision usually drops its socket soon after saying
   * so, and {@link #lookup} answers empty from that moment. A failure recorded on the connection
   * would disappear exactly when somebody came to read it.
   *
   * <p>Cleared on a {@link Provisioned}, on {@link #register} (a reconnecting daemon re-provisions
   * and its next word on the subject is the current one) and in {@link #forget} (the container is
   * going away with the volume the failure was about).
   */
  private final ConcurrentHashMap<String, String> provisionFailures = new ConcurrentHashMap<>();

  /** What a connected daemon announced about itself, for the lifecycle read and the UI. */
  public record DaemonInfo(
      Instant connectedAt,
      String repoName,
      String daemonVersion,
      Instant daemonBuildTime,
      int capabilityVersion) {}

  /**
   * Who opened a control socket (qits-3454): the token's {@code sub}, and whether it came in as a
   * platform service ({@code qits:system} on a subject that is no platform-minted {@code tok-}).
   * Null on a connection registered without one, which any newcomer replaces.
   */
  public record Holder(String subject, boolean system) {}

  /**
   * Register a freshly-connected client, replacing any stale entry for the same project. Carries no
   * {@link Holder}; the control socket registers through {@link #register(String,
   * WebSocketConnection, Holder, Predicate)}.
   */
  public void register(String projectId, WebSocketConnection connection) {
    register(projectId, connection, null, live -> true);
  }

  /**
   * Register a freshly-connected client opened by {@code holder}, unless the project's socket is
   * already held by an open connection that {@code mayReplace} keeps (qits-3454): a socket of another
   * identity does not take the place of a live one that is still admitted. A closed connection, one
   * registered without a holder, and the same subject are always replaced.
   *
   * @return whether {@code connection} now holds the project's socket
   */
  public boolean register(
      String projectId,
      WebSocketConnection connection,
      Holder holder,
      Predicate<Holder> mayReplace) {
    DaemonConnection fresh = new DaemonConnection(connection, holder);
    // Judged outside the map's lock (the predicate may read the desk's bound subject), then swapped
    // in only if the entry it judged is still the one there.
    while (true) {
      DaemonConnection existing = clients.get(projectId);
      boolean replaceable =
          existing == null
              || !existing.connection.isOpen()
              || existing.holder == null
              || (holder != null
                  && java.util.Objects.equals(existing.holder.subject(), holder.subject()))
              || mayReplace.test(existing.holder);
      if (!replaceable) {
        LOG.infof(
            "Refused a projects-daemon control socket for project %s: another identity holds it"
                + " (connection %s)",
            projectId, connection.id());
        return false;
      }
      if (existing == null
          ? clients.putIfAbsent(projectId, fresh) == null
          : clients.replace(projectId, existing, fresh)) {
        break;
      }
    }
    touch(projectId);
    provisionFailures.remove(projectId);
    LOG.debugf(
        "projects-daemon connected for project %s (connection %s)", projectId, connection.id());
    return true;
  }

  /** Who holds the project's open control socket, or empty when none is open or none was named. */
  public Optional<Holder> holder(String projectId) {
    DaemonConnection client = clients.get(projectId);
    return client == null || !client.connection.isOpen()
        ? Optional.empty()
        : Optional.ofNullable(client.holder);
  }

  /**
   * Drop the client for {@code projectId}, but only if it is still the given connection — a
   * reconnect that registered a newer socket must not be evicted by the old one's late close.
   */
  public void unregister(String projectId, WebSocketConnection connection) {
    clients.computeIfPresent(
        projectId,
        (id, existing) -> existing.connection.id().equals(connection.id()) ? null : existing);
    // Pending tunnel nonces are waiting on a daemon that is no longer there; live tunnels are NOT
    // torn down, deliberately — each stream is its own TCP connection, so an open terminal survives
    // a control-socket reconnect, which is the whole reason those calls do not ride this socket.
    if (tunnels.isResolvable()) {
      tunnels.get().onDaemonGone(projectId);
    }
    // Its named agents read STARTING or STOPPED now (qits-2157); observed off this thread.
    if (namedAgents != null && namedAgents.isResolvable()) {
      namedAgents.get().observeLater(projectId);
    }
    LOG.debugf(
        "projects-daemon disconnected for project %s (connection %s)", projectId, connection.id());
  }

  /** Whether a project's daemon currently holds an open control socket. */
  public boolean isDaemonLive(String projectId) {
    DaemonConnection client = clients.get(projectId);
    return client != null && client.connection.isOpen();
  }

  /** What the project's connected daemon announced, or empty when none is connected. */
  public Optional<DaemonInfo> lookup(String projectId) {
    DaemonConnection client = clients.get(projectId);
    if (client == null || !client.connection.isOpen()) {
      return Optional.empty();
    }
    return Optional.of(
        new DaemonInfo(
            client.connectedAt,
            client.repoName,
            client.daemonVersion,
            client.daemonBuildTime,
            client.capabilityVersion));
  }

  /** When this project's agent was last heard from, or empty when it never has been. */
  public Optional<Instant> lastActivityAt(String projectId) {
    return Optional.ofNullable(lastActivity.get(projectId));
  }

  /**
   * When anything last happened in this project's container, or empty when nothing ever has — the
   * heartbeat-free stamp, read by {@code deskhost/FrontDeskSpecRoll}. See {@link #lastAgentActivity} for
   * why it is not {@link #lastActivityAt}.
   *
   * <p>Empty is a real and useful answer here rather than a missing one: a container nothing has ever
   * happened in is the quietest a container gets, and the sweep reads it that way.
   */
  public Optional<Instant> lastAgentActivityAt(String projectId) {
    return Optional.ofNullable(lastAgentActivity.get(projectId));
  }

  /**
   * This project's rolled-up agent state — the busiest of its live sessions — or empty when no
   * session has reported one.
   *
   * <p>Entries are aged out on read rather than on a timer, exactly as the refinement registry does
   * it: the rollup has no reader but this one, so a pass over it costs nothing between reads and
   * there is no second thread to reason about.
   *
   * <p><b>Two horizons, and an entry goes when it passes either.</b> An {@code ENDED} session is over
   * and expires at the short {@link #endedActivityTtlMs}; every entry, whatever it says, expires at
   * the long {@link #staleActivityTtlMs}, because a session can stop reporting without ever saying it
   * ended and a {@code BUSY} that outlives its agent is otherwise a permanent claim that something is
   * running. The second horizon is the one that carries the argument — see the field.
   */
  public Optional<String> agentActivity(String projectId) {
    Map<String, ActivityEntry> sessions = agentActivity.get(projectId);
    if (sessions == null || sessions.isEmpty()) {
      return Optional.empty();
    }
    long now = System.currentTimeMillis();
    sessions
        .entrySet()
        .removeIf(
            entry -> {
              long age = now - entry.getValue().atMillis();
              return (DaemonProtocol.AgentState.ENDED.equals(entry.getValue().state())
                      && age > endedActivityTtlMs)
                  || age > staleActivityTtlMs;
            });
    return sessions.values().stream()
        .map(ActivityEntry::state)
        .max(Comparator.comparingInt(AgentDaemonRegistry::activityRank));
  }

  /**
   * The ranking the rollup folds with, and it is {@code RefinementDaemonRegistry}'s verbatim: a
   * container with one busy session and four idle ones is busy. An unknown state — a newer daemon's
   * word this host has no view for — ranks below every known one rather than being dropped, so it can
   * never outrank a {@code BUSY} it does not understand.
   */
  private static int activityRank(String state) {
    return switch (state) {
      case DaemonProtocol.AgentState.BUSY -> 4;
      case DaemonProtocol.AgentState.WAITING -> 3;
      case DaemonProtocol.AgentState.IDLE -> 2;
      case DaemonProtocol.AgentState.ENDED -> 1;
      default -> 0;
    };
  }

  /** Record activity now — called on every inbound frame and when the host starts a container. */
  public void touch(String projectId) {
    touch(projectId, Instant.now());
  }

  /** {@link #touch(String)} at a given instant, so a sweep test can drive a fake clock. */
  public void touch(String projectId, Instant at) {
    lastActivity.put(projectId, at);
  }

  /**
   * Record that something happened in this project's container at {@code at} — the {@link
   * #lastAgentActivity} stamp's only writer besides {@link #onMessage}, and there so a sweep test can
   * drive a fake clock the same way {@link #touch(String, Instant)} lets one drive the other.
   */
  public void touchAgentActivity(String projectId, Instant at) {
    lastAgentActivity.put(projectId, at);
  }

  /**
   * Record {@code at} only if this project has no stamp yet, and answer the stamp in force. The
   * sweep's entry point for a container it has found on the host but never heard from — one that
   * predates this process, or whose daemon has never connected. Without it such a container would
   * be either immortal (no stamp, never idle) or reaped on sight.
   */
  public Instant touchIfAbsent(String projectId, Instant at) {
    return lastActivity.computeIfAbsent(projectId, id -> at);
  }

  /**
   * Why this project's {@code /workspace} is not provisioned, or empty when nothing said so.
   *
   * <p>Read by {@code deskhost/FrontDesks} on every lifecycle answer: a container whose self-clone
   * failed is running and useless, and reporting it {@code RUNNING} sends a browser to open a
   * terminal on an empty checkout.
   */
  public Optional<String> provisionFailure(String projectId) {
    return Optional.ofNullable(provisionFailures.get(projectId));
  }

  /**
   * Forget a project's activity stamps, its agent rollup and its last provision failure — its
   * container is stopped.
   *
   * <p>Both stamps and the rollup go together on purpose: they describe one container, and a restart
   * has to start every window afresh rather than inherit a stale one from the container before it.
   */
  public void forget(String projectId) {
    lastActivity.remove(projectId);
    lastAgentActivity.remove(projectId);
    agentActivity.remove(projectId);
    provisionFailures.remove(projectId);
  }

  /**
   * Ask a daemon to dial back and serve one stream — the reverse tunnel's only outbound message.
   *
   * <p>Sent <b>without awaiting</b>, unlike an ordinary send: this is called from a {@code
   * NetServer} connect handler, which runs on an event loop, and the blocking form would be
   * rejected by Mutiny's blocking guard there. A failure is logged and nothing else — the parked
   * socket's own TTL closes it, so a lost {@code OpenStream} degrades to a request that fails
   * rather than one that hangs.
   */
  void requestStream(String projectId, String nonce, String path) {
    DaemonConnection client = clients.get(projectId);
    if (client == null || !client.connection.isOpen()) {
      LOG.debugf("requestStream: no projects-daemon live for %s", projectId);
      return;
    }
    client
        .connection
        .sendText(codec.encode(new OpenStream(nonce, path)))
        .subscribe()
        .with(
            ignored -> {},
            failure ->
                LOG.debugf("could not ask project %s for a stream: %s", projectId, failure));
  }

  /**
   * Whether {@code projectId}'s daemon is connected and has said, in its {@link Hello}, that it reads
   * {@link SessionCredentials} — capability {@value #SESSION_CREDENTIALS_CAPABILITY} or later. A
   * daemon that has not said hello yet reads as not capable.
   */
  public boolean acceptsSessionCredentials(String projectId) {
    DaemonConnection client = clients.get(projectId);
    return client != null
        && client.connection.isOpen()
        && client.capabilityVersion >= SESSION_CREDENTIALS_CAPABILITY;
  }

  /**
   * Whether {@code projectId}'s daemon is connected and has said it reads {@link Sessions} —
   * capability {@value #SESSIONS_CAPABILITY} or later (epic qits-770).
   */
  public boolean acceptsSessions(String projectId) {
    DaemonConnection client = clients.get(projectId);
    return client != null
        && client.connection.isOpen()
        && client.capabilityVersion >= SESSIONS_CAPABILITY;
  }

  /**
   * Whether {@code projectId}'s daemon is connected and has said it hosts named agents —
   * capability {@value #NAMED_AGENTS_CAPABILITY} or later (qits-2154).
   */
  public boolean acceptsNamedAgents(String projectId) {
    DaemonConnection client = clients.get(projectId);
    return client != null
        && client.connection.isOpen()
        && client.capabilityVersion >= NAMED_AGENTS_CAPABILITY;
  }

  /**
   * The last reported agent state of one session of {@code projectId} — keyed, as {@link
   * #onAgentActivity} keys it, by its session id, else its command id — or empty when neither has
   * reported one inside the rollup's horizons. What the named agents' listing reads a RUNNING
   * session's IDLE or BUSY from (qits-2154).
   */
  public Optional<String> sessionActivity(String projectId, String sessionId, String commandId) {
    if (agentActivity(projectId).isEmpty()) {
      return Optional.empty(); // also ages the entries out, exactly as the rollup does
    }
    Map<String, ActivityEntry> sessions = agentActivity.get(projectId);
    if (sessions == null) {
      return Optional.empty();
    }
    for (String key : new String[] {sessionId, commandId}) {
      if (key != null && !key.isBlank()) {
        ActivityEntry entry = sessions.get(key);
        if (entry != null) {
          return Optional.ofNullable(entry.state());
        }
      }
    }
    return Optional.empty();
  }

  /**
   * The projects whose daemon is connected and reads {@link Sessions} — what the periodic resend
   * walks (epic qits-770).
   */
  public List<String> projectsAcceptingSessions() {
    return clients.keySet().stream().filter(this::acceptsSessions).sorted().toList();
  }

  /**
   * Hand {@code projectId}'s daemon the full desired list of its sessions (epic qits-770). Sent only
   * to a daemon {@link #acceptsSessions}; answers whether it was sent. Never throws, and awaited, for
   * {@link #sendSessionCredentials}' reasons.
   */
  public boolean sendSessions(String projectId, Sessions frame) {
    if (!acceptsSessions(projectId)) {
      return false;
    }
    DaemonConnection client = clients.get(projectId);
    try {
      client.connection.sendTextAndAwait(codec.encode(frame));
      return true;
    } catch (RuntimeException e) {
      LOG.warnf(
          "Could not send the sessions to the projects-daemon of project %s: %s",
          projectId, e.getClass().getSimpleName());
      return false;
    }
  }

  /**
   * Hand {@code projectId}'s daemon the full list of its sessions' credentials (qits-1482). Sent
   * only to a daemon {@link #acceptsSessionCredentials} — never to one below capability {@value
   * #SESSION_CREDENTIALS_CAPABILITY} — and answers whether it was sent. Never throws: a failed send
   * is a WARN naming the project, and the next change (or the desk sweep's resend) sends the list
   * again. Nothing here logs a token: the frame's credentials redact themselves.
   *
   * <p>Awaited, like the {@link Ack}: every caller is off the event loop — the {@code hello} handler
   * runs on a virtual thread, and every other trigger has just written a row.
   */
  public boolean sendSessionCredentials(String projectId, SessionCredentials frame) {
    if (!acceptsSessionCredentials(projectId)) {
      return false;
    }
    DaemonConnection client = clients.get(projectId);
    try {
      client.connection.sendTextAndAwait(codec.encode(frame));
      return true;
    } catch (RuntimeException e) {
      LOG.warnf(
          "Could not send the session credentials to the projects-daemon of project %s: %s",
          projectId, e.getClass().getSimpleName());
      return false;
    }
  }

  /**
   * Whether this frame is evidence that a <b>person or an agent is doing something</b> in the
   * project's container — the one question {@link #lastAgentActivity} stores the answer to, and the
   * only thing that may stamp it.
   *
   * <h2>Why an allowlist, and never a denylist</h2>
   *
   * <p>This was a denylist until 2026-09-18 — every frame stamped except a {@link Heartbeat} and an
   * {@link Ack} — and the shape is what failed rather than the membership. <b>The protocol grows.</b>
   * Under a denylist a frame nobody has considered yet defaults to "somebody is using this
   * container", so each new frame class is a chance to silently reinstate the defect this stamp
   * exists to prevent, with every test still green. Under an allowlist it defaults to not-use, and a
   * frame that really is evidence is a one-line addition somebody makes deliberately.
   *
   * <p><b>The two costs are not symmetric, which is what settles the direction.</b> A wrong "not in
   * use" is bounded: the container is stopped, never removed, the checkout is on a named volume
   * nothing here discards, and the next ensure starts it again. A wrong "in use" is unbounded: the
   * container is stale for ever and no sweep can ever reach it. Default to the bounded mistake.
   *
   * <h2>What stamps</h2>
   *
   * <ul>
   *   <li>{@link AgentActivity} — an agent's own turn boundary, reported by its hooks.
   *   <li>{@link CommandChunk} — somebody's terminal producing output.
   *   <li>{@link CommandExit} — a command finishing.
   *   <li>{@link ProjectChanged} — the daemon's command-lifecycle nudge. {@code ControlSocket.nudge}
   *       is called from {@code CommandLifecycleService} and the agent launch path alone, so it means
   *       a command started or ended rather than "something changed somewhere".
   * </ul>
   *
   * <h2>What does not, and why each one</h2>
   *
   * <ul>
   *   <li>{@link Heartbeat} — liveness, unconditional and every twenty seconds. The original defect.
   *   <li>{@link Ack} — protocol bookkeeping.
   *   <li>{@link DaemonLog} — <b>the daemon talking about itself</b>, a supervised subprocess's
   *       stderr included, and the one found live. On the platform on 2026-09-18 a project agent
   *       container relayed {@code checkout-daemon: Cannot reach …/events/api/stream: ConnectException;
   *       reconnecting in 30 s} as a {@code DaemonLog} <b>every thirty seconds, for ever</b>. Under
   *       the denylist that stamped the clock twice a minute, so the container was never quiet and
   *       {@code deskhost/FrontDeskSpecRoll} could never stop it — a self-generated periodic frame
   *       defeating a quietness window, exactly the heartbeat's defect one frame class over. Daemon
   *       self-talk is unbounded by construction and must never mean "in use".
   *   <li>{@link Hello} — <b>a reconnect is not use.</b> Counting it made the sweep sleep for a full
   *       quiet window after every restart of this service, which on an estate that redeploys hourly
   *       is most of the time it could have been acting.
   *   <li>{@link Provisioned}, {@link ProvisionFailed}, {@link ProjectInfo} — boot results and replies
   *       to questions this host asked. Nobody is in the container.
   *   <li>{@link RunCommand}, {@link Describe}, {@link OpenStream}, {@link SessionCredentials} — this
   *       host's own outbound frames, handled here only because an echo must not break the socket.
   * </ul>
   *
   * <p>A {@code switch} over the sealed permits-list rather than an {@code instanceof} chain, so
   * adding a frame to the protocol <b>fails this compilation</b> and the decision is made once,
   * here, instead of being inherited by default.
   */
  private static boolean evidencesUse(DaemonMessage message) {
    return switch (message) {
      case AgentActivity ignored -> true;
      case CommandChunk ignored -> true;
      case CommandExit ignored -> true;
      case ProjectChanged ignored -> true;
      case Heartbeat ignored -> false;
      case Ack ignored -> false;
      case DaemonLog ignored -> false;
      case Hello ignored -> false;
      case Provisioned ignored -> false;
      case ProvisionFailed ignored -> false;
      case ProjectInfo ignored -> false;
      case RunCommand ignored -> false;
      case Describe ignored -> false;
      case OpenStream ignored -> false;
      case SessionCredentials ignored -> false;
      case Sessions ignored -> false;
      // A report is the daemon describing state, not somebody using the desk; the activity of a
      // room's session arrives as AgentActivity like every other session's.
      case SessionReport ignored -> false;
    };
  }

  /** Handle a decoded frame from {@code qits-projects-daemon} for {@code projectId}. */
  public void onMessage(String projectId, WebSocketConnection connection, DaemonMessage message) {
    touch(projectId);
    // The second stamp, written only for the frames that are evidence somebody is using this
    // container. The rule is an allowlist and the argument for that is in evidencesUse.
    if (evidencesUse(message)) {
      lastAgentActivity.put(projectId, Instant.now());
      if (frontDeskDemand != null && frontDeskDemand.isResolvable()) {
        frontDeskDemand.get().evidenced(projectId);
      }
      // A refinement room's session in use keeps its room wanted (epic qits-770).
      if (message instanceof AgentActivity activity
          && refinementSessions != null
          && refinementSessions.isResolvable()) {
        refinementSessions.get().evidenced(projectId, activity.commandId());
      }
      // So does a named agent's (qits-2154). The desk's own demand was stamped just above, for
      // every session alike: a named agent's activity is the desk container's use too.
      if (message instanceof AgentActivity activity
          && namedAgents != null
          && namedAgents.isResolvable()) {
        namedAgents.get().evidenced(projectId, activity.commandId());
      }
    }
    DaemonConnection client = clients.get(projectId);
    switch (message) {
      case Hello hello -> {
        LOG.infof(
            "projects-daemon HELLO for project %s (repo %s, capability %d, daemon %s built %s)",
            hello.projectId(),
            hello.repoName(),
            hello.capabilityVersion(),
            hello.daemonVersion(),
            hello.daemonBuildTime());
        if (client != null) {
          client.repoName = hello.repoName();
          client.daemonVersion = hello.daemonVersion();
          client.daemonBuildTime = parseInstant(hello.daemonBuildTime());
          client.capabilityVersion = hello.capabilityVersion();
        }
        connection.sendTextAndAwait(codec.encode(new Ack()));
        // A container has started and its daemon is reachable — the one moment both are true, and
        // the only one from which the harness capability report can be read at all (the daemon's
        // API binds loopback). It returns at once and runs off this event loop; see the relay.
        // Null when this registry was built by hand rather than by the container — the unit suite
        // does exactly that, and a hello it drives must not die on an optional collaborator.
        if (capabilityRelay != null && capabilityRelay.isResolvable()) {
          capabilityRelay.get().onDaemonHello(projectId);
        }
        // The sessions' credentials (qits-1482), now that the daemon has said it reads them: a
        // capability-2 daemon defers every launch until this frame arrives. Below 2 nothing is sent.
        if (sessionCredentials != null && sessionCredentials.isResolvable()) {
          sessionCredentials.get().push(projectId);
        }
        // Then the sessions (epic qits-770), after the credentials they run on. Below 3 nothing.
        if (refinementSessions != null && refinementSessions.isResolvable()) {
          refinementSessions.get().push(projectId);
        }
        // Then a named agent's prompt that waited for this daemon (qits-2154), now that the
        // sessions naming it went out. Below 4 nothing; off this thread either way.
        if (namedAgents != null && namedAgents.isResolvable()) {
          namedAgents.get().deliverPendingLater(projectId);
          // And a page following a named agent hears what it reads now (qits-2157), off-thread.
          namedAgents.get().observeLater(projectId);
        }
      }
      case Heartbeat ignored -> {
        /* liveness only — the touch above is the whole handling */
      }
      case DaemonLog log ->
          LOG.infof("[projects-daemon %s] %s: %s", projectId, log.level(), log.message());
      case AgentActivity activity -> onAgentActivity(projectId, activity);
      case ProjectChanged changed -> onProjectChanged(projectId, changed);
      case Provisioned provisioned -> {
        LOG.infof("projects-daemon provisioned project %s at %s", projectId, provisioned.head());
        provisionFailures.remove(projectId);
      }
      case ProvisionFailed failed -> {
        LOG.warnf(
            "projects-daemon could not provision project %s: %s", projectId, failed.message());
        // Recorded, not just logged: the container stays up and would otherwise read RUNNING while
        // its /workspace is empty. A null or blank message still counts as a failure — the state is
        // what matters and a missing reason must not read as "provisioned".
        provisionFailures.put(
            projectId,
            failed.message() == null || failed.message().isBlank()
                ? "The daemon reported a failed provision with no reason."
                : failed.message());
      }
      // Replies to frames this host never sends, and qits -> daemon requests echoed back. Both are
      // dropped rather than treated as errors: a daemon must not be able to break its own control
      // socket by saying something this backend has no view for.
      case CommandChunk ignored -> {}
      case CommandExit ignored -> {}
      case ProjectInfo ignored -> {}
      case Ack ignored -> {}
      case RunCommand ignored -> {}
      case Describe ignored -> {}
      case OpenStream ignored -> {}
      case SessionCredentials ignored -> {}
      case Sessions ignored -> {}
      case SessionReport report -> {
        if (refinementSessions != null && refinementSessions.isResolvable()) {
          refinementSessions.get().onReport(projectId, report);
        }
        // A named agent the report names is in the daemon's frame now (qits-2154): a prompt
        // waiting for it can be delivered — the daemon queues it while the session is STARTING.
        if (namedAgents != null && namedAgents.isResolvable()) {
          namedAgents.get().onReport(projectId, report);
        }
      }
    }
  }

  /**
   * A coding agent's lifecycle state changed in the container. The browser still reads the agent
   * surface through the proxy, so the hint that says "re-read it" is unchanged and is fired for every
   * report, whatever the frame carries.
   *
   * <p><b>What is new is the rollup</b>, kept so {@code deskhost/FrontDeskSpecRoll} can ask whether
   * anything is running in this container <em>right now</em>. The stamp one method up cannot answer
   * that: an agent thinking between two frames leaves a stamp that keeps ageing while it works, and a
   * container stopped in the middle of that loses the turn.
   *
   * <p><b>A frame with no session id is keyed on its {@code commandId} instead</b>, rather than being
   * skipped. The two identify the same thing from opposite ends — a command is what a session is
   * running — so a daemon that reports one and not the other still contributes one entry rather than
   * none, and the fold is right either way. Only a frame with <em>neither</em>, or with no state at
   * all, is dropped: there is nothing to key it on and nothing to rank.
   *
   * <p>The frame's own {@code at} is preferred over this host's clock, so a report that queued behind
   * a slow socket is aged from when it happened; a daemon that sends none falls back to now.
   */
  private void onAgentActivity(String projectId, AgentActivity activity) {
    LOG.debugf(
        "projects-daemon agent activity for project %s: command %s is %s",
        projectId, activity.commandId(), activity.state());
    String key =
        activity.sessionId() != null && !activity.sessionId().isBlank()
            ? activity.sessionId()
            : activity.commandId();
    if (key != null && !key.isBlank() && activity.state() != null) {
      long at = activity.at() > 0 ? activity.at() : System.currentTimeMillis();
      agentActivity
          .computeIfAbsent(projectId, id -> new ConcurrentHashMap<>())
          .put(key, new ActivityEntry(activity.state(), at));
    }
    changePublisher.fire(projectId, ProjectChangeHint.Topic.AGENT_ACTIVITY);
    // A named agent's turn began or ended (qits-2157): re-evaluated, after the rollup above moved,
    // off this thread, and only for a session or command a named agent is known to run.
    if (namedAgents != null && namedAgents.isResolvable()) {
      namedAgents.get().onActivity(projectId, activity.sessionId(), activity.commandId());
    }
  }

  /**
   * Relay a daemon-side change nudge onto the project's SSE stream.
   *
   * <p>The daemon owns state the host does not hold — the commands it ran, the transcripts it
   * imported — so it is the only thing that knows when a view went stale. The frame carries a topic
   * name rather than an enum precisely so a newer daemon can nudge about something this backend has
   * no view for, and that must cost nothing.
   *
   * <p><b>{@code COMMANDS} maps to {@code AGENT_ACTIVITY}</b>, and that is a translation rather than
   * a rename: the daemon's commands list <em>is</em> what the refinement panel renders, so the hint
   * that re-fetches that panel is the one the browser needs. A topic that names a {@link
   * ProjectChangeHint.Topic} outright is passed through, so a future daemon nudging {@code EPICS}
   * needs no change here. Anything else is dropped with a debug line.
   */
  private void onProjectChanged(String projectId, ProjectChanged changed) {
    ProjectChangeHint.Topic topic = topicOf(changed.topic());
    if (topic == null) {
      LOG.debugf(
          "Ignoring a projects-daemon change nudge for unknown topic '%s' (project %s)",
          changed.topic(), projectId);
      return;
    }
    changePublisher.fire(projectId, topic);
    // A command started or ended — perhaps a named agent's (qits-2157); off this thread.
    if ("COMMANDS".equals(changed.topic()) && namedAgents != null && namedAgents.isResolvable()) {
      namedAgents.get().onCommandsChanged(projectId);
    }
  }

  private static ProjectChangeHint.Topic topicOf(String wireTopic) {
    if (wireTopic == null) {
      return null;
    }
    if ("COMMANDS".equals(wireTopic)) {
      return ProjectChangeHint.Topic.AGENT_ACTIVITY;
    }
    try {
      return ProjectChangeHint.Topic.valueOf(wireTopic);
    } catch (IllegalArgumentException unknown) {
      return null;
    }
  }

  /**
   * Parse the daemon's ISO-8601 build-time string, tolerating {@code null} (an older image or an
   * unfiltered dev jar) and a malformed value — either yields {@code null}, surfaced as "unknown
   * build time". A registration must never fail over a cosmetic field.
   */
  private static Instant parseInstant(String iso) {
    if (iso == null || iso.isBlank()) {
      return null;
    }
    try {
      return Instant.parse(iso);
    } catch (java.time.format.DateTimeParseException e) {
      LOG.debugf("projects-daemon reported an unparseable build time '%s': %s", iso, e.getMessage());
      return null;
    }
  }

  /** One live client: its connection and what its {@link Hello} announced. */
  private static final class DaemonConnection {
    private final WebSocketConnection connection;

    /** When this control socket registered — also what a tunnel is keyed on across reconnects. */
    private final Instant connectedAt = Instant.now();

    private volatile String repoName;
    private volatile String daemonVersion;
    private volatile Instant daemonBuildTime;

    /**
     * The wire-contract version announced in {@link Hello}; 0 until one arrives. Recorded because
     * the reverse tunnel branches on it, and "has not said yet" has to read as "not capable".
     */
    private volatile int capabilityVersion;

    /** Who opened it (qits-3454); null when it was registered without one. */
    private final Holder holder;

    DaemonConnection(WebSocketConnection connection, Holder holder) {
      this.connection = connection;
      this.holder = holder;
    }
  }
}
