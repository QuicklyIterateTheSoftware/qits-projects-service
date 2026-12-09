package eu.wohlben.qits.projects.desktriggers;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import eu.wohlben.qits.projects.targethost.FakeSystemLeases;
import eu.wohlben.qits.projects.targethost.SystemLeases;
import io.quarkus.narayana.jta.QuarkusTransaction;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * <b>The {@code target-connectivity} source</b> (qits-3249): a target whose connection flipped and
 * held on two sweep passes is one line for each delivery-enabled project, giving its WORKSPACE slots
 * and claude login; a flip shorter than a pass, a restart's first pass and a project with delivery
 * off raise nothing; only the latest line about a target holds.
 */
@QuarkusTest
class TargetConnectivitySourceTest {

  private static final Instant SINCE = Instant.parse("2026-12-06T20:24:00Z");

  @Inject TargetConnectivitySource source;

  @Inject FakeSystemLeases system;

  private final List<String> projects = new ArrayList<>();

  @AfterEach
  void drop() {
    system.reset();
    DeskTriggerFixtures.drop(projects);
    projects.clear();
  }

  private String project(boolean deliveryEnabled) {
    String id = DeskTriggerFixtures.project(deliveryEnabled);
    projects.add(id);
    return id;
  }

  private static SystemLeases.Target target(
      UUID id, boolean connected, Integer maximum, String claude) {
    return new SystemLeases.Target(
        id, "workstation", null, null, 0, connected, connected ? SINCE : null, SINCE, claude, 0,
        maximum, 6);
  }

  /** A target as a qits-system that reports {@code connectionState} lists it (qits-3630). */
  private static SystemLeases.Target stated(UUID id, String state) {
    boolean upgrading = SystemLeases.Target.UPGRADING.equals(state);
    boolean reachable = !SystemLeases.Target.DISCONNECTED.equals(state);
    return new SystemLeases.Target(
        id, "workstation", null, null, 0, SystemLeases.Target.CONNECTED.equals(state),
        reachable ? SINCE : null, SINCE, "PRESENT", 0, 1, 6, state,
        upgrading ? "2026.1209.105353" : null, upgrading ? "2026.1209.140000" : null);
  }

  private List<DeskTrigger> pass(String projectId, Instant now, SystemLeases.Target... targets) {
    system.targets(List.of(targets));
    return QuarkusTransaction.requiringNew()
        .call(() -> source.scan(now))
        .stream()
        .filter(t -> projectId.equals(t.projectId()))
        .toList();
  }

  @Test
  void itIsAScanOfItsOwn() {
    assertEquals("target-connectivity", source.id());
    assertTrue(source.signatures().isEmpty());
    assertFalse(source.requestedByDesk());
    assertTrue(source.supersedesOlderLinesOfItsItem());
  }

  @Test
  void aFlipThatHeldTwoPassesIsOneLinePerDeliveryProject() {
    String on = project(true);
    String off = project(false);
    UUID id = UUID.randomUUID();
    Instant t0 = Instant.parse("2026-12-06T20:30:00Z");

    assertTrue(pass(on, t0, target(id, false, 1, null)).isEmpty(), "the first pass only seeds");
    assertTrue(pass(on, t0.plusSeconds(30), target(id, true, 1, "PRESENT")).isEmpty(), "one pass");
    List<DeskTrigger> lines = pass(on, t0.plusSeconds(60), target(id, true, 1, "PRESENT"));

    assertEquals(1, lines.size());
    DeskTrigger line = lines.get(0);
    assertEquals("workstation", line.itemRef());
    assertEquals(id.toString(), line.itemId());
    assertEquals("online since 20:24Z: ws 0/1, claude PRESENT", line.label());
    assertNull(line.principal());
    assertEquals(SINCE, line.occurredAt());
    assertEquals(
        TargetConnectivitySource.key(line.projectId(), id, true, SINCE), line.eventId());
    assertTrue(pass(off, t0.plusSeconds(90), target(id, true, 1, "PRESENT")).isEmpty());
    assertTrue(pass(on, t0.plusSeconds(90), target(id, true, 1, "PRESENT")).isEmpty(), "once");
  }

  @Test
  void aReconnectWithinOnePassRaisesNothing() {
    String on = project(true);
    UUID id = UUID.randomUUID();
    Instant t0 = Instant.parse("2026-12-06T20:30:00Z");

    pass(on, t0, target(id, true, 1, "PRESENT"));
    assertTrue(pass(on, t0.plusSeconds(30), target(id, false, 1, "PRESENT")).isEmpty());
    assertTrue(pass(on, t0.plusSeconds(60), target(id, true, 1, "PRESENT")).isEmpty());
    assertTrue(pass(on, t0.plusSeconds(90), target(id, true, 1, "PRESENT")).isEmpty());
  }

  @Test
  void anOfflineLineIsSinceLastSeenAndFallsBackToTotalSlotsAndUnknownLogin() {
    UUID id = UUID.randomUUID();
    SystemLeases.Target gone = target(id, false, null, null);

    assertEquals(
        "offline since 20:24Z: ws 0/6, claude UNKNOWN",
        TargetConnectivitySource.label(gone, Instant.parse("2026-12-06T21:00:00Z")));
    assertEquals(
        "offline since 2026-12-06T20:24Z: ws 0/6, claude UNKNOWN",
        TargetConnectivitySource.label(gone, Instant.parse("2026-12-08T21:00:00Z")),
        "more than a day ago: dated");
    assertNotEquals(
        TargetConnectivitySource.key("p", id, true, SINCE),
        TargetConnectivitySource.key("p", id, false, SINCE));
  }

