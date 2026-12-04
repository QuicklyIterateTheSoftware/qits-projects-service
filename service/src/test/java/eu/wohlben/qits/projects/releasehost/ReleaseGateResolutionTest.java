package eu.wohlben.qits.projects.releasehost;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import eu.wohlben.qits.projects.control.ReleaseGates;
import eu.wohlben.qits.projects.control.ReleaseGates.GateSet;
import eu.wohlben.qits.projects.control.ReleaseGates.Kind;
import eu.wohlben.qits.projects.entity.Project;
import eu.wohlben.qits.projects.entity.Repository;
import eu.wohlben.qits.projects.entity.RepositoryArchetype;
import io.quarkus.narayana.jta.QuarkusTransaction;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Resolving which gates a repository configures, read from its {@code main}.
 *
 * <p>The two halves worth holding in one place are the positive — a file's presence is a gate — and
 * the negative, which is the one that matters: <b>a configuration that could not be read is never an
 * empty set</b>, because an empty set releases at once and "could not ask" must not.
 */
@QuarkusTest
public class ReleaseGateResolutionTest {

  @Inject ReleaseGates gates;

  @Inject RecordingReleaseGitHost gitHost;

  private String repoId;

  @BeforeEach
  void seed() {
    gitHost.reset();
    repoId = "gate-resolution-" + UUID.randomUUID();
    QuarkusTransaction.requiringNew()
        .run(
            () -> {
              Project project = new Project();
              project.id = "gate-resolution-project-" + UUID.randomUUID();
              project.name = "gate-resolution";
              project.slug = "gate-resolution-" + UUID.randomUUID();
              project.persist();
              Repository repository = new Repository();
              repository.id = repoId;
              repository.project = project;
              repository.mainBranch = "main";
              repository.archetype = RepositoryArchetype.SERVICE;
              repository.persist();
            });
  }

  /** Every resolve in this class reads main afresh: the freshness window is per repository id. */
  private GateSet resolve() {
    gates.forget(repoId);
    return gates.resolve(repoId);
  }

  // -----------------------------------------------------------------------------------------
  // The release.yml's QA declaration composes the CI gate
  // -----------------------------------------------------------------------------------------

  /**
   * <b>A repository declaring only an archetype is gated by CI alone</b>, which is almost every
   * repository on this platform.
   *
   * <p>This used to be two tests, because the CI gate used to have two sources: the bare presence of
   * {@code .config/qits/ci-event-release-request.yml} on main, and — added 2026-09-13 for the
   * repositories that had migrated away from it — an {@code archetype:} in {@code release.yml}. The
   * first went on 2026-09-18 with the last of those files, so there is one source and one test. The
   * <em>assertion</em> is the one the legacy test made, unchanged.
   */
  @Test
  void aRepositoryDeclaringAnArchetypeIsGatedByCiAlone() {
    gitHost.tree("refs/heads/main", Map.of(".config/qits/release.yml", "archetype: spa-frontend\n"));
    GateSet set = resolve();
    assertTrue(set.known());
    assertEquals(Set.of(Kind.CI), set.kinds());
    assertFalse(set.nothingToWaitOn());
  }

  @Test
  void releaseYmlDeclaringNeitherAnArchetypeNorASlotIsNoCiGate() {
    // A repository publishing artifacts without a composed pipeline is ReleaseArtifacts' ordinary
    // case, not a failure to detect one here.
    gitHost.tree(
        "refs/heads/main",
        Map.of(".config/qits/release.yml", "artifacts:\n  - type: oci\n    name: qits/thing\n"));
    GateSet set = resolve();
    assertTrue(set.known());
    assertEquals(Set.of(), set.kinds());
  }

