package eu.wohlben.qits.entities.api;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasSize;

import eu.wohlben.qits.projects.contracts.ContractBearers;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.RestAssured;
import io.restassured.builder.RequestSpecBuilder;
import io.restassured.http.ContentType;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * {@code POST /projects/api/work/{id}/blocked} from a platform service (qits-3007): qits-workspaces
 * blocks the item of an agent whose workspace keeps failing to provision, with its machine bearer
 * ({@code qits:system}). {@code EntityBlockApiTest} runs as one {@code @TestSecurity} admin, which
 * cannot show a role being admitted, so this class names each caller in {@code Authorization}
 * ({@link ContractBearers#caller}), as {@code ReleaseRequestApprovalDoorTest} does.
 */
@QuarkusTest
class EntityBlockSystemCallerTest {

  private static final String ADMIN = ContractBearers.caller("dev", "qits:admin");

  /** A REPORTED ticket (its refinement phase is running), made by an admin. */
  private static String reportedTicket() {
    RestAssured.requestSpecification =
        new RequestSpecBuilder().addHeader("Authorization", ADMIN).build();
    try {
      return EntityFixtures.ticket(EntityFixtures.project("Block By System").id());
    } finally {
      RestAssured.requestSpecification = null;
    }
  }

  private static io.restassured.response.ValidatableResponse block(String id, String caller) {
    return given()
        .header("Authorization", caller)
        .contentType(ContentType.JSON)
        .body(Map.of("blocked", true, "reason", "3 workspaces in a row did not come up"))
        .when()
        .post("/projects/api/work/" + id + "/blocked")
        .then();
  }

  @Test
  void aPlatformServiceBlocksAndItsReasonLandsOnTheThread() {
    String ticket = reportedTicket();

    block(ticket, ContractBearers.caller("qits-workspaces", "qits:system"))
        .statusCode(200)
        .body("block.blocked", equalTo(true));

    given()
        .header("Authorization", ADMIN)
        .get("/projects/api/work/" + ticket)
        .then()
        .statusCode(200)
        .body("blocked", equalTo(true));
    given()
        .header("Authorization", ADMIN)
        .get("/projects/api/work/" + ticket + "/comments")
        .then()
        .statusCode(200)
        .body("entries", hasSize(1))
        .body(
            "entries[0].comment.body", equalTo("Blocked: 3 workspaces in a row did not come up"));
  }

  /** The door is not open to anybody: a caller holding no platform role is refused. */
  @Test
  void aCallerWithNoRoleIsRefused() {
    String ticket = reportedTicket();

    block(ticket, ContractBearers.caller("nobody")).statusCode(403);
  }
}
