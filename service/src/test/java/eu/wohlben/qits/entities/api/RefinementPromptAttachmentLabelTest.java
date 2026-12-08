package eu.wohlben.qits.entities.api;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasSize;

import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.security.TestSecurity;
import io.restassured.http.ContentType;
import io.restassured.response.ValidatableResponse;
import java.util.HashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * A prompt image carries a label (qits-3441): the column is not null, and an add or a replace
 * without one used to reach it and answer a 500. Both are a 400 now, before anything is stored or
 * changed; a blank label is refused the same way.
 */
@QuarkusTest
@TestSecurity(user = "dev", roles = "qits:admin")
class RefinementPromptAttachmentLabelTest {

  private static final String PNG =
      "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mNk+M9QDwADhgGAWjR9awAAAABJRU5ErkJggg==";

  private static ValidatableResponse send(String method, String path, Object body) {
    return given().contentType(ContentType.JSON).body(body).when().request(method, path).then();
  }

  /** The image body, its label left out when {@code label} is null. */
  private static Map<String, Object> image(String label) {
    Map<String, Object> body = new HashMap<>();
    if (label != null) {
      body.put("label", label);
    }
    body.put("source", "PASTE");
    body.put("dataBase64", PNG);
    return body;
  }

  private static String attachments(String name) {
    EntityFixtures.Project project = EntityFixtures.project(name);
    String ticket = EntityFixtures.ticket(project.id());
    Number room =
        given()
            .contentType(ContentType.JSON)
            .when()
            .post("/projects/api/work/" + EntityFixtures.qualifiedId(ticket) + "/refinement")
            .then()
            .statusCode(200)
            .extract()
            .path("refinement.id");
    return "/projects/api/refinements/" + room.longValue() + "/prompt-attachments";
  }

  @Test
  void anImageAddedWithoutALabelIsRefused() {
    String attachments = attachments("Attachment label add");

    for (String label : new String[] {null, "", "  "}) {
      send("POST", attachments, image(label))
          .statusCode(400)
          .body("message", equalTo("The attachment carries no label."));
    }
    given().when().get(attachments).then().statusCode(200).body("attachments", hasSize(0));
  }

  @Test
  void anImageReplacedWithoutALabelIsRefusedAndKept() {
    String attachments = attachments("Attachment label replace");
    String id = send("POST", attachments, image("Pasted")).statusCode(201).extract().path("id");

    for (String label : new String[] {null, " "}) {
      send("PUT", attachments + "/" + id, image(label))
          .statusCode(400)
          .body("message", equalTo("The attachment carries no label."));
    }
    given()
        .when()
        .get(attachments)
        .then()
        .statusCode(200)
        .body("attachments", hasSize(1))
        .body("attachments[0].label", equalTo("Pasted"));
  }
}