  /**
   * <b>A repository that inlines its own {@code release-request:} slot instead of naming an
   * archetype is gated by CI just the same</b> — the 2026-09-22 defect, and the reason this class
   * asks about a QA pipeline rather than about an archetype.
   *
   * <p>qits-ci's {@code CiReleaseComposer.choose} takes a repository's own slot list outright when
   * it is present, archetype or not, so such a repository <em>is</em> composed a QA run. Reading the
   * archetype key alone left {@code qits-landing-app} with no CI gate at all: three requests went
   * {@code READY} within a second of creation, the tag was cut, the backing {@code release/<id>}
   * branch deleted, and the composed run then died with {@code CLONE_FAILED} on the branch the
   * release had just removed.
   */
  @Test
  void aRepositoryInliningItsOwnReleaseRequestSlotIsGatedByCiToo() {
    gitHost.tree(
        "refs/heads/main",
        Map.of(
            ".config/qits/release.yml",
            "release-request:\n  - name: qa\n    run: npm ci && npm test\n"));
    GateSet set = resolve();
    assertTrue(set.known());
    assertEquals(Set.of(Kind.CI), set.kinds());
    assertFalse(set.nothingToWaitOn());
  }

  @Test
  void anArchetypeWithNoInlinedSlotIsStillTheCiGate() {
    // The other half of the widening: naming an archetype and nothing else must not regress.
    gitHost.tree("refs/heads/main", Map.of(".config/qits/release.yml", "archetype: java-service\n"));
    assertEquals(Set.of(Kind.CI), resolve().kinds());
  }

  @Test
  void aReleaseRequestKeyDeclaringNothingIsNoCiGate() {
    // Presence is the rule, and a key with nothing under it declares no pipeline to be gated by.
    gitHost.tree("refs/heads/main", Map.of(".config/qits/release.yml", "release-request:\n"));
    GateSet set = resolve();
    assertTrue(set.known());
    assertEquals(Set.of(), set.kinds());

    // Staging a rev replaces its whole tree, so each spelling is read on its own.
    gitHost.tree("refs/heads/main", Map.of(".config/qits/release.yml", "release-request: \"   \"\n"));
    assertEquals(Set.of(), resolve().kinds());

    gitHost.tree("refs/heads/main", Map.of(".config/qits/release.yml", "release-request: []\n"));
    assertEquals(Set.of(), resolve().kinds());
  }

  @Test
  void aLegacyRecipeLeftInTheTreeIsNotReadAndDecidesNothing() {
    // A repository that never deleted its retired pipeline file. It is not read any more, so the
    // archetype beside it is the whole answer — one CI gate, from one source.
    gitHost.tree(
        "refs/heads/main",
        Map.of(
            ".config/qits/ci-event-release-request.yml", "steps: []\n",
            ".config/qits/release.yml", "archetype: spa-frontend\n"));
    assertEquals(Set.of(Kind.CI), resolve().kinds());
  }

  @Test
  void releaseYmlThatWillNotParseHoldsTheCiGateRatherThanReleasingUngated() {
    gitHost.tree("refs/heads/main", Map.of(".config/qits/release.yml", "archetype: [unclosed\n"));
    GateSet set = resolve();
    // Unlike an unparseable release-requests.yml (below), this stays a KNOWN set with the CI gate
    // held — the fact in doubt is only whether qits-ci composes a pipeline, and the safe assumption
    // is that it does.
    assertTrue(set.known());
    assertEquals(Set.of(Kind.CI), set.kinds());
  }

  @Test
  void releaseYmlWhoseRootIsNotAMappingHoldsTheCiGateToo() {
    gitHost.tree("refs/heads/main", Map.of(".config/qits/release.yml", "- archetype\n"));
    assertEquals(Set.of(Kind.CI), resolve().kinds());
  }

  @Test
  void allThreeDeclarationsAreAllThreeGates() {
    gitHost.tree(
        "refs/heads/main",
        Map.of(
            ".config/qits/release.yml", "archetype: java-service\n",
            ".config/qits/deployments.yml", "resources: []\n",
            ".config/qits/release-requests.yml", "manual-review: true\n"));
    GateSet set = resolve();
    assertEquals(Set.of(Kind.CI, Kind.DEPLOYMENT, Kind.APPROVAL), set.kinds());
  }

  @Test
  void manualReviewFalseIsNoApprovalGate() {
    gitHost.tree("refs/heads/main", Map.of(".config/qits/release-requests.yml", "manual-review: false\n"));
    assertEquals(Set.of(), resolve().kinds());
  }

