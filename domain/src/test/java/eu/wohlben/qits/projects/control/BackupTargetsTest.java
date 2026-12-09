package eu.wohlben.qits.projects.control;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * The backup-target rule (qits-3432), a port of qits-githost's {@code wrapper.BackupTarget}: which
 * url a repository may be backed up to — pushed its whole history — under a given wrapper.
 * Instantiated directly, like {@link GitSubmoduleParserTest}: the rule is pure.
 */
class BackupTargetsTest {

  private static final String FORGE_WRAPPER = "https://forge.example/org/qits-qits.git";

  private final BackupTargets rule = new BackupTargets();

  {
    rule.submoduleParser = new GitSubmoduleParser();
  }

  private static void assertAdmitted(String expected, BackupTargets.Result result) {
    assertNull(result.refusal(), "admitted, not refused: " + result);
    assertEquals(expected, result.target());
  }

  private static void assertRefused(BackupTargets.Result result) {
    assertNotNull(result.refusal(), "refused: " + result);
    assertTrue(result.isRefused());
    assertNull(result.target(), "a refused url is never a target");
  }

  // --- an https forge wrapper: the production shape ---

  @Test
  void aRelativeSiblingFoldsOntoTheForge() {
    assertAdmitted("https://forge.example/org/x.git", rule.of(FORGE_WRAPPER, "../x.git"));
  }

  @Test
  void aRelativeUrlClimbingOutOfTheOrganisationIsRefused() {
    BackupTargets.Result result = rule.of(FORGE_WRAPPER, "../../other/x.git");
    assertRefused(result);
    assertTrue(result.refusal().contains("climbs out"), result.refusal());
  }

  @Test
  void anAbsoluteUrlOnAnotherHostIsRefused() {
    BackupTargets.Result result = rule.of(FORGE_WRAPPER, "https://attacker.example/x.git");
    assertRefused(result);
    assertTrue(result.refusal().contains("not on the wrapper's forge"), result.refusal());
  }

  /** The Go rule admits another organisation on the same forge for an absolute url. */
  @Test
  void anAbsoluteUrlOnTheSameForgeIsAdmitted() {
    assertAdmitted(
        "https://forge.example/other/x.git", rule.of(FORGE_WRAPPER, "https://forge.example/other/x.git"));
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "https://u:p@forge.example/org/x.git",
        "https://forge.example/org/x.git?a=b",
        "https://forge.example/org/x.git#frag",
        "file:///etc/x.git",
        "/srv/x.git",
        "git@forge.example:org/x.git",
        "forge.example:org/x.git",
        "http://forge.example/org/x.git",
        "ssh://forge.example/org/x.git",
        "https://forge.example:8443/org/x.git",
        "https://forge.example/org/%2e%2e/x.git",
        "https://forge.example/%2e%2e/%2e%2e/x.git",
        "https://forge.example/org/../x.git",
        "https://forge.example/org//x.git",
        "../%2e%2e/x.git",
        "../x/../../y.git"
      })
  void everyOtherShapeIsRefused(String url) {
    assertRefused(rule.of(FORGE_WRAPPER, url));
  }

  @Test
  void aBlankUrlImpliesNothing() {
    BackupTargets.Result result = rule.of(FORGE_WRAPPER, "  ");
    assertNull(result.target());
    assertNull(result.warning());
    assertFalse(result.isRefused());
  }

  // --- the qits git host ---

  @Test
  void anAbsoluteQitsHostUrlIsRefusedSayingWhy() {
    BackupTargets.Result result = rule.of(FORGE_WRAPPER, "https://qits.example/git/x.git");
    assertRefused(result);
    assertTrue(result.refusal().contains("cannot be its own backup"), result.refusal());
  }

  @Test
  void aRelativeUrlFoldingOntoTheQitsHostIsOnlyAWarning() {
    BackupTargets.Result result = rule.of("https://qits.example/git/p/qits-qits.git", "../x.git");
    assertFalse(result.isRefused());
    assertNull(result.target());
    assertTrue(result.warning().contains("cannot be its own backup"), result.warning());
  }

  // --- a wrapper that is not on a forge ---

  @Test
  void anUnusableWrapperRefusesAbsoluteAndWarnsOnRelative() {
    String scp = "git@forge.example:org/qits-qits.git";
    assertRefused(rule.of(scp, "https://forge.example/org/x.git"));
    BackupTargets.Result relative = rule.of(scp, "../x.git");
    assertFalse(relative.isRefused());
    assertNull(relative.target());
    assertNotNull(relative.warning());
  }

  @Test
  void noWrapperUrlRefusesAbsoluteAndImpliesNothingForRelative() {
    assertRefused(rule.of(null, "https://forge.example/org/x.git"));
    assertRefused(rule.of("", "https://forge.example/org/x.git"));
    BackupTargets.Result relative = rule.of(null, "../x.git");
    assertNull(relative.target());
    assertNull(relative.refusal());
    assertNull(relative.warning());
  }

  // --- the local-path wrapper of the hermetic suite (the one deviation from the Go rule) ---

  @Test
  void aLocalWrapperAdmitsASiblingBare() {
    assertAdmitted("/srv/fixtures/sibling.git", rule.of("/srv/fixtures/qits-qits.git", "../sibling.git"));
    assertAdmitted(
        "file:///srv/fixtures/sibling.git",
        rule.of("file:///srv/fixtures/qits-qits.git", "../sibling.git"));
  }

  @Test
  void aLocalWrapperRefusesEverythingOutsideItsDirectory() {
    String local = "/srv/fixtures/qits-qits.git";
    assertRefused(rule.of(local, "../../etc/x.git"));
    assertRefused(rule.of(local, "/etc/x.git"));
    assertRefused(rule.of(local, "file:///etc/x.git"));
    assertRefused(rule.of(local, "https://forge.example/org/x.git"));
    assertRefused(rule.of(local, "../sib ling.git"));
  }
}
