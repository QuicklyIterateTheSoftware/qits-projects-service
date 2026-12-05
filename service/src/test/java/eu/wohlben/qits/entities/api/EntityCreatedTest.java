package eu.wohlben.qits.entities.api;

import static io.restassured.RestAssured.given;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import eu.wohlben.qits.entities.control.EntityWrite;
import eu.wohlben.qits.entities.control.WorkEntityService;
import eu.wohlben.qits.entities.entity.Archetype;
import eu.wohlben.qits.entities.entity.WorkEntity;
import eu.wohlben.qits.projects.bus.EntityCreated;
import eu.wohlben.qits.projects.bus.RecordingEntityCreatedAnnouncer;
import eu.wohlben.qits.projects.entity.Project;
import eu.wohlben.qits.servicemock.idp.MockIdp;
import io.quarkus.narayana.jta.QuarkusTransaction;
import io.quarkus.test.common.WithTestResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.security.TestSecurity;
import io.restassured.http.ContentType;
import jakarta.inject.Inject;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * <b>A create is announced once, after the commit, from every create door</b> (qits-2976): {@code
 * WorkEntityService.create} tells the {@code CreationAnnouncer} port, so the REST door and a direct
 * call each publish exactly one {@link EntityCreated}, carrying what the landing app's desk badge
 * needs to re-read a project's open issues.
 *
 * <p>The tenant is on ({@link PersonGateIdpTenant}) because the issue is filed with the desk's
 * bearer, as a desk files one.
 */
@QuarkusTest
@TestSecurity(user = "dev", roles = "qits:admin")
@WithTestResource(PersonGateIdpTenant.class)
class EntityCreatedTest {

  @Inject WorkEntityService entities;
  @Inject RecordingEntityCreatedAnnouncer announced;

  private String projectId;

  @BeforeEach
  void seed() {
    projectId = "created-" + UUID.randomUUID().toString().substring(0, 8);
    QuarkusTransaction.requiringNew()
        .run(
            () -> {
              Project project = new Project();
              project.id = projectId;
              project.name = projectId;
              project.slug = projectId;
              project.persist();
            });
    announced.reset();
  }

  /** The project's desk, as {@code WorkIssueApiTest} files an issue. */
  private String deskSubject() {
    return "desk-of-" + projectId;
  }

  private String fileIssue() {
    String token =
        MockIdp.attach()
            .token()
            .subject(deskSubject())
            .audience("qits-platform")
            .groups("qits:agent", "qits:desk", "qits:desk-admin", "clients/" + deskSubject())
            .claim("context_kind", "desk-delivery")
            .claim("project", projectId)
            .mint();
    return given()
        .header("Authorization", "Bearer " + token)
        .contentType(ContentType.JSON)
        .body(
            Map.of(
                "archetype", "ISSUE",
                "project", projectId,
                "title", "Needs a person",
                "description", "qits-ci refuses the retry. A person must lift the lease."))
        .when()
        .post("/projects/api/work")
        .then()
        .statusCode(201)
        .extract()
        .path("id");
  }

  @Test
  void anIssueFiledAtTheDoorIsAnnouncedOnce() {
    String id = fileIssue();

    List<EntityCreated> events = announced.of(projectId);
    assertEquals(1, events.size(), "one create, one EntityCreated: " + events);
    EntityCreated event = events.get(0);
    WorkEntity row = QuarkusTransaction.requiringNew().call(() -> WorkEntity.findById(id));
    assertEquals(id, event.entityId());
    assertEquals(id, event.rootEntityId(), "an issue is its own root");
    assertEquals(projectId, event.projectId(), "the project's id, as every work-item event");
    assertEquals("ISSUE", event.archetype());
    assertEquals(row.number, event.number());
    assertEquals(projectId + "-" + row.number, event.qualifiedId());
    assertEquals("Needs a person", event.title());
    assertEquals(row.status, event.status());
    assertEquals("OPEN", event.status(), "an issue opens as it is filed");
    assertTrue(event.changedBy().contains(deskSubject()), event.changedBy());
    assertNotNull(event.eventId());
    assertEquals(row.createdAt, event.createdAt());
    assertEquals(event.createdAt(), event.occurredAt(), "occurredAt is createdAt");
  }

  @Test
  void aNodeNamesItsEpicAsItsRoot() {
    WorkEntity epic =
        entities
            .create(Archetype.EPIC, projectId, EntityWrite.epic("The plan", "why"), "ada")
            .entity();
    WorkEntity feature =
        entities
            .create(Archetype.FEATURE, epic.id, EntityWrite.feature("A piece", "what"), "ada")
            .entity();

    List<EntityCreated> events = announced.of(projectId);
    assertEquals(2, events.size(), "one per create: " + events);
    assertEquals(epic.id, events.get(0).entityId());
    assertEquals("EPIC", events.get(0).archetype());
    assertEquals("REPORTED", events.get(0).status());
    assertEquals(feature.id, events.get(1).entityId());
    assertEquals(epic.id, events.get(1).rootEntityId(), "a feature's root is its epic");
    assertEquals("FEATURE", events.get(1).archetype());
    assertEquals("ada", events.get(1).changedBy());
  }

  @Test
  void aRefusedCreateAnnouncesNothing() {
    try {
      entities.create(Archetype.ISSUE, projectId, EntityWrite.epic("", null), "ada");
    } catch (RuntimeException expected) {
      // refused: an issue states a title and a description
    }
    assertEquals(List.of(), announced.of(projectId));
  }
}
