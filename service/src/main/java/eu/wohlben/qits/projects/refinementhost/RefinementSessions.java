package eu.wohlben.qits.projects.refinementhost;

import static eu.wohlben.qits.projectsdaemon.protocol.NamedAgents.namedAgentKey;
import static eu.wohlben.qits.projectsdaemon.protocol.NamedAgents.namedAgentName;

import eu.wohlben.qits.entities.control.EntityBlockState;
import eu.wohlben.qits.entities.control.EntityDispatchService;
import eu.wohlben.qits.entities.entity.WorkEntity;
import eu.wohlben.qits.projects.agenthost.AgentDaemonRegistry;
import eu.wohlben.qits.projects.api.QualifiedEntityIds;
import eu.wohlben.qits.projects.entity.FrontDesk;
import eu.wohlben.qits.projects.entity.FrontDeskLifecycle;
import eu.wohlben.qits.projects.entity.NamedAgent;
import eu.wohlben.qits.projects.entity.Project;
import eu.wohlben.qits.projects.entity.Refinement;
import eu.wohlben.qits.projects.persistence.FrontDeskRepository;
import eu.wohlben.qits.projects.persistence.NamedAgentRepository;
import eu.wohlben.qits.projects.persistence.ProjectRepository;
import eu.wohlben.qits.projects.persistence.RefinementRepository;
import eu.wohlben.qits.projectsdaemon.protocol.DaemonProtocol;
import eu.wohlben.qits.projectsdaemon.protocol.SessionCredentials;
import eu.wohlben.qits.projectsdaemon.protocol.SessionReport;
import eu.wohlben.qits.projectsdaemon.protocol.Sessions;
import io.quarkus.narayana.jta.QuarkusTransaction;
import io.quarkus.runtime.LaunchMode;
import io.quarkus.scheduler.Scheduled;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;
import java.util.stream.Collectors;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.jboss.logging.Logger;

/**
 * A project's refinement rooms as sessions of its front desk (epic qits-770): the desired {@link
 * Sessions} list this service sends the desk's daemon, and the {@link SessionReport} it answers
 * with, written back onto the rows.
 *
 * <h2>The list ({@link #compose(Project, String, List, Function, Instant, Duration, List,
 * boolean)}, pure)</h2>
 *
 * <ul>
 *   <li>{@value SessionCredentials#FRONT_DESK_KEY}, surface {@code project.work}, {@code
 *       resumeSessionId} the desk's own last reported session id ({@code front_desk.session_id},
 *       qits-1619) so a recreated desk resumes it. {@code RUNNING} while the project's {@code
 *       front_desk.lifecycle} is {@code ALWAYS_ON}. On {@code ON_DEMAND} it is {@code STOPPED} when
 *       an id is known and left out when none is: the desk panel launches that session itself
 *       ({@code POST /agents}), and the daemon keeps the desk anyway while the delivery loop is on —
 *       so a delivering desk now resumes, and a STOPPED entry keeps nothing else running.
 *   <li>one entry per refinement room of the project: key the entity id, surface {@code epic.chat}, {@code RUNNING} while {@code last_demand_at}
 *       is younger than {@code qits.projects.agent-idle-timeout}, else {@code STOPPED};
 *       {@code resumeSessionId} the last session id the daemon reported; the entity's facts read
 *       live.
 *   <li>one entry per named agent of the project (qits-2154) whose {@code last_demand_at} is
 *       younger than the same idle window: key {@code agent:<name>}, its own surface ({@code
 *       project.ui-builder}), {@code RUNNING}, {@code resumeSessionId} its last reported session
 *       id, no entity. Only to a daemon of capability {@value
 *       AgentDaemonRegistry#NAMED_AGENTS_CAPABILITY} or later; outside the window it is left out,
 *       which stops it, so an agent nobody prompts costs no session.
 * </ul>
 *
 * <h2>When it is sent ({@link #push})</h2>
 *
 * <p>Only to a daemon whose {@code hello} said capability {@value
 * AgentDaemonRegistry#SESSIONS_CAPABILITY} or later: on that hello (after the credentials), on every
 * change — a room opened, ensured, stopped or discarded, its entity moved, blocked, unblocked or
 * retitled — and every {@code qits.projects.desk.sessions-resend-interval} for every connected desk.
 * Resending an unchanged list is a no-op on the daemon. A room's credential reaches the daemon
 * before its entry: the token is minted (and the credentials frame sent) before the open stamps
 * demand and pushes, and the hello sends credentials first.
 *
 * <h2>The report ({@link #onReport})</h2>
 *
 * <p>Always the full list: a named key's state, detail and command land on its row, and its session
 * id when it carries one (kept after the session stops, so the next launch resumes it); a session
 * room the report does not name is {@code STOPPED}. The {@value SessionCredentials#FRONT_DESK_KEY}
 * entry's session id lands on the project's {@code front_desk} row the same way — written when it
 * differs, never cleared — and nothing when the project has no desk row.
 *
 * <p>Every method here <b>never throws</b> except the reads: each caller has done its own work, and
 * a missed push is caught by the next change or the periodic resend.
 */
