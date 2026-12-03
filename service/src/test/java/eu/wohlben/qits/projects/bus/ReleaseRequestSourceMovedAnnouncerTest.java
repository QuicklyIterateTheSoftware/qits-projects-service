package eu.wohlben.qits.projects.bus;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import eu.wohlben.qits.projects.control.ReleaseRequestSourceMoveAnnouncer.SourceMove;
import java.time.Instant;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * The move's mapping onto {@link ReleaseRequestSourceMoved}: {@code reason} stays the mover's words
 * and {@code movedByName} the mover's name (qits-2952). Until 2026-12-03 the two were swapped live.
 */
class ReleaseRequestSourceMovedAnnouncerTest {

  private static final Instant AT = Instant.parse("2026-12-03T21:12:02Z");

  private static SourceMove move(String movedBy) {
    return new SourceMove(
        "8273c743-e0bb-4d93-90d4-391aa10d9151",
        "210f567e-5e54-4e4e-976f-93c58f3bb935",
        "qits-ci-service",
        "external/qits-3048",
        "01a23d76-b272-70c9-bbe5-46ec3ec310d1",
        "qits-ci-service-rr-477",
        "01a23dbf-fd26-747f-832e-b141f05044ef",
        "qits-ci-service-rr-478",
        true,
        movedBy,
        "it alone holds the request back",
        AT);
  }

  @Test
  void theReasonAndTheMoversNameKeepTheirOwnFields() {
    ReleaseRequestSourceMoved event =
        ReleaseRequestSourceMovedAnnouncer.event(
            move("ab9c11c9-c970-4068-9016-fdba1978eb04"),
            principal -> Optional.of("wohlben"));
    assertEquals("ab9c11c9-c970-4068-9016-fdba1978eb04", event.movedBy());
    assertEquals("wohlben", event.movedByName());
    assertEquals("it alone holds the request back", event.reason());
    assertEquals("qits-ci-service-rr-478", event.toQualifiedId());
    assertEquals(AT, event.movedAt());
  }

  @Test
  void withNoNameTheReasonIsStillTheReason() {
    ReleaseRequestSourceMoved event = ReleaseRequestSourceMovedAnnouncer.event(move("tok-desk-x"));
    assertNull(event.movedByName());
    assertEquals("it alone holds the request back", event.reason());
  }
}
