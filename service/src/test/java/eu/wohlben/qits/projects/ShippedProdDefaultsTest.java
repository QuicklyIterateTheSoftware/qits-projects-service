package eu.wohlben.qits.projects;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import eu.wohlben.qits.projects.control.ReservedSlugs;
import io.smallrye.config.EnvConfigSource;
import io.smallrye.config.PropertiesConfigSource;
import io.smallrye.config.SmallRyeConfig;
import io.smallrye.config.SmallRyeConfigBuilder;
import java.io.IOException;
import java.net.URL;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import org.junit.jupiter.api.Test;

/**
 * What a DEPLOYED process resolves once the deployer stops handing it qits-configuration's extras
 * (qits-1391): only {@code QITS_ENVIRONMENT} and {@code QITS_DOMAIN} from the deployer, and
 * everything else from the shipped files. Every peer is addressed at its edge host, {@code
 * https://<label>.qits.<domain>} (qits-1415, feature qits-1406), and no peer address carries the
 * environment. Each assertion is a value the deployer used to state as an {@code env.*} extra on
 * dev-qits-projects, so a release that moved one of them would change a live value.
 *
 * <p>Assembled by hand from the two shipped files at the ordinals a packaged jar gives them (domain's
 * {@code META-INF/microprofile-config.properties} at 100, the service's {@code
 * application.properties} at 250) plus an env source at 300, because the classpath copy is shadowed
 * by the test {@code application.properties} and a {@code @QuarkusTest} only ever runs {@code test}.
 */
class ShippedProdDefaultsTest {

  /** The list the deployer extra QITS_PROJECTS_RESERVED_SLUGS stated on dev, read 2026-10-30. */
  private static final List<String> LIVE_RESERVED =
      List.of(
          "dev", "artifacts", "ci", "configuration", "containers", "deployments", "docs", "edge",
          "editor", "events", "githost", "idp", "maintenance", "mirror", "observability",
          "orchestrator", "projects", "registry", "stt", "system", "workspaces");

  private static URL shipped(String moduleRelative, String module) {
    // Named through the module directory either way, because the service module carries a
    // META-INF/microprofile-config.properties of its own and a bare relative path would find it.
    Path path = Path.of("..", module, moduleRelative);
    if (!Files.isRegularFile(path)) {
      path = Path.of(module, moduleRelative);
    }
    assertTrue(Files.isRegularFile(path), "cannot find shipped " + module + "/" + moduleRelative);
    try {
      return path.toUri().toURL();
    } catch (IOException e) {
      throw new IllegalStateException(e);
    }
  }

  private static SmallRyeConfig shipped(String profile, Map<String, String> env) {
    try {
      return new SmallRyeConfigBuilder()
          .addDefaultInterceptors()
          .withProfile(profile)
          .withSources(
              new PropertiesConfigSource(
                  shipped("src/main/resources/META-INF/microprofile-config.properties", "domain"),
                  100))
          .withSources(
              new PropertiesConfigSource(
                  shipped("src/main/resources/application.properties", "service"), 250))
          .withSources(new EnvConfigSource(env, 300))
          .withSources(new PropertiesConfigSource(Map.of("user.home", "/home/qits"), "sys", 400))
          .build();
    } catch (IOException e) {
      throw new IllegalStateException(e);
    }
  }

  private static SmallRyeConfig deployed(String environment) {
    return shipped("prod", Map.of("QITS_ENVIRONMENT", environment, "QITS_DOMAIN", "wohlben.eu"));
  }

  @Test
  void aDeployedProcessResolvesEveryRetiredExtraToItsLiveValue() {
    SmallRyeConfig config = deployed("dev");
    assertEquals("true", config.getValue("qits.auth.machine.required", String.class));
    assertEquals("true", config.getValue("quarkus.oidc.tenant-enabled", String.class));
    assertEquals("/data/mirrors", config.getValue("qits.projects.data-dir", String.class));
    assertEquals(
        "https://githost.qits.wohlben.eu", config.getValue("qits.githost.url", String.class));
    assertEquals(
        "https://ci.qits.wohlben.eu",
        config.getValue("qits.projects.release-requests.ci-url", String.class));
    assertEquals(
        "https://githost.qits.wohlben.eu",
        config.getValue("qits.projects.release-requests.githost-url", String.class));
    assertEquals(
        "https://deployments.qits.wohlben.eu",
        config.getValue("qits.projects.release-requests.deployments-url", String.class));
    assertEquals(
        "https://maintenance.qits.wohlben.eu",
        config.getValue("qits.projects.release-requests.maintenance-url", String.class));
    assertEquals(
        "https://workspaces.qits.wohlben.eu",
        config.getValue("qits.projects.release-requests.workspaces-url", String.class));
    assertEquals("https://system.qits.wohlben.eu", config.getValue("qits.system.url", String.class));
    // The githost switch-over (qits-3142; removed with qits-3168).
    assertEquals(
        "https://githost-go.qits.wohlben.eu",
        config.getValue("qits.githost-go.url", String.class));
    assertEquals(
        "https://toggles.qits.wohlben.eu", config.getValue("qits.toggles.url", String.class));
    // Read by nothing since front desks (qits-1096) compose every container address from qits.domain.
    assertFalse(config.getOptionalValue("qits.projects.own-host", String.class).isPresent());
    assertFalse(
        config.getOptionalValue("qits.projects.container-git-url", String.class).isPresent());
    assertEquals(
        "https://idp.qits.wohlben.eu/idp",
        config.getValue("quarkus.oidc.auth-server-url", String.class));
    assertEquals(
        "https://idp.qits.wohlben.eu/idp",
        config.getValue("quarkus.oidc-client.qits.auth-server-url", String.class));
  }

