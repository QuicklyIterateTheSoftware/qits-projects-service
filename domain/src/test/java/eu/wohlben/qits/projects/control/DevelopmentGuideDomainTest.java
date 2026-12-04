package eu.wohlben.qits.projects.control;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Optional;
import org.junit.jupiter.api.Test;

/** qits-3118: the guide names the platform's domain from config, never a hardcoded one. */
class DevelopmentGuideDomainTest {

  @Test
  void theConfiguredDomainReplacesThePlaceholder() {
    assertEquals(
        "module qits.example.test/qits-integrations-golib\n",
        DevelopmentGuideService.withDomain(
            "module qits.<domain>/qits-integrations-golib\n", Optional.of(" example.test ")));
  }

  @Test
  void withoutADomainThePlaceholderStays() {
    String text = "registry.qits.<domain>\n";
    assertEquals(text, DevelopmentGuideService.withDomain(text, Optional.empty()));
    assertEquals(text, DevelopmentGuideService.withDomain(text, Optional.of(" ")));
  }

  @Test
  void theShippedGoSectionUsesThePlaceholder() {
    for (String text :
        new String[] {
          DevelopmentGuideDefaults.WORKSTATION_GUIDE, DevelopmentGuideDefaults.DEVELOPMENT_FLOW
        }) {
      assertTrue(text.contains("`qits.<domain>/`"));
      assertFalse(text.contains("wohlben"));
    }
  }
}
