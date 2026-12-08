package eu.wohlben.qits.projects.api;

import eu.wohlben.qits.entities.entity.WorkEntity;
import eu.wohlben.qits.projects.entitieshost.EntityIdResolver;
import eu.wohlben.qits.projects.error.DomainException;
import eu.wohlben.qits.projects.security.AgentAccess;
import io.quarkus.security.identity.SecurityIdentity;
import jakarta.annotation.security.RolesAllowed;
import jakarta.inject.Inject;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import org.eclipse.microprofile.openapi.annotations.Operation;
import org.eclipse.microprofile.openapi.annotations.media.Content;
import org.eclipse.microprofile.openapi.annotations.media.Schema;
import org.eclipse.microprofile.openapi.annotations.responses.APIResponse;

/**
 * <b>A work entity's dispatch: {@code /projects/api/work/{qualifiedId}/dispatch}</b> (qits-970,
 * epic qits-965) — the {@code /work} home of the deleted {@code /entities/{id}/dispatch}, addressed by qualified
 * id or UUID ({@link EntityIdResolver#resolve}).
 *
 * <pre>
 *   POST /work/{qualifiedId}/dispatch   {"mode":"FLOW"|"PHASE", "rule"?}  → {"dispatch": EntityDispatchDto}
 *   GET  /work/{qualifiedId}/dispatch                             → {"state": EntityDispatchStateDto}
 * </pre>
 *
 * <p>Every rule is {@link DispatchDoors}' (it was shared with the deleted {@code /entities} door), and so are the
 * roles: the press is {@code qits:admin} (and {@code qits:admin-agent}) — standing a workspace up is
 * a person's press — and, since epic qits-1440, a project's delivery desk ({@code qits:desk}), which
 * names the rule it dispatches under and is bound to its own project, its loop and its cap ({@link
 * EntityDispatch}'s desk refusals). A plain {@code qits:agent} is still refused. {@code
 * qits:desk-admin} is named beside {@code qits:admin-agent} for the parity every such door keeps,
 * but it presses only beside {@code qits:desk} (qits-3459): a token holding it without the desk
 * role, and without a wider one, is a 403 — otherwise it would press as an unbound machine, past the
 * desk's project, rule and loop checks. The read admits {@code qits:agent}, and binds every caller
 * but {@code qits:admin}, {@code qits:admin-agent} and {@code qits:system} to its token's {@code
 * project} claim (qits-3459): the item is resolved first, so an unknown one is still a 404, and
 * another project's is a 403. In {@code projects.api} for {@link EntityDispatch}'s reason: it needs
 * {@code domain}.
 */
@Path("/work/{qualifiedId}/dispatch")
@Produces(MediaType.APPLICATION_JSON)
@Consumes(MediaType.APPLICATION_JSON)
@RolesAllowed({"qits:admin", "qits:admin-agent", "qits:desk-admin"})
public class WorkDispatchController {

  @Inject EntityIdResolver ids;

  @Inject DispatchDoors doors;

  @Inject SecurityIdentity identity;

  /** The press's body: which of the two actions, and — for the delivery desk — under which rule. */
  @Schema(name = "WorkDispatchRequest", description = "Which of the two dispatch actions to press.")
  public record WorkDispatchRequest(
      @Schema(
              required = true,
              description =
                  "FLOW (Dispatch: run the whole flow) or PHASE (Run the next phase: one, then"
                      + " stop)")
          String mode,
      @Schema(
              description =
                  "The delivery desk's rule id this press is made under (backlog-order,"
                      + " start-refined, resume-orphaned; the older backlog-newest-first is still"
                      + " accepted). Required for a qits:desk caller, ignored for anyone else.")
          String rule) {

    /** A press with no rule: every caller but the delivery desk. */
    public WorkDispatchRequest(String mode) {
      this(mode, null);
    }
  }

  @Schema(name = "WorkDispatchAnswer", description = "The dispatch a press made.")
  public record WorkDispatchAnswer(EntityDispatchDto dispatch) {}

  @Schema(name = "WorkDispatchState", description = "What a press would start now.")
  public record WorkDispatchState(EntityDispatchStateDto state) {}

