package eu.wohlben.qits.projects.agenthost;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import eu.wohlben.qits.projects.security.AgentTokens;
import io.quarkus.security.identity.SecurityIdentity;
import io.quarkus.websockets.next.HttpUpgradeCheck;
import io.quarkus.websockets.next.UserData;
import io.smallrye.mutiny.Uni;
import io.vertx.core.http.HttpServerRequest;
import java.time.Duration;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** Only the desk's own token or a platform service opens a project's control socket (qits-3454). */
class AgentControlSocketAccessTest {

  private static HttpUpgradeCheck.CheckResult upgrade(SecurityIdentity identity, String projectId) {
    HttpUpgradeCheck.HttpUpgradeContext context =
        new HttpUpgradeCheck.HttpUpgradeContext() {
          @Override
          public UserData userData() {
            return null;
          }

          @Override
          public String pathParam(String name) {
            return "projectId".equals(name) ? projectId : null;
          }

          @Override
          public HttpServerRequest httpRequest() {
            return null;
          }

          @Override
          public Uni<SecurityIdentity> securityIdentity() {
            return Uni.createFrom().item(identity);
          }

          @Override
          public String endpointId() {
            return AgentControlSocket.ENDPOINT_ID;
          }
        };
    return new AgentControlSocketAccess().perform(context).await().atMost(Duration.ofSeconds(5));
  }

  /** qits-3454: an agent that is not the desk's own token opens no project's socket, its own too. */
  @Test
  void anAgentIsRefusedEvenItsOwnProjectsSocketWith403() {
    SecurityIdentity agent = AgentTokens.token(Map.of("project", "p-1"), "qits:agent");

    HttpUpgradeCheck.CheckResult result = upgrade(agent, "p-1");
    assertFalse(result.isUpgradePermitted());
    assertEquals(403, result.getHttpResponseCode());
    assertFalse(upgrade(agent, "p-2").isUpgradePermitted());
  }

  @Test
  void anAgentRoleWithNoTokenIsRefused() {
    assertFalse(upgrade(AgentTokens.forwarded("qits:agent"), "p-1").isUpgradePermitted());
  }

  @Test
  void aPlatformServiceOpensAnyProjectsSocket() {
    assertTrue(upgrade(AgentTokens.token(Map.of(), "qits:system"), "any").isUpgradePermitted());
    assertTrue(
        upgrade(AgentTokens.token(Map.of("project", "p-1"), "qits:system", "qits:agent"), "p-2")
            .isUpgradePermitted(),
        "a caller that also holds qits:system is not bound");
  }

  @Test
  void aPlatformTokenHoldingQitsSystemIsJudgedAsADesksToken() {
    SecurityIdentity minted =
        AgentTokens.token(Map.of("sub", "tok-minted", "project", "p-1"), "qits:system");

    assertFalse(
        AgentControlSocketAccess.decide(minted, "p-1", p -> "tok-mine").isUpgradePermitted());
    assertTrue(
        AgentControlSocketAccess.decide(minted, "p-1", p -> "tok-minted").isUpgradePermitted());
  }

  @Test
  void theCheckNamesThisSocketOnly() {
    AgentControlSocketAccess check = new AgentControlSocketAccess();

    assertTrue(check.appliesTo(AgentControlSocket.ENDPOINT_ID));
    assertFalse(check.appliesTo("projects-refinement-control-socket"));
  }

  // --- a front desk's own token (qits-767) --------------------------------------------------------

  private static SecurityIdentity deskToken(String subject, String project) {
    return AgentTokens.token(Map.of("sub", subject, "project", project), "qits:agent");
  }

  @Test
  void aDesksTokenOpensItsOwnDesksSocket() {
    assertTrue(
        AgentControlSocketAccess.decide(deskToken("tok-mine", "p-1"), "p-1", p -> "tok-mine")
            .isUpgradePermitted());
  }

  @Test
  void anotherDesksTokenIsRefusedWith403EvenForTheRightProject() {
    HttpUpgradeCheck.CheckResult result =
        AgentControlSocketAccess.decide(deskToken("tok-other", "p-1"), "p-1", p -> "tok-mine");
    assertFalse(result.isUpgradePermitted());
    assertEquals(403, result.getHttpResponseCode());
  }

  @Test
  void aDeskTokenWithNoDeskIsRefused() {
    assertFalse(
        AgentControlSocketAccess.decide(deskToken("tok-revoked", "p-1"), "p-1", p -> null)
            .isUpgradePermitted());
    assertFalse(
        upgrade(deskToken("tok-unbound", "p-1"), "p-1").isUpgradePermitted(),
        "a check with no desks to ask refuses every tok- subject");
  }

  @Test
  void anAgentTokenThatIsNotADesksIsRefused() {
    assertFalse(
        AgentControlSocketAccess.decide(
                AgentTokens.token(Map.of("sub", "dyn-client", "project", "p-1"), "qits:agent"),
                "p-1",
                p -> "tok-mine")
            .isUpgradePermitted());
  }

  // --- a live socket of another identity (qits-3454) ----------------------------------------------

  private static final AgentDaemonRegistry.Holder LIVE_DESK =
      new AgentDaemonRegistry.Holder("tok-mine", false);

  @Test
  void aPlatformServiceDoesNotReplaceTheDesksLiveSocket() {
    HttpUpgradeCheck.CheckResult result =
        AgentControlSocketAccess.decide(
            AgentTokens.token(Map.of(), "qits:system"), "p-1", p -> "tok-mine", p -> LIVE_DESK);
    assertFalse(result.isUpgradePermitted());
    assertEquals(409, result.getHttpResponseCode());
  }

  @Test
  void theDeskReconnectsOverItsOwnLiveSocket() {
    assertTrue(
        AgentControlSocketAccess.decide(
                deskToken("tok-mine", "p-1"), "p-1", p -> "tok-mine", p -> LIVE_DESK)
            .isUpgradePermitted());
  }

  @Test
  void aSwappedDesksLiveSocketGivesWayToTheNewToken() {
    assertTrue(
        AgentControlSocketAccess.decide(
                deskToken("tok-new", "p-1"), "p-1", p -> "tok-new", p -> LIVE_DESK)
            .isUpgradePermitted());
  }

  @Test
  void theDeskDoesNotReplaceAPlatformServicesLiveSocket() {
    HttpUpgradeCheck.CheckResult result =
        AgentControlSocketAccess.decide(
            deskToken("tok-mine", "p-1"),
            "p-1",
            p -> "tok-mine",
            p -> new AgentDaemonRegistry.Holder("svc", true));
    assertFalse(result.isUpgradePermitted());
    assertEquals(409, result.getHttpResponseCode());
  }

  @Test
  void theHolderIsWhatAReplaceAsks() {
    assertTrue(
        AgentControlSocketAccess.admits(
            new AgentDaemonRegistry.Holder("svc", true), "p-1", p -> null));
    assertTrue(AgentControlSocketAccess.admits(LIVE_DESK, "p-1", p -> "tok-mine"));
    assertFalse(AgentControlSocketAccess.admits(LIVE_DESK, "p-1", p -> "tok-new"));
    assertFalse(AgentControlSocketAccess.admits(null, "p-1", p -> "tok-mine"));
  }
}