  @Test
  void aLineHoldsWhileItsTargetsConfirmedStateMatches() {
    String on = project(true);
    UUID id = UUID.randomUUID();
    Instant t0 = Instant.parse("2026-12-06T20:30:00Z");
    DeskTriggerEventRow online =
        new DeskTriggerEventRow(
            TargetConnectivitySource.ID, "workstation", id.toString(),
            "online since 20:24Z: ws 0/1, claude PRESENT", "target", UUID.randomUUID(), t0, t0);

    assertTrue(source.holds(online, t0), "nothing confirmed: it holds");
    pass(on, t0, target(id, true, 1, "PRESENT"));
    assertTrue(source.holds(online, t0));
    pass(on, t0.plusSeconds(30), target(id, false, 1, "PRESENT"));
    assertTrue(source.holds(online, t0), "a pass in the other state is not confirmed yet");
    pass(on, t0.plusSeconds(60), target(id, false, 1, "PRESENT"));
    assertFalse(source.holds(online, t0), "offline confirmed: the online line is over");
  }

  @Test
  void itRemembersWhenEachConnectedTargetConnected() {
    UUID id = UUID.randomUUID();
    String on = project(true);
    pass(on, Instant.now(), target(id, true, 1, "PRESENT"));
    assertEquals(Optional.of(SINCE), source.onlineSince("workstation"));
    pass(on, Instant.now(), target(id, false, 1, "PRESENT"));
    assertEquals(Optional.empty(), source.onlineSince("workstation"));
  }

  @Test
  void itRendersOneLinePerTarget() {
    DeskTriggerEventRow row =
        new DeskTriggerEventRow(
            TargetConnectivitySource.ID, "workstation", "id",
            "online since 20:24Z: ws 0/1, claude PRESENT", "target", UUID.randomUUID(),
            SINCE, SINCE);
    assertEquals(
        "Targets that came online or went offline:\n"
            + "- workstation online since 20:24Z: ws 0/1, claude PRESENT",
        source.render("qits", List.of(row)));
  }

  @Test
  void anUpgradeIsNoOfflineOnlinePair() {
    String on = project(true);
    UUID id = UUID.randomUUID();
    Instant t0 = Instant.parse("2026-12-06T20:30:00Z");

    assertTrue(pass(on, t0, stated(id, "CONNECTED")).isEmpty(), "the first pass only seeds");
    for (int i = 1; i <= 3; i++) {
      assertTrue(
          pass(on, t0.plusSeconds(30L * i), stated(id, "UPGRADING")).isEmpty(),
          "upgrading is not offline");
    }
    for (int i = 4; i <= 6; i++) {
      assertTrue(
          pass(on, t0.plusSeconds(30L * i), stated(id, "CONNECTED")).isEmpty(),
          "back from an upgrade is not back online");
    }
  }

  @Test
  void aDisconnectStillReportsOffline() {
    String on = project(true);
    UUID id = UUID.randomUUID();
    Instant t0 = Instant.parse("2026-12-06T20:30:00Z");

    pass(on, t0, stated(id, "CONNECTED"));
    assertTrue(pass(on, t0.plusSeconds(30), stated(id, "DISCONNECTED")).isEmpty(), "one pass");
    List<DeskTrigger> lines = pass(on, t0.plusSeconds(60), stated(id, "DISCONNECTED"));

    assertEquals(1, lines.size());
    assertEquals("offline since 20:24Z: ws 0/1, claude PRESENT", lines.get(0).label());
  }

  @Test
  void anUpgradingTargetThatComesBackIsOnlineAndSaysItIsUpgrading() {
    String on = project(true);
    UUID id = UUID.randomUUID();
    Instant t0 = Instant.parse("2026-12-06T20:30:00Z");

    pass(on, t0, stated(id, "DISCONNECTED"));
    pass(on, t0.plusSeconds(30), stated(id, "UPGRADING"));
    List<DeskTrigger> lines = pass(on, t0.plusSeconds(60), stated(id, "UPGRADING"));

    assertEquals(1, lines.size());
    assertEquals(
        "online (upgrading from 2026.1209.105353 to 2026.1209.140000) since 20:24Z: ws 0/1,"
            + " claude PRESENT",
        lines.get(0).label());
  }

  @Test
  void aMissingConnectionStateFallsBackToConnected() {
    UUID id = UUID.randomUUID();
    SystemLeases.Target up = target(id, true, 1, "PRESENT");
    SystemLeases.Target down = target(id, false, 1, "PRESENT");

    assertNull(up.connectionState());
    assertEquals("CONNECTED", up.state());
    assertTrue(up.reachable());
    assertEquals("DISCONNECTED", down.state());
    assertFalse(down.reachable());
    assertFalse(stated(id, "UPGRADING").connected(), "upgrading takes no new leases");
    assertTrue(stated(id, "UPGRADING").reachable());
  }
}
