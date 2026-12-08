package eu.wohlben.qits.projects.api;

import eu.wohlben.qits.projects.agenthost.AgentRuntimeStatus;
import eu.wohlben.qits.projects.control.ProjectService;
import eu.wohlben.qits.projects.deskhost.FrontDeskState;
import eu.wohlben.qits.projects.deskhost.FrontDesks;
import eu.wohlben.qits.projects.entity.FrontDeskLifecycle;
import eu.wohlben.qits.projects.security.AgentAccess;
import io.quarkus.security.identity.SecurityIdentity;
import jakarta.inject.Inject;
import jakarta.ws.rs.DELETE;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import java.time.Instant;
import java.util.UUID;
import org.eclipse.microprofile.openapi.annotations.Operation;
import org.eclipse.microprofile.openapi.annotations.media.Schema;
import org.eclipse.microprofile.openapi.annotations.responses.APIResponse;

/**
 * The per-project front desk's lifecycle (qits-767): ensure it is wanted, stop it, delete it, read
 * what it is doing. The paths keep their {@code agent-container} name — the desk <em>is</em> the
 * project's agent container, run under a DESK lease on an execution target (epic qits-1481).
 *
 * <p>One response shape for every route that answers a body. The panel that drives this has one
 * question — "can I talk to the agent yet?" — and renders {@code container.runtimeStatus}: QUEUED
 * while the desk waits for a slot (with qits-system's reason in {@code failureDetail}), PROVISIONING
 * once a target was granted, RUNNING when qits-system reports the lease running, FAILED with {@code
 * failureDetail}. UNAVAILABLE is no longer answered. When it is RUNNING the panel opens its terminal through {@code
 * /projects/container/{projectId}/…}, which reaches the desk's daemon down its own tunnel.
 *
 * <p>Everything below the surface is in {@code deskhost/FrontDesks}. This class only names the
 * routes.
 */
// No @Consumes: every route is a verb on a resource and takes no body, and declaring one would make
// a POST with no Content-Type a 415 rather than the action it plainly is.
@Path("/projects/{projectId}/agent-container")
@Produces(MediaType.APPLICATION_JSON)
@jakarta.annotation.security.RolesAllowed({"qits:admin", "qits:admin-agent", "qits:desk-admin"})
public class AgentContainerController {

  @Inject FrontDesks frontDesks;

  @Inject ProjectService projects;

  @Inject SecurityIdentity identity;

  /**
   * Every caller but {@code qits:admin}, {@code qits:admin-agent} and {@code qits:system} reaches
   * only its own project's container ({@link AgentAccess#requireCallerProject}, qits-3454): the
   * delivery desk, a {@code qits:desk-admin} token with or without {@code qits:desk}, and on the
   * read an agent. The project is read first, so an unknown id is still a 404, then another
   * project's is a 403. A platform-wide caller passes untouched.
   */
  private void requireDeskProject(String projectId) {
    if (!AgentAccess.isPlatformWide(identity)) {
      projects.get(projectId);
      AgentAccess.requireCallerProject(identity, projectId);
    }
  }

  /** The single response body the ensure, stop and read routes answer with. */
  public record AgentContainerResponse(
      @Schema(description = "The project's front desk, as this service last observed it.")
          ContainerView container) {

    /**
     * @param runtimeStatus what the desk is doing
     * @param daemonConnected whether the in-container daemon holds an open control socket
     * @param daemonVersion the daemon binary's release identity, or null when it has not said or
     *     was built without a version stamp
     * @param pinnedDaemonVersion the daemon build a desk is composed on today — the project-agent
     *     image's pinned tag. Null for {@code ABSENT}.
     * @param daemonVersionStale whether the connected daemon's version is not {@code
     *     pinnedDaemonVersion}. False when no daemon is connected. A stale desk is rolled onto the
     *     pin by the spec roll once it is quiet.
     * @param failureDetail why {@code runtimeStatus} is {@code FAILED}: the target's failure of the
     *     desk's lease, {@code TARGET_REFUSED: …}, the daemon's failed provision, {@code
     *     TOKEN_UNAVAILABLE: …} or {@code EDGE_PLANE_UNCONFIGURED}; for {@code QUEUED}, why the
     *     desk's lease waits, as qits-system said (no target with a free DESK slot, a target not
     *     signed in, the target holding a legacy desk's volume not installed yet). Null otherwise.
     * @param targetId the execution target the desk's DESK lease was granted on, or null while it
     *     has none (epic qits-1481)
     * @param lifecycle the project's {@code front_desk.lifecycle} from its {@code project.yml}
     * @param queuedAt since when the desk has waited for a slot, or null
     */
    public record ContainerView(
        AgentRuntimeStatus runtimeStatus,
        boolean daemonConnected,
        String daemonVersion,
        String pinnedDaemonVersion,
        boolean daemonVersionStale,
        String failureDetail,
        UUID targetId,
        FrontDeskLifecycle lifecycle,
        Instant queuedAt) {}

    static AgentContainerResponse of(FrontDeskState state) {
      return new AgentContainerResponse(
          new ContainerView(
              state.runtimeStatus(),
              state.daemonConnected(),
              state.daemonVersion(),
              state.pinnedDaemonVersion(),
              state.daemonVersionStale(),
              state.failureDetail(),
              state.targetId(),
              state.lifecycle(),
              state.queuedAt()));
    }
  }

  /**
   * Want the desk: created (with its token) if absent, demand stamped, its desired state
   * recomputed and its lease asked for. Answers at once — a desk still waiting for a slot is QUEUED,
   * one being brought up PROVISIONING.
   */
  @POST
  @Path("/ensure")
  public AgentContainerResponse ensure(@PathParam("projectId") String projectId) {
    requireDeskProject(projectId);
    return AgentContainerResponse.of(frontDesks.ensure(projectId));
  }

  /**
   * Stop an ON_DEMAND desk: its demand is cleared, so it is desired STOPPED and its lease is ended
   * (its work volume is kept on the target). An ALWAYS_ON desk answers 409 {@code
   * {"error":"FRONT_DESK_ALWAYS_ON"}}. A project with no desk answers {@code ABSENT}.
   */
  @POST
  @Path("/stop")
  public AgentContainerResponse stop(@PathParam("projectId") String projectId) {
    requireDeskProject(projectId);
    return AgentContainerResponse.of(frontDesks.stop(projectId));
  }

  /**
   * What the desk is doing, changing nothing. {@code ABSENT} when there is none. An agent and the
   * desk read only their own project's (qits-3454).
   */
  @GET
  @jakarta.annotation.security.RolesAllowed({"qits:admin", "qits:admin-agent", "qits:desk-admin", "qits:agent"})
  public AgentContainerResponse get(@PathParam("projectId") String projectId) {
    requireDeskProject(projectId);
    return AgentContainerResponse.of(frontDesks.status(projectId));
  }

  /**
   * Delete the desk: its row deleted, its lease ended and, once ENDED, its work volume purged, and
   * its tokens revoked. 204, also when there was none. An ALWAYS_ON desk is created afresh and
   * leased again by the next sweep.
   */
  @DELETE
  @Operation(summary = "Delete the project's front desk: its container, its volume and its token")
  @APIResponse(responseCode = "204", description = "The desk is gone, or there was none")
  public Response delete(@PathParam("projectId") String projectId) {
    requireDeskProject(projectId);
    frontDesks.remove(projectId);
    return Response.noContent().build();
  }
}
