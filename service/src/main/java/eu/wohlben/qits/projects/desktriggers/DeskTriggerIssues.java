package eu.wohlben.qits.projects.desktriggers;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import eu.wohlben.qits.entities.control.TransitionedEntity;
import eu.wohlben.qits.entities.api.WorkEntityDoors;
import eu.wohlben.qits.entities.entity.EntityStatus;
import eu.wohlben.qits.entities.entity.WorkEntity;
import eu.wohlben.qits.projects.entitieshost.EntityIdResolver;
import eu.wohlben.qits.projects.security.AgentAccess;
import io.quarkus.security.identity.SecurityIdentity;
import io.quarkus.security.runtime.QuarkusPrincipal;
import io.quarkus.security.runtime.QuarkusSecurityIdentity;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

/**
 * <b>The issue an undelivered desk trigger raises</b> (qits-2839), filed and resolved the way
 * qits-deployments files a held deploy's (qits-2803): as a platform service, {@code qits:system},
 * through the same work doors ({@link WorkEntityDoors#create}, {@link WorkEntityDoors#move}) and so
 * with the same rules — an ISSUE, a description of at most {@value #DESCRIPTION_LIMIT} characters,
 * and a one-line reason on RESOLVED. qits-projects is that service here, so it calls the doors in
 * process with an identity of its own ({@link #SELF}) rather than over HTTP.
 *
 * <p>Every method may throw: the sweep records nothing it was not told succeeded, and tries again on
 * its next pass.
 */
@ApplicationScoped
public class DeskTriggerIssues {

  /** qits-projects' limit on an issue's description ({@code Archetypes.ISSUE_DESCRIPTION_LIMIT}). */
  static final int DESCRIPTION_LIMIT = 280;

  /** Who files and resolves: the name the audit and the thread show. */
  static final String PRINCIPAL = "qits-projects";

  private static final SecurityIdentity SELF =
      QuarkusSecurityIdentity.builder()
          .setPrincipal(new QuarkusPrincipal(PRINCIPAL))
          .addRole(AgentAccess.SYSTEM_ROLE)
          .build();

  @Inject WorkEntityDoors doors;

  @Inject EntityIdResolver ids;

  @Inject ObjectMapper json;

  /** Files an OPEN issue in {@code projectId} and answers its qualified id. */
  public String open(String projectId, String title, String description) {
    ObjectNode body = json.createObjectNode();
    body.put("archetype", "ISSUE");
    body.put("project", projectId);
    body.put("title", title);
    body.put("description", clip(description));
    TransitionedEntity created = doors.create(SELF, body);
    return created.qualifiedId();
  }

  /** Whether the issue is still OPEN; false once anybody resolved it or made it obsolete. */
  public boolean isOpen(String qualifiedId) {
    WorkEntity row = ids.resolve(qualifiedId);
    return EntityStatus.OPEN.name().equals(row.status);
  }

  /** Resolves the issue with a one-line {@code reason}. */
  public void resolve(String qualifiedId, String reason) {
    WorkEntity row = ids.resolve(qualifiedId);
    doors.move(SELF, row, EntityStatus.RESOLVED.name(), null, null, oneLine(reason));
  }

  static String clip(String text) {
    return text.length() <= DESCRIPTION_LIMIT ? text : text.substring(0, DESCRIPTION_LIMIT - 1) + "…";
  }

  private static String oneLine(String text) {
    return text.replaceAll("\\s*\\R\\s*", " ").trim();
  }
}
