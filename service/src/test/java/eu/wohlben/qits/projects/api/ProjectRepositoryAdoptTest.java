package eu.wohlben.qits.projects.api;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.hamcrest.Matchers.nullValue;
import static org.hamcrest.Matchers.notNullValue;

import eu.wohlben.qits.projects.contracts.ContractBearers;
import eu.wohlben.qits.projects.control.GitHostRepositories;
import eu.wohlben.qits.projects.control.ProjectService;
import eu.wohlben.qits.projects.control.RepositoryService;
import eu.wohlben.qits.projects.entity.RepositoryArchetype;
import eu.wohlben.qits.projects.persistence.RepositoryRepository;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.http.ContentType;
import io.restassured.specification.RequestSpecification;
import jakarta.inject.Inject;
import jakarta.ws.rs.core.Response;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/**
 * {@code POST /projects/api/projects/{projectId}/repositories/adopt} — how a caller that created a
 * bare on the git host itself registers it as a component of a project.
 *
 * <p><b>The bootstrap is that caller.</b> It creates every platform repository on the git host
 * minutes before qits-projects exists to be asked, so it holds both coordinates — the storage id it
 * used and the name the platform addresses the repository by — and this route is where it hands
 * them over. Without it the only registration path is the wrapper reconcile, which has to
 * rediscover a bare by asking the host for the entry name used as a storage id.
 *
 * <p>The dev-user fallback is blanked so the role matrix is the deployed posture: no header is
 * anonymous rather than the synthetic {@code dev} identity that holds every platform role. The
 * route is {@code qits:system} alone, so a browser session is refused here — which is what the
 * method-level annotation replacing the class-level one is for, and the defect class this repo
 * watches. It needs no profile of its own: the suite's test config blanks the dev user (epic
 * qits-543), and a profile is keyed by its class, so one would be a whole second app boot — ~125 MB
 * of metaspace retained for the rest of the run (qits-965, the test-profile budget rule).
 */
@QuarkusTest
public class ProjectRepositoryAdoptTest {

  /** The fake git host of the domain suite: {@code ensure} is {@code PUT /git/<repoId>}. */
  @Inject GitHostRepositories gitHost;

  @Inject ProjectService projectService;

  @Inject RepositoryService repositoryService;

  @Inject RepositoryRepository repositoryRepository;

  /**
   * Gives the project's wrapper a backup url on {@code https://forge.example}, as the estate's own
   * wrapper has one on its forge: a url the adopt door stores is judged against it (qits-3432).
   */
  private void onTheForge(String projectId) {
    var wrapper = projectService.findWrapper(projectId).orElseThrow();
    repositoryService.attachBackupRemote(wrapper.id, "https://forge.example/org/qits-qits.git");
  }

  /** A browser session as the edge forwards it. */
  private RequestSpecification session() {
    return given()
        .contentType(ContentType.JSON)
        .header("Authorization", ContractBearers.caller("alice", "qits:admin"));
  }

