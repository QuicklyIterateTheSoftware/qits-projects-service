package eu.wohlben.qits.projects.bus;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import eu.wohlben.qits.entities.entity.Archetype;
import eu.wohlben.qits.entities.entity.WorkEntity;
import eu.wohlben.qits.eventstream.control.EventEnvelope;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/**
 * The wire contract of {@link EntityCreated} (qits-2976), and how {@link EntityCreatedAnnouncer}
 * maps a created row onto it. A consumer — the landing app's desk badge — decodes the payload into
 * a record of its own, so a renamed field here is a change over there.
 */
public class EntityCreatedContractTest {

  private static final ObjectMapper MAPPER = new ObjectMapper();

  private static final Instant AT = Instant.parse("2026-12-05T07:00:00Z");

  private static WorkEntity issue() {
    WorkEntity row = new WorkEntity();
    row.id = "e-1";
    row.projectId = "p-1";
    row.archetype = Archetype.ISSUE;
    row.number = 2976L;
    row.title = "Needs a person";
    row.status = "OPEN";
    row.createdAt = AT;
    return row;
  }

  private static EntityCreated event() {
    return new EntityCreated(
        UUID.fromString("11111111-2222-3333-4444-555555555555"),
        "e-1",
        "e-1",
        "p-1",
        "ISSUE",
        2976L,
        "qits-2976",
        "Needs a person",
        "OPEN",
        "desk-of-p-1",
        "desk-of-p-1",
        AT);
  }

  @Test
  public void theSignatureIsEntityCreated() {
    assertEquals("EntityCreated", EventEnvelope.of(event()).name());
    assertEquals(AT, EventEnvelope.of(event()).occurredAt(), "occurredAt is createdAt");
  }

  @Test
  public void thePayloadCarriesTheseFields() throws Exception {
    JsonNode payload = MAPPER.readTree(EventEnvelope.of(event()).payload());
    for (String field :
        List.of(
            "entityId",
            "rootEntityId",
            "projectId",
            "archetype",
            "number",
            "qualifiedId",
            "title",
            "status",
            "changedBy",
            "changedByName",
            "createdAt")) {
      assertFalse(payload.path(field).isMissingNode(), field + " is on the wire");
    }
    assertEquals("p-1", payload.get("projectId").asText());
    assertEquals("ISSUE", payload.get("archetype").asText());
    assertEquals(2976L, payload.get("number").asLong());
    assertEquals("qits-2976", payload.get("qualifiedId").asText());
    assertEquals("OPEN", payload.get("status").asText());
  }

  @Test
  public void aCreatedRowMapsOntoTheEvent() {
    EntityCreated event =
        EntityCreatedAnnouncer.event(issue(), null, "desk-of-p-1", "qits-2976", null);
    assertEquals("e-1", event.entityId());
    assertEquals("e-1", event.rootEntityId(), "no root named: the row is its own");
    assertEquals("p-1", event.projectId());
    assertEquals("ISSUE", event.archetype());
    assertEquals(2976L, event.number());
    assertEquals("qits-2976", event.qualifiedId());
    assertEquals("Needs a person", event.title());
    assertEquals("OPEN", event.status());
    assertEquals("desk-of-p-1", event.changedBy());
    assertEquals(AT, event.createdAt());
    assertEquals(
        "epic-1",
        EntityCreatedAnnouncer.event(issue(), "epic-1", "ada", null, null).rootEntityId());
  }
}