  @POST
  @RolesAllowed({"qits:admin", "qits:admin-agent", "qits:desk-admin", "qits:desk"})
  @Operation(
      operationId = "dispatchWork",
      summary = "Put an agent on an epic or a ticket",
      description =
          "mode PHASE runs the one phase the entity's status starts; mode FLOW runs that phase and"
              + " the ones after it until a status starts none. The path names the entity by qualified id (<projectSlug>-<n>) or UUID.")
  @APIResponse(
      responseCode = "200",
      description = "The dispatch made",
      content =
          @Content(
              mediaType = MediaType.APPLICATION_JSON,
              schema = @Schema(implementation = WorkDispatchAnswer.class)))
  @APIResponse(
      responseCode = "400",
      description = "A missing or unknown mode, or a delivery desk naming no rule")
  @APIResponse(
      responseCode = "403",
      description =
          "A delivery desk reaching for another project's item, or a qits:desk-admin token without"
              + " qits:desk")
  @APIResponse(responseCode = "404", description = "No entity with this id")
  @APIResponse(
      responseCode = "409",
      description =
          "A status that starts no phase, a feature or a task, a blocked entity, a refine press on an"
              + " item with an open refinement room, a project with no"
              + " wrapper; for the delivery desk also its loop off, an item of its project waiting for a"
              + " workspace, or no target able to grant a workspace lease")
  public Response dispatch(
      @PathParam("qualifiedId") String qualifiedId, WorkDispatchRequest request) {
    refuseDeskAdminAlone();
    String mode = request == null ? null : request.mode();
    String rule = request == null ? null : request.rule();
    DispatchMode.parse(mode); // the 400 first, before the entity is looked up
    EntityDispatchDto pressed = doors.press(identity, ids.resolve(qualifiedId).id, mode, rule);
    return Response.ok(new WorkDispatchAnswer(pressed)).build();
  }

  @GET
  @RolesAllowed({"qits:admin", "qits:admin-agent", "qits:desk-admin", "qits:agent"})
  @Operation(
      operationId = "getWorkDispatch",
      summary = "What a dispatch press would start now",
      description =
          "The entity's status, the phase a press would start (or null), whether it is blocked and"
              + " dispatchable, and the mode the last press recorded. The path names the entity by"
              + " qualified id or UUID.")
  @APIResponse(
      responseCode = "200",
      description = "The dispatch state",
      content =
          @Content(
              mediaType = MediaType.APPLICATION_JSON,
              schema = @Schema(implementation = WorkDispatchState.class)))
  @APIResponse(responseCode = "403", description = "An agent or desk reading another project's item")
  @APIResponse(responseCode = "404", description = "No entity with this id")
  public WorkDispatchState state(@PathParam("qualifiedId") String qualifiedId) {
    WorkEntity entity = ids.resolve(qualifiedId); // 404 first
    if (!platformWide() && !AgentAccess.coversProject(identity, entity.projectId)) {
      throw new DomainException(
          403, "This token may read the dispatch state of its own project's items only.");
    }
    return new WorkDispatchState(doors.state(entity.id));
  }

  /**
   * The press's refusal of {@code qits:desk-admin} alone (qits-3459): the role opens the door for the
   * delivery desk's token, which always carries {@code qits:desk} beside it and is bound by {@link
   * EntityDispatch}'s desk refusals. A caller holding a wider role is judged by that role.
   */
  private void refuseDeskAdminAlone() {
    if (identity.hasRole(AgentAccess.DESK_ADMIN_ROLE)
        && !identity.hasRole(AgentAccess.DESK_ROLE)
        && !platformWide()) {
      throw new DomainException(
          403, "qits:desk-admin dispatches only beside qits:desk, as its project's delivery desk.");
    }
  }

  /** {@code qits:admin}, {@code qits:admin-agent} or {@code qits:system}: every project's. */
  private boolean platformWide() {
    return identity.hasRole(AgentAccess.ADMIN_ROLE)
        || identity.hasRole(AgentAccess.ADMIN_AGENT_ROLE)
        || identity.hasRole(AgentAccess.SYSTEM_ROLE);
  }
}
