package eu.wohlben.qits.projects.agenthost;

import eu.wohlben.qits.projects.deskhost.FrontDesks;
import eu.wohlben.qits.projects.security.AgentAccess;
import io.quarkus.security.identity.SecurityIdentity;
import io.quarkus.websockets.next.HttpUpgradeCheck;
import io.quarkus.websockets.next.UserData;
import io.smallrye.mutiny.Uni;
import io.smallrye.mutiny.infrastructure.Infrastructure;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;
import java.util.function.Function;
import org.eclipse.microprofile.jwt.JsonWebToken;

/**
 * Who may hold a project's daemon control socket (qits-3454, aligned with qits-projects-goservice).
 *
 * <p>The socket receives the desk's prompts and the credentials its sessions run with, so only two
 * identities may open it: <b>the token the project's desk holds</b> — the edge forwards a desk's
 * {@code qits_tok_} as a JWT whose {@code sub} starts with {@link #TOKEN_SUBJECT_PREFIX}, and that
 * {@code sub} must be the one the project's {@code front_desk.token_subject} names (qits-767) — and
 * <b>a platform service</b>, {@code qits:system} on a subject that is no platform-minted token.
 * Everyone else {@link AgentControlSocket}'s roles let through — any other agent, of this project or
 * another, a {@code tok-} bearer of another desk or one a DELETE revoked — is a 403 at the upgrade,
 * before a connection exists. The desk's daemon dials with exactly its project token ({@code
 * qits-projects-daemon}'s {@code ControlSocket#bearer}), and nothing else dials this path.
 *
 * <p><b>A socket of another identity does not replace a live one</b>: while the project's open
 * socket is held by an identity that is still admitted, a newcomer of another subject is a 409. The
 * same subject reconnecting replaces its own socket, and a holder that is no longer admitted (a desk
 * whose token was swapped) gives way. {@link AgentDaemonRegistry#register(String,
 * io.quarkus.websockets.next.WebSocketConnection, AgentDaemonRegistry.Holder,
 * java.util.function.Predicate)} judges the same again when the socket opens, so two upgrades racing
 * past this check cannot both win.
 */
@ApplicationScoped
public class AgentControlSocketAccess implements HttpUpgradeCheck {

  /** The {@code sub} prefix of a bearer the edge minted for a {@code qits_tok_}. */
  public static final String TOKEN_SUBJECT_PREFIX = "tok-";

  /** Where the upgrade leaves who opened the socket, for {@link AgentControlSocket#onOpen}. */
  static final UserData.TypedKey<AgentDaemonRegistry.Holder> HOLDER =
      new UserData.TypedKey<>("qits.projects.daemon-socket-holder");

  /** The desks' bound subjects; absent when this check is built by hand. */
  @Inject Instance<FrontDesks> desks;

  /** Who holds each project's socket now; absent when this check is built by hand. */
  @Inject Instance<AgentDaemonRegistry> registry;

  @Override
  public boolean appliesTo(String endpointId) {
    return AgentControlSocket.ENDPOINT_ID.equals(endpointId);
  }

  @Override
  public Uni<CheckResult> perform(HttpUpgradeContext context) {
    String projectId = context.pathParam("projectId");
    return context
        .securityIdentity()
        .chain(
            identity ->
                // The bound subject may need a database read: off the event loop.
                Uni.createFrom()
                    .item(
                        () -> {
                          CheckResult result =
                              decide(identity, projectId, this::boundSubject, this::liveHolder);
                          if (result.isUpgradePermitted() && context.userData() != null) {
                            context.userData().put(HOLDER, holderOf(identity));
                          }
                          return result;
                        })
                    .runSubscriptionOn(Infrastructure.getDefaultWorkerPool()));
  }

  private String boundSubject(String projectId) {
    return desks != null && desks.isResolvable() ? desks.get().tokenSubject(projectId) : null;
  }

  private AgentDaemonRegistry.Holder liveHolder(String projectId) {
    return registry != null && registry.isResolvable()
        ? registry.get().holder(projectId).orElse(null)
        : null;
  }

  /** Whether {@code holder} may hold {@code projectId}'s socket now; what a replace asks. */
  public boolean admits(AgentDaemonRegistry.Holder holder, String projectId) {
    return admits(holder, projectId, this::boundSubject);
  }

  static boolean admits(
      AgentDaemonRegistry.Holder holder,
      String projectId,
      Function<String, String> boundSubject) {
    if (holder == null) {
      return false;
    }
    if (holder.system()) {
      return true;
    }
    return holder.subject() != null && holder.subject().equals(boundSubject.apply(projectId));
  }

  /** Who {@code identity} is to the socket: its subject, and whether it is a platform service. */
  static AgentDaemonRegistry.Holder holderOf(SecurityIdentity identity) {
    String subject = subjectOf(identity);
    boolean system =
        identity != null
            && !identity.isAnonymous()
            && identity.hasRole(AgentAccess.SYSTEM_ROLE)
            && !isTokenSubject(subject);
    return new AgentDaemonRegistry.Holder(subject, system);
  }

  static CheckResult decide(
      SecurityIdentity identity, String projectId, Function<String, String> boundSubject) {
    return decide(identity, projectId, boundSubject, p -> null);
  }

  static CheckResult decide(
      SecurityIdentity identity,
      String projectId,
      Function<String, String> boundSubject,
      Function<String, AgentDaemonRegistry.Holder> liveHolder) {
    AgentDaemonRegistry.Holder holder = holderOf(identity);
    if (!admits(holder, projectId, boundSubject)) {
      return CheckResult.rejectUpgradeSync(403);
    }
    AgentDaemonRegistry.Holder live = liveHolder.apply(projectId);
    if (live != null
        && !java.util.Objects.equals(live.subject(), holder.subject())
        && admits(live, projectId, boundSubject)) {
      return CheckResult.rejectUpgradeSync(409);
    }
    return CheckResult.permitUpgradeSync();
  }

  /** Whether {@code subject} is a {@code qits_tok_} bearer's. */
  public static boolean isTokenSubject(String subject) {
    return subject != null && subject.startsWith(TOKEN_SUBJECT_PREFIX);
  }

  /** The token's {@code sub}, or null for a caller with no token. */
  public static String subjectOf(SecurityIdentity identity) {
    return identity != null && identity.getPrincipal() instanceof JsonWebToken jwt
        ? jwt.getSubject()
        : null;
  }
}