@ApplicationScoped
public class RefinementSessions {

  private static final Logger LOG = Logger.getLogger(RefinementSessions.class);

  /** The surface a refinement room's session launches as. */
  public static final String ROOM_SURFACE = "epic.chat";

  /** The surface of the front desk's own session. Ignored by the daemon, sent for the reader. */
  public static final String FRONT_DESK_SURFACE = "project.work";

  /** How often a session's activity may re-stamp its room's demand. */
  static final Duration EVIDENCE_INTERVAL = Duration.ofSeconds(60);

  @Inject RefinementRepository store;

  @Inject ProjectRepository projects;

  @Inject FrontDeskRepository desks;

  /** The project's named agents (qits-2154). */
  @Inject NamedAgentRepository namedAgents;

  @Inject EntityDispatchService entities;

  @Inject AgentDaemonRegistry daemons;

  @Inject RefinementChangePublisher changes;

  /** A room's session command moving, on qits-events (qits-3088); null in a hand-built instance. */
  @Inject RefinementRoomEvents roomEvents;

  /** The session's idle window — the desk's own key, deliberately: one idle rule for the desk. */
  @ConfigProperty(name = "qits.projects.agent-idle-timeout", defaultValue = "PT4H")
  Duration idleTimeout;

  /** When each (project, command)'s activity last reached a row. */
  private final ConcurrentHashMap<String, Instant> evidenceWritten = new ConcurrentHashMap<>();

  // ---- desired state -----------------------------------------------------------------------------

  /**
   * Whether {@code row}'s session is wanted at {@code now}: a session room with demand younger than
   * {@code idle}. A zero or negative window means once asked for, wanted until stopped. Pure.
   */
  public static boolean wantsRunning(Refinement row, Instant now, Duration idle) {
    if (row == null || row.lastDemandAt == null) {
      return false;
    }
    if (idle == null || idle.isZero() || idle.isNegative()) {
      return true;
    }
    return Duration.between(row.lastDemandAt, now).compareTo(idle) < 0;
  }

  /** {@link #wantsRunning(Refinement, Instant, Duration)} under the configured idle window. */
  public boolean wantsRunning(Refinement row, Instant now) {
    return wantsRunning(row, now, idleTimeout);
  }

  /**
   * Whether a named agent's session is wanted at {@code now} (qits-2154): demand younger than
   * {@code idle}, the rooms' rule. A zero or negative window means once prompted, wanted for good.
   * Pure.
   */
  public static boolean wantsRunning(NamedAgent row, Instant now, Duration idle) {
    if (row == null || row.lastDemandAt == null) {
      return false;
    }
    if (idle == null || idle.isZero() || idle.isNegative()) {
      return true;
    }
    return Duration.between(row.lastDemandAt, now).compareTo(idle) < 0;
  }

  /**
   * Whether a named agent's <b>session</b> is asked for at {@code now}: a kept agent ({@link
   * eu.wohlben.qits.projects.control.NamedAgents#kept}, qits-2499) once it was ever started or
   * prompted, whatever its idle window; any other while {@link #wantsRunning(NamedAgent, Instant,
   * Duration)}. The desk container's own demand stays the idle rule. Pure.
   */
  public static boolean sessionWanted(NamedAgent row, Instant now, Duration idle) {
    if (row != null
        && row.lastDemandAt != null
        && eu.wohlben.qits.projects.control.NamedAgents.kept(row.name)) {
      return true;
    }
    return wantsRunning(row, now, idle);
  }

