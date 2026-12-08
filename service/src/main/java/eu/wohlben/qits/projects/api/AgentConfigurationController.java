package eu.wohlben.qits.projects.api;

import eu.wohlben.qits.projects.control.AgentSurfaceConfigurationService;
import eu.wohlben.qits.projects.dto.AgentConfigurationReadoutDto;
import jakarta.annotation.security.RolesAllowed;
import jakarta.inject.Inject;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.core.MediaType;

/**
 * <b>The readout of the container's document</b>: the whole agent configuration a container is
 * created with, every surface, <b>with no credential value in it</b>.
 *
 * <p>One GET, one body, no parameters. qits-projects builds its own agent container's document in
 * process ({@code AgentSurfaceConfigurationService.documentForContainerSpec}), and nothing fetches
 * this door for the values: so it answers what an operator needs to check a configuration — every
 * surface, every attached external MCP server with its url, header name and whether its credential
 * is set — and never the credential itself.
 *
 * <p><b>Why no value, for anyone (qits-3435).</b> The door admits {@code qits:agent} beside the
 * operator and peer roles, and it used to answer the container document itself, header values
 * resolved — so every agent token could read every MCP credential. The value now leaves this service
 * only inside a container spec. Narrowing the roles instead would have kept a door whose answer is a
 * secret; a readout that carries none is safe to whoever may read the configuration. A caller that
 * one day needs the resolved document over HTTP gets a door of its own, scoped to that caller's
 * role, rather than this one reopened.
 *
 * <p><b>A snapshot, not a subscription.</b> A container keeps what it was born with for its whole
 * life, and an edit reaches the next container.
 *
 * <p>Beside {@link AgentContainerController} and {@link AgentSurfaceConfigurationController} — the
 * three are the same subject from three sides: stand the container up, decide what it runs, read
 * back what it would be handed.
 */
@Path("/agent-configuration")
@Produces(MediaType.APPLICATION_JSON)
@RolesAllowed({"qits:admin", "qits:admin-agent", "qits:desk-admin", "qits:system", "qits:agent"})
public class AgentConfigurationController {

  @Inject AgentSurfaceConfigurationService surfaces;

  /** Every surface as of now, each external server's credential reported as set or not. */
  @GET
  public AgentConfigurationReadoutDto document() {
    return surfaces.readout();
  }
}