  @Test
  void theReservedSetIsAtLeastTheOneTheDeployerUsedToState() {
    ReservedSlugs reserved =
        ReservedSlugs.forEnvironments(
            deployed("dev").getOptionalValues("qits.projects.reserved-slugs", String.class).orElseThrow());
    for (String slug : LIVE_RESERVED) {
      assertTrue(reserved.isReserved(slug), slug + " is no longer reserved");
    }
  }

  /** node.<domain> is the public edge's own record, where the deployer pushes its table (qits-2821). */
  @Test
  void theNodeNameIsReserved() {
    ReservedSlugs reserved =
        ReservedSlugs.forEnvironments(
            deployed("dev").getOptionalValues("qits.projects.reserved-slugs", String.class).orElseThrow());
    assertTrue(reserved.isReserved("node"), "node is not reserved");
  }

  @Test
  void thePeerAddressesCarryNoEnvironment() {
    // The platform project has no environment label, so QITS_ENVIRONMENT leaves every peer address
    // (feature qits-1406); the reserved slugs still follow it.
    SmallRyeConfig config = deployed("prod");
    assertEquals(
        "https://githost.qits.wohlben.eu", config.getValue("qits.githost.url", String.class));
    assertEquals(
        "https://ci.qits.wohlben.eu",
        config.getValue("qits.projects.release-requests.ci-url", String.class));
    assertEquals(
        "https://githost.qits.wohlben.eu",
        config.getValue("qits.projects.release-requests.githost-url", String.class));
    assertTrue(
        config
            .getOptionalValues("qits.projects.reserved-slugs", String.class)
            .orElseThrow()
            .contains("prod"));
  }

  @Test
  void aDeployedProcessWithoutADomainRefusesToResolveItsPeers() {
    // No QITS_DOMAIN, no guessed domain: the expansion fails, and with it the boot.
    SmallRyeConfig config = shipped("prod", Map.of("QITS_ENVIRONMENT", "dev"));
    for (String key :
        List.of(
            "qits.githost.url",
            "qits.system.url",
            "qits.projects.release-requests.ci-url",
            "qits.projects.release-requests.githost-url",
            "qits.projects.release-requests.deployments-url",
            "qits.projects.release-requests.maintenance-url",
            "qits.projects.release-requests.workspaces-url",
            "quarkus.oidc.auth-server-url",
            "quarkus.oidc-client.qits.auth-server-url")) {
      NoSuchElementException refused =
          assertThrows(NoSuchElementException.class, () -> config.getValue(key, String.class), key);
      assertTrue(refused.getMessage().contains("QITS_DOMAIN"), key + ": " + refused.getMessage());
    }
  }

  @Test
  void devAndTestKeepTheirClonedAloneBehaviour() {
    for (String profile : List.of("dev", "test")) {
      SmallRyeConfig config = shipped(profile, Map.of());
      assertEquals(
          "false", config.getValue("qits.auth.machine.required", String.class), profile);
      assertFalse(
          config.getOptionalValue("qits.projects.release-requests.ci-url", String.class).isPresent(),
          profile);
      assertFalse(
          config
              .getOptionalValue("qits.projects.release-requests.githost-url", String.class)
              .isPresent(),
          profile);
      assertFalse(
          config.getOptionalValues("qits.projects.reserved-slugs", String.class).isPresent(),
          profile);
      assertFalse(
          config.getOptionalValue("qits.toggles.url", String.class).isPresent(), profile);
      assertNotEquals(
          "/data/mirrors", config.getValue("qits.projects.data-dir", String.class), profile);
    }
  }
}
