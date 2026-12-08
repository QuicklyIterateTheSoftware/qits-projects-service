package eu.wohlben.qits.projects.agenthost;

import eu.wohlben.qits.projectsdaemon.protocol.DaemonMessage;
import eu.wohlben.qits.projectsdaemon.protocol.DaemonProtocol;
import io.quarkus.websockets.next.CloseReason;
import io.quarkus.websockets.next.OnClose;
import io.quarkus.websockets.next.OnOpen;
import io.quarkus.websockets.next.OnTextMessage;
import io.quarkus.websockets.next.PathParam;
import io.quarkus.websockets.next.UserData;
import io.quarkus.websockets.next.WebSocket;
import io.quarkus.websockets.next.WebSocketConnection;
import io.smallrye.common.annotation.RunOnVirtualThread;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

/**
 * The endpoint each project's in-container {@code qits-projects-daemon} dials on boot. It owns only
 * the WebSocket lifecycle and JSON framing — {@link AgentDaemonRegistry} owns the state.
 *
 * <p><b>The path is an append-only cross-repo contract.</b> {@code deskhost/FrontDeskSpecs} injects
 * {@code ws://<host>:<port>/projects/daemon/<projectId>} as {@code QITS_PROJECTS_DAEMON_URL} into
 * every container it creates, and the daemon dials exactly that, verbatim, parsing no path out of
 * it. Only a container recreate re-injects the value, so changing this literal breaks every
 * container already running. It is spelled once, in {@link
 * DaemonProtocol#CONTROL_SOCKET_PATH_PREFIX}, and both repos read it from there.
 *
 * <p>Note a {@code @WebSocket} path is a literal that does <b>not</b> follow {@code
 * quarkus.rest.path}, so it carries the {@code /projects} segment itself.
 *
 * <p>Unlike qits-workspaces' equivalent the path parameter needs no parsing: a project id is
 * already a String, which is the only type websockets-next accepts for a {@code @PathParam}.
 *
 * <p>The socket requires {@code qits:system} or {@code qits:agent} during the upgrade, and then
 * {@link AgentControlSocketAccess} narrows it (qits-3454): only the token the project's desk holds,
 * or a platform service, may open it — every other caller is a 403 — and a socket of another
 * identity does not replace a live, still-admitted one (409 at the upgrade, or a policy-violation
 * close should two upgrades race past the check). The project path parameter selects a target and
 * is not accepted as authentication by itself. The reverse tunnel's nonce remains a second,
 * connection-local guard.
 */
@WebSocket(
    path = DaemonProtocol.CONTROL_SOCKET_PATH_PREFIX + "{projectId}",
    endpointId = AgentControlSocket.ENDPOINT_ID)
@jakarta.annotation.security.RolesAllowed({"qits:system", "qits:agent"})
public class AgentControlSocket {

  /** Stated, so {@link AgentControlSocketAccess} names this endpoint and no other. */
  public static final String ENDPOINT_ID = "projects-agent-control-socket";

  private static final Logger LOG = Logger.getLogger(AgentControlSocket.class);

  @Inject AgentDaemonRegistry registry;

  @Inject DaemonMessageCodec codec;

  @Inject AgentControlSocketAccess access;

  /** Marks a connection that lost the race for its project's socket; it is closed and ignored. */
  static final UserData.TypedKey<Boolean> REFUSED =
      UserData.TypedKey.forBoolean("qits.projects.daemon-socket-refused");

  @OnOpen
  @RunOnVirtualThread
  public void onOpen(@PathParam("projectId") String projectId, WebSocketConnection connection) {
    AgentDaemonRegistry.Holder holder = connection.userData().get(AgentControlSocketAccess.HOLDER);
    boolean held =
        registry.register(projectId, connection, holder, live -> !access.admits(live, projectId));
    if (!held) {
      connection.userData().put(REFUSED, true);
      connection
          .close(new CloseReason(1008, "another daemon holds this project's socket"))
          .subscribe()
          .with(v -> {}, t -> LOG.debugf("closing a refused control socket failed: %s", t));
    }
  }

  private static boolean refused(WebSocketConnection connection) {
    return Boolean.TRUE.equals(connection.userData().get(REFUSED));
  }

  @OnTextMessage
  @RunOnVirtualThread
  public void onMessage(
      String message, @PathParam("projectId") String projectId, WebSocketConnection connection) {
    if (refused(connection)) {
      return;
    }
    DaemonMessage decoded;
    try {
      decoded = codec.decode(message);
    } catch (RuntimeException e) {
      LOG.debugf(
          "Dropped an undecodable projects-daemon frame for project %s: %s",
          projectId, e.getMessage());
      return;
    }
    registry.onMessage(projectId, connection, decoded);
  }

  @OnClose
  public void onClose(@PathParam("projectId") String projectId, WebSocketConnection connection) {
    if (refused(connection)) {
      return; // it never held the socket: the live daemon's tunnels and agents are not its to drop
    }
    registry.unregister(projectId, connection);
  }
}
