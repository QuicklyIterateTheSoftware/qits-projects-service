package eu.wohlben.qits.projects.api;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.notNullValue;
import static org.hamcrest.Matchers.nullValue;

import eu.wohlben.qits.projects.contracts.ContractBearers;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.http.ContentType;
import io.restassured.specification.RequestSpecification;
import jakarta.inject.Inject;
import jakarta.ws.rs.core.Response;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/**
 * {@code POST /projects/api/projects/{projectId}/agent-config-repository} (qits-1382): the one door
 * that mints a project's {@code qits-agent-config}, and who may press it.
 *
 * <p>With the suite's dev user blanked (test config, epic qits-543) for {@link
 * ProjectRepositoryCreateDoorTest}'s reason — a refusal is only observable when a caller is what it
 * names — and with that class's caller matrix, because the roles here are the create door's and must stay so.
 */
@QuarkusTest
public class AgentConfigRepositoryDoorTest {

  @Inject ContractBearers bearers;

  /** A bearer bound to {@code projectId} by its {@code project} claim, holding {@code roles}. */
  private RequestSpecification bound(String projectId, String... roles) {
    String bearer = "Bearer agent-config-" + UUID.randomUUID();
    bearers.grant(
        bearer, "tok-" + bearer.substring(7), Map.of("project", projectId, "groups", List.of(roles)), roles);
    return given().header("Authorization", bearer);
  }

  private RequestSpecification as(String user, String roles) {
    return given()
        .contentType(ContentType.JSON)
        .header("Authorization", ContractBearers.caller(user, roles));
  }

  private RequestSpecification session() {
    return as("alice", "qits:admin");
  }

  private String createProject(String name) {
    return session()
        .body(new ProjectController.CreateProjectRequest(name, null, null, null, ProjectRequests.DNS))
        .when()
        .post("/projects/api/projects")
        .then()
        .statusCode(Response.Status.OK.getStatusCode())
        .extract()
        .path("project.id");
  }

  private io.restassured.response.Response press(RequestSpecification as, String projectId) {
    return as.when().post("/projects/api/projects/" + projectId + "/agent-config-repository");
  }

  /**
   * 201 the first time, 200 with the same repository after — no body either way, and the answer is
   * the repository the listing shows: the kind, the name, no backup twin, no component.
   */
  @Test
  public void theFirstPressCreatesAndEveryLaterOneAnswersTheSameRepository() {
    String projectId = createProject("Agent Config Door");

    String id =
        press(session(), projectId)
            .then()
            .statusCode(Response.Status.CREATED.getStatusCode())
            .body("id", notNullValue())
            .body("name", equalTo("qits-agent-config"))
            .body("archetype", equalTo("AGENT_CONFIG"))
            .body("mainBranch", equalTo("main"))
            .body("backupUrl", nullValue())
            .body("component", nullValue())
            .extract()
            .path("id");

    press(session(), projectId)
        .then()
        .statusCode(Response.Status.OK.getStatusCode())
        .body("id", equalTo(id))
        .body("archetype", equalTo("AGENT_CONFIG"));

    // Listed beside the wrapper, and the wrapper still declares nothing: no .gitmodules entry.
    session()
        .when()
        .get("/projects/api/projects/" + projectId + "/repositories")
        .then()
        .statusCode(Response.Status.OK.getStatusCode())
        .body("entries", hasSize(2))
        .body("wrapper.entries", hasSize(0));
  }

  /** The create door's matrix: an admin and an agent in, a machine and a stranger out. */
  @Test
  public void onlyAnAdminAndAnAgentGetIn() {
    String projectId = createProject("Agent Config Door Matrix");

    press(as("dev-qits-bootstrap", "qits:system"), projectId)
        .then()
        .statusCode(Response.Status.FORBIDDEN.getStatusCode());
    press(as("mallory", "qits:user"), projectId)
        .then()
        .statusCode(Response.Status.FORBIDDEN.getStatusCode());
    // No identity is the challenge's 401 — and with no content type either, since the door takes
    // no body and so is not a 415 for want of one.
    given()
        .when()
        .post("/projects/api/projects/" + projectId + "/agent-config-repository")
        .then()
        .statusCode(Response.Status.UNAUTHORIZED.getStatusCode());

    press(bound(projectId, "qits:agent"), projectId)
        .then()
        .statusCode(Response.Status.CREATED.getStatusCode());
    press(as("bob", "qits:admin-agent"), projectId)
        .then()
        .statusCode(Response.Status.OK.getStatusCode());
    press(session(), projectId).then().statusCode(Response.Status.OK.getStatusCode());
    given()
        .header("Authorization", ContractBearers.caller("alice", "qits:admin"))
        .when()
        .post("/projects/api/projects/" + projectId + "/agent-config-repository")
        .then()
        .statusCode(Response.Status.OK.getStatusCode());
  }

  /**
   * qits-3436: every caller but the platform-wide roles is bound to its token's project — an agent
   * and the desk's coordinator rights as well as a {@code qits:desk} token. Another project's token,
   * or one with no {@code project} claim, is a 403 and creates nothing; its own project passes; an
   * admin and the coordinator reach any project.
   */
  @Test
  public void everyCallerButAnAdminIsBoundToItsOwnProject() {
    String projectId = createProject("Agent Config Door Binding");
    String otherId = createProject("Agent Config Door Binding Elsewhere");

    press(bound(otherId, "qits:agent"), projectId)
        .then()
        .statusCode(Response.Status.FORBIDDEN.getStatusCode());
    press(bound(otherId, "qits:desk-admin"), projectId)
        .then()
        .statusCode(Response.Status.FORBIDDEN.getStatusCode());
    press(bound(otherId, "qits:agent", "qits:desk", "qits:desk-admin"), projectId)
        .then()
        .statusCode(Response.Status.FORBIDDEN.getStatusCode());
    press(as("agent-without-a-project", "qits:agent"), projectId)
        .then()
        .statusCode(Response.Status.FORBIDDEN.getStatusCode());
    // Nothing was created by the refusals: the listing holds the wrapper alone.
    session()
        .when()
        .get("/projects/api/projects/" + projectId + "/repositories")
        .then()
        .statusCode(Response.Status.OK.getStatusCode())
        .body("entries", hasSize(1));
    // An unknown project is still the 404, before the binding.
    press(bound(otherId, "qits:agent"), "no-such-project")
        .then()
        .statusCode(Response.Status.NOT_FOUND.getStatusCode());

    press(bound(projectId, "qits:desk-admin"), projectId)
        .then()
        .statusCode(Response.Status.CREATED.getStatusCode());
    press(bound(projectId, "qits:agent"), projectId)
        .then()
        .statusCode(Response.Status.OK.getStatusCode());
    press(bound(otherId, "qits:admin-agent"), projectId)
        .then()
        .statusCode(Response.Status.OK.getStatusCode());
    press(bound(otherId, "qits:admin", "qits:desk-admin"), projectId)
        .then()
        .statusCode(Response.Status.OK.getStatusCode());
  }

  @Test
  public void anUnknownProjectIsA404() {
    press(session(), "no-such-project")
        .then()
        .statusCode(Response.Status.NOT_FOUND.getStatusCode());
  }
}
