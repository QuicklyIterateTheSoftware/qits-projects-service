package eu.wohlben.qits.entities.api;

import static eu.wohlben.qits.entities.api.WorkRequests.map;
import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasItem;
import static org.hamcrest.Matchers.notNullValue;
import static org.hamcrest.Matchers.nullValue;

import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.security.TestSecurity;
import io.restassured.http.ContentType;
import io.restassured.response.ValidatableResponse;
import java.util.Collections;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * An epic, its features and their tasks over the {@code /work} family (qits-976 ported this from
 * the per-archetype {@code EpicApiTest}): the create of each, the read, the whole-row edit, the
 * history, and the delete that cascades down the tree while the history outlives it.
 *
 * <p>The round trip names its caller with {@code @TestSecurity}, as the suite it was ported from
 * did: it is about the epic/feature/task tree, and naming the caller directly keeps it independent
 * of how the identity arrives. {@code WorkAuditIdentityTest} is what exercises the real header path.
 * The annotation names the role as well as the user, because it replaces the mechanism's identity
 * wholesale: a caller named with no role would be refused by the routes' {@code @RolesAllowed}.
 */
@QuarkusTest
@TestSecurity(user = "dev", roles = "qits:admin")
class WorkEpicApiTest {

  private static final String WORK = "/projects/api/work/";

  private static ValidatableResponse create(Map<String, Object> body) {
    return given().contentType(ContentType.JSON).body(body).when().post("/projects/api/work").then();
  }

  @Test
  @TestSecurity(user = "dev", roles = "qits:admin")
  void anEpicItsFeatureAndItsTaskLiveAndDieTogether() {
    EntityFixtures.Project project = EntityFixtures.project("Epics Project");
    String repository = EntityFixtures.repository(project.id());

    String epic =
        create(
                map(
                    "archetype", "EPIC",
                    "project", project.id(),
                    "title", "Planning domain",
                    "description", "The spine"))
            .statusCode(201)
            .body("id", notNullValue())
            .body("projectId", equalTo(project.id()))
            .body("title", equalTo("Planning domain"))
            .body("slug", equalTo("planning-domain"))
            // A new epic is a draft, with no successor — the lifecycle's starting point.
            .body("status", equalTo("REPORTED"))
            .body("supersededBy", nullValue())
            .extract()
            .path("id");

    given()
        .when()
        .get(WORK + epic)
        .then()
        .statusCode(200)
        .body("id", equalTo(epic))
        .body("slug", equalTo("planning-domain"));
    given()
        .queryParam("archetype", "EPIC")
        .when()
        .get("/projects/api/projects/" + project.id() + "/work")
        .then()
        .statusCode(200)
        .body("entities.id", hasItem(epic));

    restate(epic, "Planning domain v2", "Longer").statusCode(200);
    given()
        .when()
        .get(WORK + epic)
        .then()
        .statusCode(200)
        .body("title", equalTo("Planning domain v2"))
        .body("description", equalTo("Longer"))
        // The slug names a branch, so a rename never touches it.
        .body("slug", equalTo("planning-domain"));

    String feature =
        create(map("archetype", "FEATURE", "parent", epic, "title", "Feature A"))
            .statusCode(201)
            .body("parent", equalTo(epic))
            .body("slug", equalTo("feature-a"))
            .extract()
            .path("id");
    String task =
        create(
                map(
                    "archetype", "TASK",
                    "parent", feature,
                    "repositoryId", repository,
                    "title", "Task 1"))
            .statusCode(201)
            .body("repositoryId", equalTo(repository))
            .body("parent", equalTo(feature))
            .body("slug", equalTo("task-1"))
            .extract()
            .path("id");

    given().when().get(WORK + feature).then().statusCode(200).body("slug", equalTo("feature-a"));
    given().when().get(WORK + task).then().statusCode(200).body("slug", equalTo("task-1"));

    // The epic's history is its subtree's, every write stamped with the caller.
    given()
        .when()
        .get(WORK + epic + "/audit")
        .then()
        .statusCode(200)
        .body("entries.operation", hasItem("CREATE"))
        .body("entries.operation", hasItem("UPDATE"))
        .body("entries.changedBy", hasItem("dev"))
        .body("entries.entityId", hasItem(task));

    // The delete cascades to the features and their tasks.
    given().when().delete(WORK + epic).then().statusCode(200).body("success", equalTo(true));
    given().when().get(WORK + epic).then().statusCode(404);
    given().when().get(WORK + feature).then().statusCode(404);
    given().when().get(WORK + task).then().statusCode(404);

    // The history survives the delete (read by the epic's UUID) and carries the DELETE rows.
    given()
        .when()
        .get(WORK + epic + "/audit")
        .then()
        .statusCode(200)
        .body("entries.operation", hasItem("DELETE"))
        .body("entries.entityId", hasItem(task));
  }

  @Test
  void aTaskCannotBindARepositoryOfAnotherProject() {
    EntityFixtures.Project projectA = EntityFixtures.project("Epics Project");
    EntityFixtures.Project projectB = EntityFixtures.project("Epics Project");
    String repositoryInB = EntityFixtures.repository(projectB.id());
    String feature = WorkRequests.feature(WorkRequests.epic(projectA.id(), "E"), "F");

    // The repository exists, but in projectB, not the epic's projectA.
    create(
            map(
                "archetype", "TASK",
                "parent", feature,
                "repositoryId", repositoryInB,
                "title", "T"))
        .statusCode(400);
  }

