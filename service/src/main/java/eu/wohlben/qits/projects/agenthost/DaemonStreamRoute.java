package eu.wohlben.qits.projects.agenthost;

import eu.wohlben.qits.projects.deskhost.FrontDesks;
import io.quarkus.security.identity.SecurityIdentity;
import io.quarkus.vertx.http.runtime.security.QuarkusHttpUser;
import io.vertx.core.http.ServerWebSocket;
import io.vertx.core.net.NetSocket;
import io.vertx.ext.web.Router;
import io.vertx.ext.web.RoutingContext;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;
import java.util.function.Function;
import org.jboss.logging.Logger;

/**
 * Where a daemon's dial-back lands: {@code /projects/daemon/stream/{nonce}}. The nonce names a TCP
 * connection {@link AgentTunnels} parked when the proxy opened one, and this route marries the two
 * into a byte pipe. Adapted verbatim from qits-workspaces' {@code DaemonStreamRoute}.
 *
 * <h2>A raw Vert.x route, not websockets-next</h2>
 *
 * <p>{@code io.quarkus.websockets.next.Connection} exposes {@code sendBinary(Buffer) → Uni} and
 * nothing else — no {@code writeQueueFull}, no {@code drainHandler}. A byte tunnel without a
 * backpressure signal is an unbounded heap buffer, so the framework's own socket abstraction is the
 * one thing this cannot be built on. {@code request.toWebSocket()} yields a {@link ServerWebSocket},
 * which is a proper {@code WriteStream} and makes both ends of the pipe the same types.
 *
 * <p>It shares a prefix with {@link AgentControlSocket}'s {@code /projects/daemon/{projectId}} and
 * does not collide: {@code {projectId}} matches exactly one segment, so no project can be named
 * {@code stream}. This route is registered ahead of the framework's own so the two never race.
 *
 * <h2>The nonce is the whole authentication</h2>
 *
 * <p>Deliberately, and it is not the shared API token by another name. The control socket names its
 * caller with a path parameter, so anything on {@code qits-net} can claim to be any project's
 * daemon; a dial-back that named its own project would reproduce that in a second place. This one
 * names nothing: it is host-minted, single-use (the claim is an atomic map removal), short-lived,
 * and bound to the project it was sent to. An unknown or already-claimed nonce gets a bare 404 that
 * says nothing about which of the two it was.
 *
 * <h2>And a bearer, since the front desks (qits-767)</h2>
 *
 * <p>A desk runs on a runner's node and dials back through the edge, which refuses an anonymous
 * upgrade, so it sends {@code Authorization: Bearer $QITS_TOKEN} and the edge forwards a JWT. The
 * dial-back now <b>requires an authenticated caller</b>, and a {@code tok-} subject must be the
 * nonce's project's {@code front_desk.token_subject}; the nonce stays the second factor. Anything
 * else gets the same bare 404 an unknown nonce gets, and the parked connection is dropped.
 */
@ApplicationScoped
public class DaemonStreamRoute {

  private static final Logger LOG = Logger.getLogger(DaemonStreamRoute.class);

  /**
   * Ahead of websockets-next' own registration, so the prefix is unambiguous by ordering as well as
   * by segment count.
   */
  private static final int ROUTE_ORDER = 100;

  @Inject AgentTunnels tunnels;

  /** The desks' bound subjects, answered from memory (this runs on the event loop). */
  @Inject Instance<FrontDesks> desks;

  void init(@Observes Router router) {
    router.route(AgentTunnels.STREAM_PATH_PREFIX + "*").order(ROUTE_ORDER).handler(this::handle);
  }