  @Test
  void aRepositoryConfiguringNothingWaitsOnNothing() {
    gitHost.tree("refs/heads/main", Map.of("README.md", "hello"));
    GateSet set = resolve();
    assertTrue(set.known());
    assertTrue(set.nothingToWaitOn());
  }

  @Test
  void aMainThatCannotBeReadIsUnknownAndNotAnEmptySet() {
    // No readable main at all: the fake answers a failed listing, which is exactly "could not be
    // asked" and must not read as "configures nothing".
    gitHost.mainUnreadable();
    GateSet set = resolve();
    assertFalse(set.known());
    assertFalse(set.nothingToWaitOn());
    assertFalse(set.requires(Kind.CI));
    assertTrue(set.detail() != null && !set.detail().isBlank());
  }

  @Test
  void aSettingsFileThatDoesNotParseIsUnknownRatherThanNoApprovalGate() {
    gitHost.tree(
        "refs/heads/main",
        Map.of(
            ".config/qits/release.yml", "archetype: java-service\n",
            ".config/qits/release-requests.yml", "manual-review: maybe\n"));
    GateSet set = resolve();
    assertFalse(set.known());
    assertTrue(set.detail().contains(".config/qits/release-requests.yml"));
  }

  @Test
  void theGateSetIsReadFromMainAndNotFromTheFold() {
    gitHost.tree(
        "refs/heads/main", Map.of(".config/qits/release-requests.yml", "manual-review: true\n"));
    // A fold that deletes the setting. It is not read, so it cannot release itself unreviewed.
    gitHost.tree("some-fold-sha", Map.of("README.md", "the setting is gone on this branch"));
    assertTrue(resolve().requires(Kind.APPROVAL));
  }

  @Test
  void aFoldDeclaringAQaPipelineAddsTheCiGateMainLacks() {
    // qits-3130: qits-ci builds QA from the fold, so the fold's declaration adds the CI gate.
    gitHost.tree("refs/heads/main", Map.of("README.md", "no release.yml yet"));
    gitHost.tree("fold-with-qa", Map.of(".config/qits/release.yml", "archetype: go-library\n"));
    gates.forget(repoId);
    assertEquals(Set.of(Kind.CI), gates.resolveForFold(repoId, "fold-with-qa").kinds());
  }

  @Test
  void aFoldCanNeverRemoveTheCiGateMainDeclares() {
    gitHost.tree("refs/heads/main", Map.of(".config/qits/release.yml", "archetype: java-service\n"));
    gitHost.tree("fold-without-qa", Map.of("README.md", "release.yml deleted on this branch"));
    gates.forget(repoId);
    assertEquals(Set.of(Kind.CI), gates.resolveForFold(repoId, "fold-without-qa").kinds());
  }

  @Test
  void aFoldWithoutAQaPipelineLeavesAnUngatedMainUngated() {
    gitHost.tree("refs/heads/main", Map.of("README.md", "no release.yml"));
    gitHost.tree("plain-fold", Map.of("README.md", "still none"));
    gates.forget(repoId);
    assertEquals(Set.of(), gates.resolveForFold(repoId, "plain-fold").kinds());
  }

  @Test
  void aFoldThatCannotBeReadIsUnknown() {
    gitHost.tree("refs/heads/main", Map.of("README.md", "no release.yml"));
    gates.forget(repoId);
    assertFalse(gates.resolveForFold(repoId, "no-such-fold").known());
  }

  @Test
  void anUnknownAnswerIsNeverHeldWhileAKnownOneIs() {
    // Unknown first: main cannot be read, so the resolve fails.
    gitHost.mainUnreadable();
    assertFalse(gates.resolve(repoId).known());
    // The very next resolve asks again — retrying is exactly what fixes "could not ask".
    gitHost.tree("refs/heads/main", Map.of(".config/qits/release.yml", "archetype: java-service\n"));
    assertEquals(Set.of(Kind.CI), gates.resolve(repoId).kinds());
  }
}