  /**
   * The repository rule of create and PATCH holds on the whole-row doors too (qits-3422): a PUT or a
   * transition naming another project's repository is a 400, an unknown one a 404, and nothing is
   * written. The repository the task already names, restated, is not asked again.
   */
  @Test
  void aReplaceOrTransitionCannotBindARepositoryOfAnotherProject() {
    EntityFixtures.Project projectA = EntityFixtures.project("Epics Project");
    EntityFixtures.Project projectB = EntityFixtures.project("Epics Project");
    String repositoryInA = EntityFixtures.repository(projectA.id());
    String repositoryInB = EntityFixtures.repository(projectB.id());
    String feature = WorkRequests.feature(WorkRequests.epic(projectA.id(), "E"), "F");
    String task = EntityFixtures.task(feature, repositoryInA);
    String foreign = "Repository " + repositoryInB + " is not in this entity's project";

    replace(task, taskRow(feature, repositoryInB))
        .statusCode(400)
        .body("message", org.hamcrest.Matchers.containsString(foreign));
    replace(task, taskRow(feature, "no-such-repo"))
        .statusCode(404)
        .body("message", org.hamcrest.Matchers.containsString("Repository not found: no-such-repo"));
    transition(task, taskRow(feature, repositoryInB))
        .statusCode(400)
        .body("message", org.hamcrest.Matchers.containsString(foreign));
    transition(task, taskRow(feature, "no-such-repo")).statusCode(404);
    given().when().get(WORK + task).then().statusCode(200).body("repositoryId", equalTo(repositoryInA));

    // A feature has no repository: that is the body's 400, never a lookup's 404.
    Map<String, Object> featureRow = taskRow(WorkRequests.epic(projectA.id(), "E2"), "no-such-repo");
    featureRow.put("archetype", "FEATURE");
    replace(feature, featureRow).statusCode(400);

    // Restating the repository the task holds is written, through both doors.
    replace(task, taskRow(feature, repositoryInA))
        .statusCode(200)
        .body("repositoryId", equalTo(repositoryInA));
    transition(task, taskRow(feature, repositoryInA))
        .statusCode(200)
        .body(task + ".repositoryId", equalTo(repositoryInA));
  }

  /** A task's whole row as {@code PUT /work/{id}} and a transition entry take it, at REPORTED. */
  private static Map<String, Object> taskRow(String feature, String repositoryId) {
    Map<String, Object> row =
        new java.util.HashMap<>(
            map(
                "archetype", "TASK",
                "title", "The step",
                "status", "REPORTED",
                "membership", Collections.singletonMap("parent", feature)));
    row.put("repositoryId", repositoryId);
    return row;
  }

  private static ValidatableResponse replace(String id, Map<String, Object> row) {
    return given().contentType(ContentType.JSON).body(row).when().put(WORK + id).then();
  }

  private static ValidatableResponse transition(String id, Map<String, Object> row) {
    return given()
        .contentType(ContentType.JSON)
        .body(Collections.singletonMap(id, row))
        .when()
        .post(WORK + "transition")
        .then();
  }

  @Test
  void anEpicUnderAnUnknownProjectIsA404() {
    create(map("archetype", "EPIC", "project", "ghost", "title", "X")).statusCode(404);
  }

  @Test
  void aBlankEpicTitleIsA400() {
    EntityFixtures.Project project = EntityFixtures.project("Epics Project");
    create(map("archetype", "EPIC", "project", project.id(), "title", "  ")).statusCode(400);
  }

  @Test
  void aTaskNamingAnUnknownRepositoryIsA404() {
    EntityFixtures.Project project = EntityFixtures.project("Epics Project");
    String feature = WorkRequests.feature(WorkRequests.epic(project.id(), "E"), "F");

    create(
            map(
                "archetype", "TASK",
                "parent", feature,
                "repositoryId", "no-such-repo",
                "title", "T"))
        .statusCode(404);
  }

  @Test
  void aFeatureNeedingNothingThatExistsIsA400() {
    EntityFixtures.Project project = EntityFixtures.project("Epics Project");
    String epic = WorkRequests.epic(project.id(), "E");

    // The retired sibling edge (qits-1903) and a need naming nothing are both 400s.
    create(map("archetype", "FEATURE", "parent", epic, "title", "F", "dependsOn", "ghost-feature"))
        .statusCode(400)
        .body("message", org.hamcrest.Matchers.containsString(EntityWireProperties.DEPENDS_ON_RETIRED));
    create(
            map(
                "archetype",
                "FEATURE",
                "parent",
                epic,
                "title",
                "F",
                "needs",
                java.util.List.of(map("item", "ghost-feature", "status", "DONE"))))
        .statusCode(400)
        .body(
            org.hamcrest.Matchers.containsString(
                "needs[0].item ghost-feature is not a work item of this project"));
  }

  @Test
  void anEpicsHistoryIsNewestFirst() {
    EntityFixtures.Project project = EntityFixtures.project("Epics Project");
    String epic = WorkRequests.epic(project.id(), "E");
    restate(epic, "E2", null).statusCode(200);

    given()
        .when()
        .get(WORK + epic + "/audit")
        .then()
        .statusCode(200)
        .body("entries.operation", contains("UPDATE", "CREATE"));
  }

  /** An epic's words rewritten through {@code PUT /work/{id}}, the whole-row edit. */
  private static ValidatableResponse restate(String epic, String title, String description) {
    return given()
        .contentType(ContentType.JSON)
        .body(
            map(
                "archetype", "EPIC",
                "title", title,
                "description", description,
                "status", "REPORTED",
                "membership", Collections.singletonMap("parent", null)))
        .when()
        .put(WORK + epic)
        .then();
  }
}