  private void handle(RoutingContext rc) {
    // `route(PREFIX + "*")` also matches the bare prefix with no trailing slash, one character
    // short of the prefix itself — where the substring below would overflow. No segment means no
    // nonce, and it gets the same bare 404 an unknown nonce does.
    String path = rc.request().path();
    if (path.length() < AgentTunnels.STREAM_PATH_PREFIX.length()) {
      rc.response().setStatusCode(404).end();
      return;
    }
    String nonce = path.substring(AgentTunnels.STREAM_PATH_PREFIX.length());
    AgentTunnels.Parked parked = tunnels.claim(nonce).orElse(null);
    if (parked == null) {
      rc.response().setStatusCode(404).end();
      return;
    }
    if (!admits(identityOf(rc), parked.projectId(), this::boundSubject)) {
      LOG.debugf("refused a dial-back for project %s: not its desk's bearer", parked.projectId());
      parked.socket().close();
      rc.response().setStatusCode(404).end();
      return;
    }
    rc.request()
        .toWebSocket()
        .onFailure(
            t -> {
              LOG.debugf("agent stream upgrade failed: %s", String.valueOf(t));
              parked.socket().close();
            })
        .onSuccess(socket -> pipe(socket, parked));
  }

  /**
   * Whether a dial-back by {@code identity} may take a stream parked for {@code projectId}: an
   * authenticated caller, and for a {@code tok-} subject the desk's own.
   */
  static boolean admits(
      SecurityIdentity identity, String projectId, Function<String, String> boundSubject) {
    if (identity == null || identity.isAnonymous()) {
      return false;
    }
    String subject = AgentControlSocketAccess.subjectOf(identity);
    return !AgentControlSocketAccess.isTokenSubject(subject)
        || subject.equals(boundSubject.apply(projectId));
  }

  private String boundSubject(String projectId) {
    return desks != null && desks.isResolvable() ? desks.get().tokenSubject(projectId) : null;
  }

  /** The identity the request authenticated as, or null when none was established. */
  private static SecurityIdentity identityOf(RoutingContext rc) {
    return rc.user() instanceof QuarkusHttpUser user ? user.getSecurityIdentity() : null;
  }

  /**
   * Pump bytes both ways. The mirror image of the daemon's own pump, and it has to be — the same
   * three constraints apply from this end.
   *
   * <p><b>{@code writeBinaryMessage}, never {@code write} or {@code pipeTo}.</b> A WebSocket's
   * {@code write(Buffer)} emits one frame of whatever length it is handed, and a {@code NetSocket}
   * read chunk sits at exactly Netty's 65536 default maximum frame size — so a large response would
   * trip the peer's limit and drop the socket. And {@code handler}, never {@code
   * binaryMessageHandler}: the latter aggregates and enforces a maximum message size, which a byte
   * stream has no business having.
   *
   * <p><b>Bounded by bytes in flight, not by {@code writeQueueFull()} alone</b> (qits-3605). The
   * websocket and the parked socket sit on different event loops, and a write from one loop waits
   * as a task in the other's queue, where Netty's writability does not count it; behind a busy
   * loop (TLS) the queued buffers would fill the heap. {@link BoundedPump} holds each direction to
   * {@link BoundedPump#IN_FLIGHT} written and not yet sent.
   *
   * <p>The bytes the proxy wrote before the daemon dialled back are replayed first, in order. They
   * are collected by an interim handler at accept time rather than left to a paused socket, because
   * the request line can genuinely arrive before there is anywhere to put it — and losing it
   * presents as a request that is never answered rather than as anything that looks like a bug.
   */
  static void pipe(ServerWebSocket remote, AgentTunnels.Parked parked) {
    NetSocket local = parked.socket();
    if (parked.early().length() > 0) {
      remote.writeBinaryMessage(parked.early());
    }
    BoundedPump.start(remote, local, local::write);
    BoundedPump.start(local, remote, remote::writeBinaryMessage);
    remote.endHandler(v -> local.close());
    local.endHandler(v -> remote.close());
    remote.exceptionHandler(t -> local.close());
    local.exceptionHandler(t -> remote.close());
    remote.closeHandler(v -> local.close());
    local.closeHandler(v -> remote.close());
  }
}