  /** {@link #wantsRunning(NamedAgent, Instant, Duration)} under the configured idle window. */
  public boolean wantsRunning(NamedAgent row, Instant now) {
    return wantsRunning(row, now, idleTimeout);
  }

  /** The project's session rooms whose session is wanted at {@code now}, oldest first. */
  public List<Refinement> running(String projectId, Instant now) {
    if (projectId == null) {
      return List.of();
    }
    return QuarkusTransaction.requiringNew().call(() -> store.listByProject(projectId)).stream()
        .filter(row -> wantsRunning(row, now))
        .toList();
  }

  // ---- the list ----------------------------------------------------------------------------------

  /**
   * The full desired list for a project. Pure: {@code deskSessionId} is the front desk's own last
   * reported session id (null for none, or no desk row), and the entity facts come from {@code
   * facts}, keyed by entity id (null for an entity it cannot describe).
   */
  public static Sessions compose(
      Project project,
      String deskSessionId,
      List<Refinement> rooms,
      Function<String, Sessions.Entity> facts,
      Instant now,
      Duration idle) {
    return compose(project, deskSessionId, rooms, facts, now, idle, List.of(), false);
  }

  /**
   * The full desired list, with the project's named agents (qits-2154): after the rooms, one
   * {@code agent:<name>} entry per row whose demand is inside {@code idle} — and none at all unless
   * {@code namedAgentsCapable}, the daemon's {@code hello} having said capability {@value
   * AgentDaemonRegistry#NAMED_AGENTS_CAPABILITY} or later. Pure.
   */
  public static Sessions compose(
      Project project,
      String deskSessionId,
      List<Refinement> rooms,
      Function<String, Sessions.Entity> facts,
      Instant now,
      Duration idle,
      List<NamedAgent> agents,
      boolean namedAgentsCapable) {
    List<Sessions.Session> sessions = new ArrayList<>();
    String resume = deskSessionId == null || deskSessionId.isBlank() ? null : deskSessionId;
    if (project != null && project.frontDeskLifecycle == FrontDeskLifecycle.ALWAYS_ON) {
      sessions.add(
          new Sessions.Session(
              SessionCredentials.FRONT_DESK_KEY,
              FRONT_DESK_SURFACE,
              DaemonProtocol.DesiredState.RUNNING,
              resume,
              null));
    } else if (project != null && resume != null) {
      sessions.add(
          new Sessions.Session(
              SessionCredentials.FRONT_DESK_KEY,
              FRONT_DESK_SURFACE,
              DaemonProtocol.DesiredState.STOPPED,
              resume,
              null));
    }
    if (rooms != null) {
      for (Refinement room : rooms) {
        if (room == null || room.entityId == null) {
          continue;
        }
        sessions.add(
            new Sessions.Session(
                room.entityId,
                ROOM_SURFACE,
                wantsRunning(room, now, idle)
                    ? DaemonProtocol.DesiredState.RUNNING
                    : DaemonProtocol.DesiredState.STOPPED,
                room.sessionId,
                facts == null ? null : facts.apply(room.entityId)));
      }
    }
    if (namedAgentsCapable && agents != null) {
      for (NamedAgent agent : agents) {
        if (agent == null
            || agent.name == null
            || agent.surface == null
            || !sessionWanted(agent, now, idle)) {
          continue;
        }
        sessions.add(
            new Sessions.Session(
                namedAgentKey(agent.name),
                agent.surface,
                DaemonProtocol.DesiredState.RUNNING,
                agent.sessionId == null || agent.sessionId.isBlank() ? null : agent.sessionId,
                null));
      }
    }
    return new Sessions(sessions);
  }

  /** The entity facts a session is named from, out of the entity row. Null for no row. */
  public static Sessions.Entity factsOf(WorkEntity entity, Project project) {
    if (entity == null) {
      return null;
    }
    EntityBlockState block = EntityBlockState.of(entity);
    return new Sessions.Entity(
        qualifiedIdOf(entity, project),
        entity.title,
        entity.status,
        block.blocked(),
        block.blocked() ? block.source() : null);
  }

