package eu.wohlben.qits.projects.bus;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import eu.wohlben.qits.eventstream.QitsEvent;
import eu.wohlben.qits.eventstream.control.EventEnvelope;
import eu.wohlben.qits.projects.control.BranchDeliveryStep;
import eu.wohlben.qits.projects.control.ReleaseRequestStateAnnouncer;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * An event names its project by the slug (qits-2952, epic qits-2909), and keeps the id it was handed
 * when the slug cannot be had: every consumer reads {@code projectId} as either form, so a missing
 * slug costs the readable name, never the event.
 */
public class ProjectSlugsTest {

  private static final ObjectMapper MAPPER = new ObjectMapper();

  private static final Instant AT = Instant.parse("2026-12-05T09:00:00Z");

  private static final String ID = "8273c743-e0bb-4d93-90d4-391aa10d9151";

  private static final ProjectSlugs KNOWN = id -> Optional.ofNullable(Map.of(ID, "qits").get(id));

  private static final ProjectSlugs BROKEN =
      id -> {
        throw new IllegalStateException("the project table cannot be read");
      };

  @Test
  public void anIdIsAnsweredWithItsSlug() {
    assertEquals("qits", KNOWN.orId(ID));
  }

  @Test
  public void anIdWithNoSlugOrAFailedReadIsKeptAsItIs() {
    assertEquals("p-unknown", KNOWN.orId("p-unknown"));
    assertEquals(ID, BROKEN.orId(ID), "a failed read never throws into the announcer");
    assertEquals(ID, ProjectSlugs.NONE.orId(ID));
    assertNull(KNOWN.orId(null));
  }

  @Test
  public void aReleaseRequestStateChangeNamesItsProjectBySlug() throws Exception {
    ReleaseRequestStateAnnouncer.StateChange change =
        new ReleaseRequestStateAnnouncer.StateChange(
            "rr-1",
            "qits-ci-service-rr-7",
            ID,
            "r-1",
            "qits-ci-service",
            "release/qits-ci-service-rr-7",
            "RELEASED",
            "READY",
            AT,
            "abc123",
            "2026.1010.101530",
            null,
            List.of("main"));

    assertEquals("qits", wireProjectId(ReleaseRequestStateChangedAnnouncer.event(change, KNOWN)));
    assertEquals(ID, wireProjectId(ReleaseRequestStateChangedAnnouncer.event(change, BROKEN)));
  }

  @Test
  public void aBranchDeliveryStepNamesItsProjectBySlug() throws Exception {
    BranchDeliveryStep step =
        new BranchDeliveryStep(
            ID,
            "r-1",
            "qits-projects-service",
            "epic/qits-2909",
            "rr-369",
            "qits-projects-service-rr-369",
            "abc123",
            null,
            "JOINED",
            null,
            null,
            null,
            null,
            null,
            null,
            AT);

    assertEquals("qits", wireProjectId(BranchDeliveryChangedAnnouncer.event(step, KNOWN)));
  }

  /** {@code entities[].projectId} moves to the slug and nothing else in the entry changes. */
  @Test
  public void aTransitionedEntryNamesItsProjectBySlug() {
    EntityTransitioned.Entity entry =
        new EntityTransitioned.Entity(
                "e-1", ID, "TICKET", "e-0", 2, "announce-me", "Announce me", "VERIFIED",
                "IMPLEMENTED", "verifier", 410L)
            .withTwins("qits-410", "qits-409", "verifier");

    EntityTransitioned.Entity named = entry.withProjectId(KNOWN.orId(entry.projectId()));

    assertEquals("qits", named.projectId());
    assertEquals(
        entry,
        named.withProjectId(ID),
        "every other component, the twins included, is carried over unchanged");
  }

  private static String wireProjectId(QitsEvent event) throws Exception {
    JsonNode payload = MAPPER.readTree(EventEnvelope.of(event).payload());
    return payload.get("projectId").asText();
  }
}