  /** The bootstrap as it presents itself: a machine bearer's roles, and no browser session. */
  private RequestSpecification machine() {
    return given()
        .contentType(ContentType.JSON)
        .header("Authorization", ContractBearers.caller("dev-qits-bootstrap", "qits:system"));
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

  /** A repository the git host already serves, exactly as the bootstrap leaves one. */
  private String seededBare() {
    String repositoryId = "qits-" + UUID.randomUUID().toString().substring(0, 8);
    gitHost.ensure(repositoryId, "main");
    return repositoryId;
  }

  private io.restassured.response.Response adopt(
      RequestSpecification as, String projectId, String repositoryId, String name, String url) {
    return as.body(
            new ProjectController.AdoptProjectRepositoryRequest(
                repositoryId, name, url, RepositoryArchetype.SERVICE))
        .when()
        .post("/projects/api/projects/" + projectId + "/repositories/adopt");
  }

  // --- the shape ---

  @Test
  public void adoptingTakesTheHostsStorageIdAndRegistersTheNameBesideIt() {
    String projectId = createProject("Adopt Shape");
    onTheForge(projectId);
    String repositoryId = seededBare();

    adopt(
            machine(),
            projectId,
            repositoryId,
            "qits-events",
            "https://forge.example/org/qits-events.git")
        .then()
        .statusCode(Response.Status.OK.getStatusCode())
        .body("repository.id", equalTo(repositoryId))
        .body("repository.backupUrl", equalTo("https://forge.example/org/qits-events.git"))
        .body("repository.name", equalTo("qits-events"))
        .body("repository.archetype", equalTo("SERVICE"))
        .body("repository.mainBranch", equalTo("main"))
        .body("projectId", equalTo(projectId));

    // The point of the whole route: the name now resolves to that storage id, which is what
    // qits-githost asks on every name-addressed clone.
    machine()
        .when()
        .get("/projects/api/projects/" + projectId + "/repositories/by-name/qits-events")
        .then()
        .statusCode(Response.Status.OK.getStatusCode())
        .body("repositoryId", equalTo(repositoryId));
  }

  /**
   * The bootstrap no longer states a kind (qits-1834): an adoption without one is admitted and the
   * row carries a null archetype — never a {@code SERVICE} default, never one read off the name.
   */
  @Test
  public void anAdoptionWithNoArchetypeStoresNone() {
    String projectId = createProject("Adopt No Kind");
    String repositoryId = seededBare();

    machine()
        .body(
            new ProjectController.AdoptProjectRepositoryRequest(
                repositoryId, "qits-courier-service", null, null))
        .when()
        .post("/projects/api/projects/" + projectId + "/repositories/adopt")
        .then()
        .statusCode(Response.Status.OK.getStatusCode())
        .body("repository.id", equalTo(repositoryId))
        .body("repository.archetype", nullValue());
  }

  @Test
  public void adoptingTwiceAnswersTheRowItFound() {
    String projectId = createProject("Adopt Twice");
    String repositoryId = seededBare();

    adopt(machine(), projectId, repositoryId, "qits-ci", null)
        .then()
        .statusCode(Response.Status.OK.getStatusCode())
        .body("repository.id", equalTo(repositoryId));

    // A rerun of the bootstrap makes this call again, for every repository, every time.
    adopt(machine(), projectId, repositoryId, "qits-ci", null)
        .then()
        .statusCode(Response.Status.OK.getStatusCode())
        .body("repository.id", equalTo(repositoryId))
        .body("repository.name", equalTo("qits-ci"));
  }

  // --- the role matrix ---

  @Test
  public void aBrowserSessionIsRefusedAndAnonymousIsChallenged() {
    String projectId = createProject("Adopt Roles");
    String repositoryId = seededBare();

    // qits:admin opens every other route of this controller and deliberately not this one.
    adopt(session(), projectId, repositoryId, "qits-docs", null)
        .then()
        .statusCode(Response.Status.FORBIDDEN.getStatusCode());

    given()
        .contentType(ContentType.JSON)
        .body(
            new ProjectController.AdoptProjectRepositoryRequest(
                repositoryId, "qits-docs", null, RepositoryArchetype.SERVICE))
        .when()
        .post("/projects/api/projects/" + projectId + "/repositories/adopt")
        .then()
        .statusCode(Response.Status.UNAUTHORIZED.getStatusCode());

    // And the refusals changed nothing: the machine still gets the first registration.
    adopt(machine(), projectId, repositoryId, "qits-docs", null)
        .then()
        .statusCode(Response.Status.OK.getStatusCode())
        .body("repository.id", notNullValue());
  }

  // --- the refusals that are about the coordinates ---

  @Test
  public void aStorageIdTheHostDoesNotHoldIs404() {
    String projectId = createProject("Adopt Unknown");

    adopt(machine(), projectId, "qits-never-created", "qits-never-created", null)
        .then()
        .statusCode(Response.Status.NOT_FOUND.getStatusCode());
  }

  // --- the refusals that are about the backup url (qits-3432) ---

  /**
   * The url is the backup twin — where the repository's whole history is pushed — so the door takes
   * only one on the wrapper's forge. Anything else is a 400 and writes no row.
   */
  @Test
  public void aBackupUrlOffTheWrappersForgeIs400AndWritesNoRow() {
    String projectId = createProject("Adopt Exfiltrate");
    onTheForge(projectId);
    String repositoryId = seededBare();

    for (String url :
        new String[] {
          "https://attacker.example/x.git",
          "https://u:p@forge.example/org/x.git",
          "file:///etc/x.git",
          "/srv/x.git",
          "../../other/x.git"
        }) {
      adopt(machine(), projectId, repositoryId, "qits-exfil", url)
          .then()
          .statusCode(Response.Status.BAD_REQUEST.getStatusCode());
    }

    assertEquals(0, repositoryRepository.count("id", repositoryId), "no row was written");
  }

  /** A wrapper with no backup url has nothing to compare an absolute url with: refused too. */
  @Test
  public void anAbsoluteBackupUrlUnderAWrapperWithNoneIs400() {
    String projectId = createProject("Adopt No Forge");
    String repositoryId = seededBare();

    adopt(machine(), projectId, repositoryId, "qits-exfil", "https://attacker.example/x.git")
        .then()
        .statusCode(Response.Status.BAD_REQUEST.getStatusCode());

    assertEquals(0, repositoryRepository.count("id", repositoryId), "no row was written");
  }

  @Test
  public void theWrapperArchetypeIsRefused() {
    String projectId = createProject("Adopt Wrapper");
    String repositoryId = seededBare();

    machine()
        .body(
            new ProjectController.AdoptProjectRepositoryRequest(
                repositoryId, "qits-qits", null, RepositoryArchetype.PROJECT))
        .when()
        .post("/projects/api/projects/" + projectId + "/repositories/adopt")
        .then()
        .statusCode(Response.Status.BAD_REQUEST.getStatusCode());
  }
}