  /** {@code <project slug>-<number>}, or null when either half is missing. */
  static String qualifiedIdOf(WorkEntity entity, Project project) {
    if (entity == null
        || entity.number < 1
        || project == null
        || project.slug == null
        || project.slug.isBlank()) {
      return null;
    }
    return QualifiedEntityIds.render(project.slug, entity.number);
  }

  /**
   * {@link #compose(Project, String, List, Function, Instant, Duration, List, boolean)} over what
   * the stores hold now, for the daemon connected now.
   */
  public Sessions compose(String projectId) {
    return compose(projectId, Map.of());
  }

  /**
   * As {@link #compose(String)}, with {@code known} facts standing in for the live read of the
   * entities they name — what a change announcement already carries.
   */
  Sessions compose(String projectId, Map<String, Sessions.Entity> known) {
    Project project = QuarkusTransaction.requiringNew().call(() -> projects.findById(projectId));
    String deskSessionId =
        QuarkusTransaction.requiringNew()
            .call(
                () -> {
                  FrontDesk desk = desks.findById(projectId);
                  return desk == null ? null : desk.sessionId;
                });
    List<Refinement> rooms =
        QuarkusTransaction.requiringNew().call(() -> store.listByProject(projectId));
    boolean namedAgentsCapable = daemons.acceptsNamedAgents(projectId);
    List<NamedAgent> agents =
        namedAgentsCapable
            ? QuarkusTransaction.requiringNew().call(() -> namedAgents.listByProject(projectId))
            : List.of();
    return compose(
        project,
        deskSessionId,
        rooms,
        entityId -> factsFor(entityId, known.get(entityId), project),
        Instant.now(),
        idleTimeout,
        agents,
        namedAgentsCapable);
  }

  /**
   * The facts a change announced for the entity, its qualified id filled from the live row when the
   * announcement carries none; the live facts when nothing was announced.
   */
  private Sessions.Entity factsFor(String entityId, Sessions.Entity announced, Project project) {
    if (announced == null) {
      return liveFacts(entityId, project);
    }
    if (announced.qualifiedId() != null) {
      return announced;
    }
    Sessions.Entity live = liveFacts(entityId, project);
    return new Sessions.Entity(
        live == null ? null : live.qualifiedId(),
        announced.title(),
        announced.status(),
        announced.blocked(),
        announced.blockSource());
  }

  /** The entity's facts as committed now, or null when it cannot be read. */
  private Sessions.Entity liveFacts(String entityId, Project project) {
    try {
      return factsOf(entities.fresh(entityId), project);
    } catch (RuntimeException e) {
      LOG.debugf(
          "Could not read entity %s for its refinement session's name: %s",
          entityId, e.getMessage());
      return null;
    }
  }

  // ---- sending -----------------------------------------------------------------------------------

  /**
   * Send {@code projectId}'s connected desk daemon its full sessions list, if that daemon reads the
   * frame; answers whether one went out. A project with no capable daemon costs no read. <b>Never
   * throws.</b>
   */
  public boolean push(String projectId) {
    return push(projectId, Map.of());
  }

  private boolean push(String projectId, Map<String, Sessions.Entity> known) {
    if (projectId == null) {
      return false;
    }
    try {
      if (!daemons.acceptsSessions(projectId)) {
        return false;
      }
      Sessions frame = compose(projectId, known);
      boolean sent = daemons.sendSessions(projectId, frame);
      if (sent) {
        LOG.debugf(
            "Sent project %s's desk daemon its sessions: %s",
            projectId,
            frame.sessions().isEmpty()
                ? "none"
                : frame.sessions().stream()
                    .map(session -> session.key() + " " + session.state())
                    .collect(Collectors.joining(", ")));
      }
      return sent;
    } catch (RuntimeException e) {
      LOG.warnf(
          "Could not send project %s's desk daemon its sessions: %s",
          projectId, e.getClass().getSimpleName());
      return false;
    }
  }

