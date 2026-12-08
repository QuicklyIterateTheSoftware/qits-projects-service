package eu.wohlben.qits.entities.api;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import eu.wohlben.qits.entities.error.ForbiddenException;
import eu.wohlben.qits.projects.security.AgentTokens;
import io.quarkus.security.identity.SecurityIdentity;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * The {@code entity} claim's reading (qits-1482, qits-3441): a claim naming an entity binds the
 * caller to it, trimmed; an absent claim and a blank one bind to nothing; a malformed one still
 * binds, and so matches nothing.
 */
class EntitiesPrincipalEntityTest {

  private static SecurityIdentity claiming(Object entity) {
    return AgentTokens.token(Map.of("sub", "tok-room", "entity", entity), "qits:agent");
  }

  @Test
  void aClaimNamingAnEntityBindsToItTrimmed() {
    assertEquals(Optional.of("e1"), EntitiesPrincipal.entityOf(claiming(" e1 ")));
    EntitiesAgentAccess.requireEntity(claiming(" e1 "), "e1");
    assertThrows(
        ForbiddenException.class, () -> EntitiesAgentAccess.requireEntity(claiming("e2"), "e1"));
  }

  @Test
  void aBlankClaimBindsToNothing() {
    for (String blank : new String[] {"", "   ", "\t"}) {
      SecurityIdentity caller = claiming(blank);
      assertEquals(Optional.empty(), EntitiesPrincipal.entityOf(caller), "[" + blank + "]");
      EntitiesAgentAccess.requireEntity(caller, "e1");
      assertTrue(EntitiesAgentAccess.seesEntity(caller, "e1"));
    }
  }

  @Test
  void noClaimBindsToNothingAndAMalformedOneStillBinds() {
    SecurityIdentity none = AgentTokens.token(Map.of("sub", "tok-agent"), "qits:agent");
    assertEquals(Optional.empty(), EntitiesPrincipal.entityOf(none));
    assertEquals(Optional.empty(), EntitiesPrincipal.entityOf(AgentTokens.forwarded("qits:agent")));
    assertEquals(Optional.of("7"), EntitiesPrincipal.entityOf(claiming(7)));
    assertFalse(EntitiesAgentAccess.seesEntity(claiming("not-a-uuid"), "e1"));
  }
}