  /**
   * The entity of a refinement room moved, was blocked or unblocked, or retitled: its daemon is sent
   * the list again with {@code facts} for it. Answers whether there was a room to tell. <b>Never
   * throws.</b>
   */
  public boolean entityChanged(Refinement room, Sessions.Entity facts) {
    if (room == null) {
      return false;
    }
    push(room.projectId, facts == null ? Map.of() : Map.of(room.entityId, facts));
    return true;
  }

  /**
   * {@link #entityChanged(Refinement, Sessions.Entity)} for the room of {@code entityId}, if it has
   * one — what {@code api/AgentEntitySignals} calls on a move, a block or a retitle, with the facts
   * the announcement carries ({@code blockSource} only while blocked). <b>Never throws.</b>
   */
  public boolean entityChanged(
      String entityId, String title, String status, boolean blocked, String blockSource) {
    if (entityId == null) {
      return false;
    }
    try {
      Optional<Refinement> room =
          QuarkusTransaction.requiringNew().call(() -> store.findByEntity(entityId));
      return room.isPresent()
          && entityChanged(
              room.get(),
              new Sessions.Entity(null, title, status, blocked, blocked ? blockSource : null));
    } catch (RuntimeException e) {
      LOG.warnf(
          "Could not tell the refinement session of entity %s its entity changed: %s",
          entityId, e.getMessage());
      return false;
    }
  }

  /** The safety net: every capable desk daemon is sent its list again. Answers how many were. */
  public int pushAll() {
    int sent = 0;
    for (String projectId : daemons.projectsAcceptingSessions()) {
      if (push(projectId)) {
        sent++;
      }
    }
    return sent;
  }

  @Scheduled(
      every = "{qits.projects.desk.sessions-resend-interval}",
      concurrentExecution = Scheduled.ConcurrentExecution.SKIP)
  void onInterval() {
    if (LaunchMode.current() != LaunchMode.NORMAL) {
      return;
    }
    try {
      pushAll();
    } catch (RuntimeException e) {
      LOG.warn("The refinement sessions resend failed — retried on the next interval.", e);
    }
  }

  // ---- the report --------------------------------------------------------------------------------

  /**
   * Write {@code report} onto {@code projectId}'s session rooms: a named key's state, detail and
   * command, its session id when it carries one; an unnamed room is {@code STOPPED}. The front
   * desk's session id, when the report carries one, lands on the project's desk row. Fires the
   * room's {@code PROCESS} hint when anything on it moved. <b>Never throws.</b>
   */
  public void onReport(String projectId, SessionReport report) {
    if (projectId == null || report == null) {
      return;
    }
    List<Long> moved;
    List<Refinement> commandMoved = new ArrayList<>();
    try {
      moved =
          QuarkusTransaction.requiringNew().call(() -> apply(projectId, report, commandMoved));
    } catch (RuntimeException e) {
      LOG.warnf(
          "Could not record project %s's session report: %s", projectId, e.getMessage());
      return;
    }
    for (Long id : moved) {
      changes.fire(id, RefinementChangeHint.Topic.PROCESS);
    }
    // The conversation now runs on another command (or none): a page's chat re-attaches (qits-3088).
    if (roomEvents != null) {
      for (Refinement room : commandMoved) {
        roomEvents.announce(room, RefinementRoomEvents.Kind.CHAT);
      }
    }
  }

  /** The write half of {@link #onReport}, inside its transaction; answers the rows that moved. */
  List<Long> apply(String projectId, SessionReport report) {
    return apply(projectId, report, new ArrayList<>());
  }

  /**
   * {@link #apply(String, SessionReport)}, adding each row whose session command moved to {@code
   * commandMoved}.
   */
  List<Long> apply(String projectId, SessionReport report, List<Refinement> commandMoved) {
    applyDesk(projectId, report);
    applyNamedAgents(projectId, report);
    List<Long> moved = new ArrayList<>();
    for (Refinement room : store.listByProject(projectId)) {
      Optional<SessionReport.Session> entry = report.find(room.entityId);
      String state = entry.map(SessionReport.Session::state).orElse(DaemonProtocol.ReportedState.STOPPED);
      String detail = entry.map(SessionReport.Session::detail).orElse(null);
      String command = entry.map(SessionReport.Session::commandId).orElse(null);
      String session =
          entry.map(SessionReport.Session::sessionId).filter(id -> !id.isBlank()).orElse(null);
      boolean changed =
          !Objects.equals(room.sessionState, state)
              || !Objects.equals(room.sessionDetail, detail)
              || !Objects.equals(room.sessionCommandId, command)
              || (session != null && !session.equals(room.sessionId));
      if (!changed) {
        continue;
      }
      if (!Objects.equals(room.sessionCommandId, command)) {
        commandMoved.add(room);
      }
      room.sessionState = state;
      room.sessionDetail = detail;
      room.sessionCommandId = command;
      if (session != null) {
        room.sessionId = session;
      }
      moved.add(room.id);
    }
    return moved;
  }

  /**
   * The front desk's half of {@link #apply}: a non-blank session id reported for {@value
   * SessionCredentials#FRONT_DESK_KEY} is stored on the project's desk row when it differs. Absent
   * or blank never clears it (the next launch resumes it), and a project with no desk row writes
   * nothing.
   */
  private void applyDesk(String projectId, SessionReport report) {
    String session =
        report
            .find(SessionCredentials.FRONT_DESK_KEY)
            .map(SessionReport.Session::sessionId)
            .filter(id -> !id.isBlank())
            .orElse(null);
    if (session == null) {
      return;
    }
    desks.update(
        "sessionId = ?1 where projectId = ?2 and (sessionId is null or sessionId <> ?1)",
        session,
        projectId);
  }

  /**
   * The named agents' half of {@link #apply} (qits-2154): a non-blank session id reported for an
   * {@code agent:<name>} key is stored on that agent's row when it differs, so the next frame hands
   * it back as {@code resumeSessionId} and every prompt resumes the same session. Absent or blank
   * never clears it; a key with no row writes nothing.
   */
  private void applyNamedAgents(String projectId, SessionReport report) {
    if (report.sessions() == null) {
      return;
    }
    for (SessionReport.Session entry : report.sessions()) {
      if (entry == null || entry.sessionId() == null || entry.sessionId().isBlank()) {
        continue;
      }
      Optional<String> name = namedAgentName(entry.key());
      if (name.isEmpty()) {
        continue;
      }
      namedAgents.update(
          "sessionId = ?1 where projectId = ?2 and name = ?3"
              + " and (sessionId is null or sessionId <> ?1)",
          entry.sessionId(),
          projectId,
          name.get());
    }
  }

  // ---- evidence of use ---------------------------------------------------------------------------

  /**
   * The desk's daemon said something about {@code commandId} that evidences use: the session room it
   * runs, if any, has its demand re-stamped — throttled to one write per command per {@link
   * #EVIDENCE_INTERVAL}, written off the caller's thread, and only while the room is still wanted (a
   * session saying goodbye after a stop must not wake it again). <b>Never throws.</b>
   */
  public void evidenced(String projectId, String commandId) {
    evidenced(projectId, commandId, Instant.now());
  }

  void evidenced(String projectId, String commandId, Instant now) {
    if (projectId == null || commandId == null || commandId.isBlank()) {
      return;
    }
    Instant written =
        evidenceWritten.compute(
            projectId + "/" + commandId,
            (key, last) -> last != null && last.plus(EVIDENCE_INTERVAL).isAfter(now) ? last : now);
    if (written != now) {
      return;
    }
    Duration idle = idleTimeout;
    Instant floor =
        idle == null || idle.isZero() || idle.isNegative() ? Instant.EPOCH : now.minus(idle);
    Thread.ofVirtual()
        .name("qits-refinement-session-demand")
        .start(
            () -> {
              try {
                QuarkusTransaction.requiringNew()
                    .run(
                        () ->
                            store.update(
                                "lastDemandAt = ?1 where projectId = ?2 and sessionCommandId = ?3"
                                    + " and lastDemandAt > ?4",
                                now,
                                projectId,
                                commandId,
                                floor));
              } catch (RuntimeException e) {
                LOG.debugf(
                    "Could not stamp demand on the refinement session of %s: %s",
                    commandId, e.getMessage());
              }
            });
  }
}
