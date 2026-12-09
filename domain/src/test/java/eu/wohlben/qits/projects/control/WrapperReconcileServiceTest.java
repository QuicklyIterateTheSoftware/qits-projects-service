package eu.wohlben.qits.projects.control;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import eu.wohlben.qits.projects.entity.Project;
import eu.wohlben.qits.projects.entity.Repository;
import eu.wohlben.qits.projects.entity.RepositoryArchetype;
import eu.wohlben.qits.projects.error.BadRequestException;
import eu.wohlben.qits.projects.persistence.RepositoryNameRepository;
import eu.wohlben.qits.projects.persistence.RepositoryRepository;
import eu.wohlben.qits.projects.testsupport.GitFixtures;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Collectors;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * The wrapper-driven reconcile: the wrapper's {@code .gitmodules} decides which repositories the
 * project has and which component each one belongs to. What kind of thing a row is comes off the
 * repository's own committed {@code .config/qits/repository.yml} — never off its name, and never off
 * the path, which states a component and never a kind.
 *
 * <p>Every case adopts the {@code qits-qits.git} fixture as its wrapper. That fixture commits a real
 * manifest — four entries under {@code components/<component>/<name>} and one under {@code vendor/},
 * which is not the grammar at all — with relative urls that fold against the fixtures directory and
 * land on the sibling bares, exactly as a forge would resolve them.
 */
@QuarkusTest
public class WrapperReconcileServiceTest {

  @Inject ProjectService projectService;
  @Inject RepositoryService repositoryService;
  @Inject WrapperReconcileService reconcileService;
  @Inject RepositoryRepository repositoryRepository;
  @Inject RepositoryNameRepository repositoryNameRepository;
  @Inject GitHostRepositories gitHostRepositories;
  @Inject GitHostAddress gitHost;
  @Inject FakeGitHostRepositories fakeGitHost;

  private String fixture(String name) throws Exception {
    return GitFixtures.path(name);
  }

  /**
   * "The git host serves nothing yet" is the starting state most of these cases assume, and the fake
   * host is a directory shared by the whole class — so a test that adopts an entry would otherwise
   * decide, by running first, what a later test's create case answers.
   */
  @BeforeEach
  void nothingIsServedYet() throws Exception {
    // A slug is unique (V6) and the fixture wrapper can only be adopted under 'qits' — its basename
    // has to equal <slug>-<slug> — so every case here wants the same slug and the previous case's
    // project has to give it up first. Same idiom as SelfSeedServiceTest's clean().
    projectService.list().stream()
        .filter(p -> "qits".equals(p.slug))
        .toList()
        .forEach(p -> projectService.delete(p.id));
    for (String name :
        List.of("submodule-shared", "submodule-grandchild", "self-hosted", "sample-javalib")) {
      Path bare = Path.of(gitHost.fetchUrl(name));
      if (!Files.isDirectory(bare)) {
        continue;
      }
      try (var paths = Files.walk(bare)) {
        for (Path p : paths.sorted(java.util.Comparator.reverseOrder()).toList()) {
          Files.deleteIfExists(p);
        }
      }
    }
  }

  /** A project whose wrapper is the fixture manifest. The slug must be {@code qits} for it. */
  private Project projectWithManifest(String name) throws Exception {
    return projectService.create(name, "qits", null, fixture("qits-qits.git"));
  }

  private Map<String, WrapperReconcileService.EntryOutcome> outcomesByName(
      WrapperReconcileService.Reconciliation reconciliation) {
    return reconciliation.entries().stream()
        .filter(e -> e.name() != null)
        .collect(
            Collectors.toMap(
                WrapperReconcileService.EntryOutcome::name, Function.identity(), (a, b) -> a));
  }

  private Repository byName(String projectId, String name) {
    return repositoryNameRepository.findRepositoryByProjectAndName(projectId, name).orElse(null);
  }

  @Test
  public void everyResolvableEntryBecomesARepositoryOfTheKindItsCommittedConfigStates()
      throws Exception {
    Project project = projectWithManifest("Reconcile Create");

    var outcomes = outcomesByName(reconcileService.reconcile(project.id));

    assertEquals(
        WrapperReconcileService.Outcome.CREATED, outcomes.get("submodule-shared").outcome());
    assertEquals(
        WrapperReconcileService.Outcome.CREATED, outcomes.get("submodule-grandchild").outcome());
    assertEquals(
        WrapperReconcileService.Outcome.CREATED, outcomes.get("sample-javalib").outcome());
    assertNotNull(
        byName(project.id, "submodule-shared"),
        "a created row is addressable by the .gitmodules entry name — the alias is what the two"
            + " branches converge on, and the row's own id is an opaque minted key");
    assertNotNull(byName(project.id, "submodule-grandchild"));
    assertEquals(
        RepositoryArchetype.DAEMON,
        byName(project.id, "sample-javalib").archetype,
        "the minted row takes the kind its committed repository.yml states — DAEMON, whatever its"
            + " '-javalib' name might suggest to a reader");
    assertEquals(
        RepositoryArchetype.DAEMON,
        outcomes.get("sample-javalib").archetype(),
        "and the line reports the kind the row now carries");
    assertEquals(
        null,
        byName(project.id, "submodule-shared").archetype,
        "'submodule-shared' states no kind anywhere, so null is what that is stored as — never a"
            + " guess, and never one read off the name");
    assertEquals(
        "components/shared-things/submodule-shared",
        outcomes.get("submodule-shared").path(),
        "the outcome names the path, which is what the UI shows");
    assertEquals(
        "shared-things",
        byName(project.id, "submodule-shared").component,
        "the second path segment is the row's component");
  }

  @Test
  public void anEntryWhosePathIsNotTheComponentGrammarIsSkippedWithOneReason() throws Exception {
    Project project = projectWithManifest("Reconcile Skip");

    var outcomes = outcomesByName(reconcileService.reconcile(project.id));

    var vendored = outcomes.get("vendored");
    assertEquals(WrapperReconcileService.Outcome.SKIPPED, vendored.outcome());
    assertTrue(
        vendored.warning().contains("vendor/vendored"),
        "the reason names the path it refused: " + vendored.warning());
    assertTrue(
        vendored.warning().contains("components/<component>/<name>"),
        "and names the one grammar it failed to match, because there is no second one to try it"
            + " against: " + vendored.warning());
    assertEquals(null, byName(project.id, "vendored"), "and no repository was invented for it");
  }

  @Test
  public void aSecondReconcileKeepsEverythingItRegistered() throws Exception {
    Project project = projectWithManifest("Reconcile Idempotent");
    reconcileService.reconcile(project.id);
    String firstId = byName(project.id, "submodule-shared").id;
    long before = repositoryRepository.count("project.id = ?1", project.id);

    var outcomes = outcomesByName(reconcileService.reconcile(project.id));

    assertEquals(WrapperReconcileService.Outcome.KEPT, outcomes.get("submodule-shared").outcome());
    assertEquals(firstId, byName(project.id, "submodule-shared").id, "the same repository");
    assertEquals(before, repositoryRepository.count("project.id = ?1", project.id));
  }

  /**
   * A bare the git host serves under the entry's name is <b>never adopted</b> (qits-3432): a storage
   * id is opaque, so a name matching one is a coincidence rather than a resolution, and the row
   * already carrying it may be another project's. The entry takes the ordinary path — here the clone
   * of the backend it names — and no row is keyed by the name.
   */
  @Test
  public void aBareServedUnderTheEntrysNameWithNoAliasIsNeverAdopted() throws Exception {
    Project project = projectWithManifest("Reconcile No Adopt");
    gitHostRepositories.ensure("submodule-shared", "main");

    var outcomes = outcomesByName(reconcileService.reconcile(project.id));

    assertNotEquals(
        WrapperReconcileService.Outcome.ADOPTED, outcomes.get("submodule-shared").outcome());
    assertEquals(
        0,
        repositoryRepository.count("id = ?1", "submodule-shared"),
        "no row is keyed by the id the host happens to serve the name under");
    assertNotEquals(
        "submodule-shared",
        byName(project.id, "submodule-shared").id,
        "the entry resolves to a row of its own, with a minted id");
  }

  /**
   * The sharp end of the model: a repository that is a component of its project and that the
   * wrapper does not declare is not part of it. The reconcile says so and stops there — a delete
   * would take the repository off the git host, and one file edit is not consent to that, so a
   * person decides.
   */
  @Test
  public void aComponentRowNoEntryNamesIsReportedUndeclaredAndKept() throws Exception {
    Project project = projectWithManifest("Reconcile Undeclared");
    Repository stray =
        projectService.createRepositoryUnderProject(
            project.id, fixture("submodule-cycle-a.git"), RepositoryArchetype.SERVICE);

    var outcomes = outcomesByName(reconcileService.reconcile(project.id));

    assertEquals(
        WrapperReconcileService.Outcome.UNDECLARED, outcomes.get("submodule-cycle-a").outcome());
    // A count query rather than a find: this test shares the persistence context that loaded the
    // row, and a find would hand back its cached copy.
    assertEquals(1, repositoryRepository.count("id = ?1", stray.id), "the row stays");
    assertTrue(
        Files.isDirectory(Path.of(gitHost.fetchUrl(stray.id))),
        "and so does its repository on the git host");
  }

  /**
   * The other side of the same predicate: a {@code FORK} is not a component of its project, so the
   * wrapper was never going to name it and its absence is not drift to report.
   */
  @Test
  public void aRowThatIsNotAComponentOfItsProjectIsNeverExpectedInTheWrapper() throws Exception {
    Project project = projectWithManifest("Reconcile Fork");
    Repository fork =
        projectService.createRepositoryUnderProject(
            project.id, fixture("submodule-cycle-b.git"), RepositoryArchetype.FORK);

    var outcomes = outcomesByName(reconcileService.reconcile(project.id));

    assertEquals(
        null,
        outcomes.get("submodule-cycle-b"),
        "no line at all — the same silence a row whose kind nobody has stated gets");
    assertEquals(1, repositoryRepository.count("id = ?1", fork.id), "and the row stays");
  }

  /**
   * A project's {@code qits-agent-config} is not a component either (qits-1382): no entry names it,
   * the reconcile reports nothing about it, and — since only a row an entry matched is ever
   * re-pointed — it keeps having no backup twin under a wrapper that names a forge.
   */
  @Test
  public void theAgentConfigRepositoryIsNeitherReportedNorRepointed() throws Exception {
    Project project = projectWithManifest("Reconcile Agent Config");
    String id = projectService.ensureAgentConfigRepository(project.id).repository().id;

    var reconciliation = reconcileService.reconcile(project.id);

    assertTrue(
        reconciliation.entries().stream().noneMatch(e -> id.equals(e.repositoryId())),
        "no line at all: " + reconciliation.entries());
    assertEquals(
        1,
        repositoryRepository.count("id = ?1 and url is null", id),
        "the row stays, still with no twin");
  }

  /**
   * An empty manifest is not a manifest. Calling every component of a project undeclared because its
   * wrapper has not started declaring them would report the whole project as strays on the strength
   * of a file that is not there.
   */
  @Test
  public void aWrapperWithNoSubmodulesRegistersNothingAndReportsNothing() throws Exception {
    Project project = projectService.create("Reconcile Empty", "empty-manifest", null);
    Repository repo =
        projectService.createRepositoryUnderProject(
            project.id, fixture("submodule-shared.git"), RepositoryArchetype.SERVICE);

    var reconciliation = reconcileService.reconcile(project.id);

    assertEquals(1, reconciliation.entries().size());
    assertEquals(
        WrapperReconcileService.Outcome.SKIPPED, reconciliation.entries().get(0).outcome());
    assertEquals(1, repositoryRepository.count("id = ?1", repo.id), "nothing was reported");
  }

  @Test
  public void aProjectWithNoWrapperHasNothingToReconcileAgainst() {
    Project project = projectService.create("Reconcile No Wrapper", "no-wrapper", null);
    repositoryService.deleteInternal(projectService.findWrapper(project.id).orElseThrow().id);

    assertThrows(BadRequestException.class, () -> reconcileService.reconcile(project.id));
  }

  /** The read surface the UI derives in/out-of-sync from. */
  @Test
  public void theWrapperViewJoinsTheManifestToTheRowsItResolvedTo() throws Exception {
    Project project = projectWithManifest("Reconcile View");

    var before = reconcileService.view(project.id);
    assertEquals("main", before.branch());
    assertEquals(
        projectService.findWrapper(project.id).orElseThrow().id, before.repositoryId());
    assertEquals(5, before.entries().size(), "every declared entry, resolved or not");
    assertTrue(
        before.entries().stream().allMatch(e -> e.repositoryId() == null),
        "nothing is registered yet, which is exactly the drift the reconcile button is for");

    reconcileService.reconcile(project.id);

    var after = reconcileService.view(project.id);
    var shared =
        after.entries().stream()
            .filter(e -> "submodule-shared".equals(e.name()))
            .findFirst()
            .orElseThrow();
    assertEquals("components/shared-things/submodule-shared", shared.path());
    assertNotNull(shared.repositoryId());
    assertEquals(
        null,
        after.entries().stream()
            .filter(e -> "vendored".equals(e.name()))
            .findFirst()
            .orElseThrow()
            .repositoryId(),
        "the entry whose path is not the grammar stays unresolved, and the UI can say so");
  }

  // -------------------------------------------------------------------------------------------
  // the backup twin, derived from the wrapper rather than stored per row
  // -------------------------------------------------------------------------------------------

  /**
   * A row's {@code url} is its <b>backup twin</b>, never a clone source, and the wrapper is what says
   * where it is: the entry's relative url folded against the wrapper's own forge url is exactly the
   * sibling a clone of the superproject resolves. A bare already served under the entry's name
   * changes none of that — it is not adopted (qits-3432), and the row the entry gets learns its twin
   * like any other.
   */
  @Test
  public void aRowLearnsItsBackupTwinFromTheWrapperWhateverTheHostServesUnderItsName()
      throws Exception {
    Project project = projectWithManifest("Reconcile Twin Not Adopted");
    gitHostRepositories.ensure("submodule-shared", "main");

    reconcileService.reconcile(project.id);

    assertEquals(0, repositoryRepository.count("id = ?1", "submodule-shared"), "nothing adopted");
    assertEquals(
        1,
        repositoryRepository.count(
            "id = ?1 and url = ?2",
            byName(project.id, "submodule-shared").id,
            fixture("submodule-shared.git")),
        "the row backs up to the sibling the wrapper's relative url folds to, not to null");
  }

  @Test
  public void aRowWhoseBackupTwinIsStaleIsRepointedAndSaysSo() throws Exception {
    Project project = projectWithManifest("Reconcile Retarget");
    // A row addressable as `submodule-shared` whose twin is somewhere else entirely — the shape the
    // live data drifted into.
    Path stale = copyBare(Path.of(fixture("submodule-shared.git")));
    Repository repo =
        projectService.createRepositoryUnderProject(
            project.id, stale.toString(), RepositoryArchetype.LIBRARY);
    // Already in the component the wrapper names, so the twin is the only thing left to correct:
    // a component move outranks a retarget in the outcome, and this test is about the retarget.
    io.quarkus.narayana.jta.QuarkusTransaction.requiringNew()
        .run(() -> repositoryService.get(repo.id).component = "shared-things");

    var outcomes = outcomesByName(reconcileService.reconcile(project.id));

    assertEquals(
        WrapperReconcileService.Outcome.SYNC_TARGET_UPDATED,
        outcomes.get("submodule-shared").outcome());
    assertEquals(
        1,
        repositoryRepository.count("id = ?1 and url = ?2", repo.id, fixture("submodule-shared.git")),
        "the same row, now backing up to the twin the wrapper implies");
  }

  /** A component move and a retarget at once: both applied, the bigger statement reported. */
  @Test
  public void aComponentMoveOutranksARetargetInTheOutcome() throws Exception {
    Project project = projectWithManifest("Reconcile Both");
    Path stale = copyBare(Path.of(fixture("submodule-shared.git")));
    Repository repo =
        projectService.createRepositoryUnderProject(
            project.id, stale.toString(), RepositoryArchetype.LIBRARY);

    var outcomes = outcomesByName(reconcileService.reconcile(project.id));

    assertEquals(
        WrapperReconcileService.Outcome.COMPONENT_UPDATED,
        outcomes.get("submodule-shared").outcome(),
        "the move is the bigger statement about the row, and a client shows one label per row");
    assertEquals(
        1,
        repositoryRepository.count(
            "id = ?1 and url = ?2 and component = ?3",
            repo.id,
            fixture("submodule-shared.git"),
            "shared-things"),
        "and the retarget happened anyway");
  }

  /**
   * A row the reconcile matches by url rather than by name gains the entry's name as an alias — and
   * the git host's name index hears about it once the reconcile's transaction commits (qits-1215),
   * with every name the row now answers to and a newer revision than the one before.
   */
  @Test
  public void anAliasTheReconcileRegistersIsPushedToTheGitHost() throws Exception {
    Project project = projectWithManifest("Reconcile Pushes Names");
    Repository repo =
        projectService.createRepositoryUnderProject(
            project.id, fixture("submodule-shared.git"), RepositoryArchetype.LIBRARY);
    repositoryService.rename(repo.id, "shared-elsewhere");
    var before = fakeGitHost.namesPushesOf(repo.id);
    assertEquals(List.of("shared-elsewhere"), before.get(before.size() - 1).names());

    reconcileService.reconcile(project.id);

    var pushes = fakeGitHost.namesPushesOf(repo.id);
    assertTrue(pushes.size() > before.size(), "the alias the reconcile inserted was pushed");
    var pushed = pushes.get(pushes.size() - 1);
    assertEquals(List.of("shared-elsewhere", "submodule-shared"), pushed.names());
    assertEquals("qits", pushed.projectSlug());
    assertTrue(pushed.revision() > before.get(before.size() - 1).revision());
  }

  /**
   * A repository cannot be its own backup. An entry pointing back at a qits git host is refused, the
   * row keeps whatever it had, and the reconcile says why rather than silently doing nothing.
   */
  @Test
  public void anEntryPointingAtTheQitsHostIsNeverTakenAsABackupTwin() throws Exception {
    Project project = projectWithManifest("Reconcile Self Host");
    Path twin = copyBare(Path.of(fixture("testing-repo.git")));
    Repository repo =
        projectService.createRepositoryUnderProject(
            project.id, twin.toString(), RepositoryArchetype.SERVICE);
    // Make it the row the `self-hosted` entry matches, by the name the entry's path ends in.
    io.quarkus.narayana.jta.QuarkusTransaction.requiringNew()
        .run(() -> repositoryNameRepository.ensureAlias(project, "self-hosted", repo));

    var outcomes = outcomesByName(reconcileService.reconcile(project.id));

    var outcome = outcomes.get("self-hosted");
    assertTrue(outcome.warning().contains("cannot be its own backup"), outcome.warning());
    assertEquals(
        1,
        repositoryRepository.count("id = ?1 and url = ?2", repo.id, twin.toString()),
        "the row kept the twin it had — a qits-host url is never written");
  }

  // -------------------------------------------------------------------------------------------
  // the one grammar: components/<component>/<name>
  // -------------------------------------------------------------------------------------------

  /**
   * The component every entry states, read off one reconcile and off the outcome line as well as
   * the row — the line is what a client renders, so a component that reached the row and not the
   * answer would be invisible drift.
   */
  @Test
  public void eachEntryReportsTheComponentItsSecondSegmentNames() throws Exception {
    Project project = projectWithManifest("Reconcile Components");

    var outcomes = outcomesByName(reconcileService.reconcile(project.id));

    assertEquals(
        "components/shared-things/submodule-shared", outcomes.get("submodule-shared").path());
    assertEquals("shared-things", outcomes.get("submodule-shared").component());
    assertEquals("samples", outcomes.get("sample-javalib").component());
    assertEquals("samples", byName(project.id, "sample-javalib").component);
    assertEquals("grandchild", byName(project.id, "submodule-grandchild").component);
  }

  /**
   * The rule a live platform's rows depend on: a submodule that only <b>moved</b> keeps the kind it
   * already had. No path states a kind, so re-deriving one here would rewrite — or null — a fact
   * about every repository on the platform on the strength of a path change.
   */
  @Test
  public void aRowMovedIntoAComponentKeepsTheArchetypeItAlreadyHad() throws Exception {
    Project project = projectWithManifest("Reconcile Preserve");
    Repository repo =
        projectService.createRepositoryUnderProject(
            project.id, fixture("submodule-shared.git"), RepositoryArchetype.SERVICE);

    var outcomes = outcomesByName(reconcileService.reconcile(project.id));

    assertEquals(
        WrapperReconcileService.Outcome.COMPONENT_UPDATED,
        outcomes.get("submodule-shared").outcome(),
        "the move is what changed, and it is what the line reports");
    assertEquals(RepositoryArchetype.SERVICE, outcomes.get("submodule-shared").archetype());
    // A count query rather than a field read: this test's persistence context still holds the
    // instance it created, and reading its field would answer from that copy rather than the row.
    assertEquals(
        1,
        repositoryRepository.count(
            "id = ?1 and archetype = ?2 and component = ?3",
            repo.id,
            RepositoryArchetype.SERVICE,
            "shared-things"),
        "the row kept its kind and gained its component");
  }

  /**
   * A relative submodule url folds against the superproject's <b>remote</b>, never against the
   * gitlink's own directory, so a three-segment path must derive exactly the backup twin a
   * two-segment one did. Nothing about the flip may move where a repository is backed up to.
   */
  @Test
  public void aDeeperPathDerivesTheSameBackupTwin() throws Exception {
    Project project = projectWithManifest("Reconcile Components Twin");

    reconcileService.reconcile(project.id);

    assertEquals(
        1,
        repositoryRepository.count(
            "id = ?1 and url = ?2",
            byName(project.id, "submodule-shared").id,
            fixture("submodule-shared.git")),
        "components/shared-things/submodule-shared with url ../submodule-shared.git still resolves"
            + " to the sibling beside the wrapper");
  }

  /**
   * The reason null is the honest answer rather than a lossy one: an UNDECLARED line is what puts a
   * repository in front of the delete that destroys it on the git host, and a row nobody has said
   * the kind of is never put there.
   */
  @Test
  public void aRowWithNoArchetypeIsNeverReportedUndeclared() throws Exception {
    Project project = projectWithManifest("Reconcile Unknown Kind");
    Repository stray =
        projectService.createRepositoryUnderProject(
            project.id, fixture("submodule-cycle-a.git"), RepositoryArchetype.SERVICE);
    io.quarkus.narayana.jta.QuarkusTransaction.requiringNew()
        .run(() -> repositoryService.get(stray.id).archetype = null);

    var outcomes = outcomesByName(reconcileService.reconcile(project.id));

    assertEquals(
        null,
        outcomes.get("submodule-cycle-a"),
        "no line at all — the same silence a row that is not a component of its project gets");
    assertEquals(1, repositoryRepository.count("id = ?1", stray.id), "and the row stays");
  }

  /**
   * The repository's own statement wins over what the row carries: on every pass over an existing
   * row, a committed {@code repository.archetype} that differs is applied, and the line says so. The
   * retired "the row wins" note it used to leave in {@code config_warning} goes with it.
   */
  @Test
  public void aCommittedArchetypeThatDiffersIsAppliedToTheExistingRow() throws Exception {
    Project project = projectWithManifest("Reconcile Applies Committed Kind");
    Repository repo =
        projectService.createRepositoryUnderProject(
            project.id, fixture("sample-javalib.git"), RepositoryArchetype.SERVICE);
    io.quarkus.narayana.jta.QuarkusTransaction.requiringNew()
        .run(
            () ->
                repositoryService.get(repo.id).configWarning =
                    "The committed repository config declares archetype DAEMON, but this"
                        + " repository is registered as SERVICE … The row wins.");

    var outcome = outcomesByName(reconcileService.reconcile(project.id)).get("sample-javalib");

    assertEquals(RepositoryArchetype.DAEMON, outcome.archetype(), "the line reports the new kind");
    assertTrue(
        outcome.warning() != null
            && outcome.warning().contains("DAEMON")
            && outcome.warning().contains("SERVICE"),
        "and says what it changed: " + outcome.warning());
    assertEquals(
        1,
        repositoryRepository.count(
            "id = ?1 and archetype = ?2 and configWarning is null",
            repo.id,
            RepositoryArchetype.DAEMON),
        "the row now carries the committed kind, and the stale disagreement note is gone");
  }

  /** A row nobody stated a kind for takes the committed one as soon as it can be read. */
  @Test
  public void aCommittedArchetypeFillsARowThatHadNone() throws Exception {
    Project project = projectWithManifest("Reconcile Fills Null Kind");
    Repository repo =
        projectService.createRepositoryUnderProject(project.id, fixture("sample-javalib.git"), null);

    reconcileService.reconcile(project.id);

    assertEquals(
        1,
        repositoryRepository.count(
            "id = ?1 and archetype = ?2", repo.id, RepositoryArchetype.DAEMON));
  }

  /**
   * With no committed value the row keeps what it has — a reconcile never nulls a kind somebody
   * stated at creation — and the line raises nothing about it.
   */
  @Test
  public void noCommittedArchetypeKeepsTheRowsOwn() throws Exception {
    Project project = projectWithManifest("Reconcile Keeps Stated Kind");
    Repository repo =
        projectService.createRepositoryUnderProject(
            project.id, fixture("submodule-shared.git"), RepositoryArchetype.LIBRARY);

    var outcome = outcomesByName(reconcileService.reconcile(project.id)).get("submodule-shared");

    assertEquals(RepositoryArchetype.LIBRARY, outcome.archetype());
    assertEquals(null, outcome.warning());
    assertEquals(
        1,
        repositoryRepository.count(
            "id = ?1 and archetype = ?2", repo.id, RepositoryArchetype.LIBRARY));
  }

  /** A throwaway copy of a bare fixture: a second url under the same basename. */
  // -------------------------------------------------------------------------------------------
  // qits-3432: a wrapper commit cannot point a backup twin anywhere it likes
  // -------------------------------------------------------------------------------------------

  /**
   * An absolute entry off the wrapper's forge would have been written into the row's {@code url},
   * and the backup would then have pushed the repository's whole history there. It is refused: the
   * line says so, the row keeps its twin, nothing is cloned — and the row, which the entry still
   * names, is not reported undeclared either. A relative entry climbing out of the wrapper's
   * directory is refused the same way.
   */
  @Test
  public void anEntryOffTheWrappersForgeIsSkippedAndTheRowKeepsItsTwin() throws Exception {
    // A wrapper of its own, the same idiom anEntryNamingTheAgentConfigRepositoryIsSkipped uses.
    Path wrapper =
        withCommit(
            "qits-qits.git",
            "main",
            ".gitmodules",
            """
            [submodule "exfil"]
            \tpath = components/exfil/exfil
            \turl = https://attacker.example/exfil.git
            [submodule "escape"]
            \tpath = components/escape/escape
            \turl = ../../escape.git
            """);
    Project project =
        projectService.create("Reconcile Exfiltrate", "qits", null, wrapper.toString());
    Path twin = copyBare(Path.of(fixture("testing-repo.git")));
    Repository repo =
        projectService.createRepositoryUnderProject(
            project.id, twin.toString(), RepositoryArchetype.SERVICE);
    io.quarkus.narayana.jta.QuarkusTransaction.requiringNew()
        .run(() -> repositoryNameRepository.ensureAlias(project, "exfil", repo));
    long before = repositoryRepository.count("project.id = ?1", project.id);

    var reconciliation = reconcileService.reconcile(project.id);
    var outcomes = outcomesByName(reconciliation);

    var exfil = outcomes.get("exfil");
    assertEquals(WrapperReconcileService.Outcome.SKIPPED, exfil.outcome());
    assertTrue(
        exfil.warning().startsWith("The entry's backup url was refused, so the entry was not read: "),
        exfil.warning());
    assertEquals(
        1,
        repositoryRepository.count("id = ?1 and url = ?2", repo.id, twin.toString()),
        "the row kept the twin it had");
    assertTrue(
        reconciliation.entries().stream()
            .noneMatch(
                e ->
                    repo.id.equals(e.repositoryId())
                        && e.outcome() == WrapperReconcileService.Outcome.UNDECLARED),
        "the entry still names the row, so it is not undeclared: " + reconciliation.entries());

    var escape = outcomes.get("escape");
    assertEquals(WrapperReconcileService.Outcome.SKIPPED, escape.outcome());
    assertTrue(escape.warning().contains("refused"), escape.warning());
    assertEquals(null, byName(project.id, "escape"), "nothing was cloned for it");
    assertEquals(
        before, repositoryRepository.count("project.id = ?1", project.id), "no row was minted");
  }

  /**
   * The rest of the refusals, through the reconcile itself: a url carrying credentials, a query or a
   * fragment never retargets the row it names, and an entry naming no row whose url is a {@code
   * file:} url or a local path outside the wrapper's directory is never cloned.
   */
  @Test
  public void entriesWithCredentialsQueriesOrLocalPathsAreSkippedAndNothingIsCloned()
      throws Exception {
    Path wrapper =
        withCommit(
            "qits-qits.git",
            "main",
            ".gitmodules",
            """
            [submodule "creds"]
            \tpath = components/creds/creds
            \turl = https://u:p@forge.example/org/creds.git
            [submodule "query"]
            \tpath = components/query/query
            \turl = ../query.git?ref=x
            [submodule "fragment"]
            \tpath = components/fragment/fragment
            \turl = ../fragment.git#x
            [submodule "fileurl"]
            \tpath = components/fileurl/fileurl
            \turl = file:///etc/fileurl.git
            [submodule "localpath"]
            \tpath = components/localpath/localpath
            \turl = /srv/localpath.git
            """);
    Project project =
        projectService.create("Reconcile Refusals", "qits", null, wrapper.toString());
    Path twin = copyBare(Path.of(fixture("testing-repo.git")));
    Repository repo =
        projectService.createRepositoryUnderProject(
            project.id, twin.toString(), RepositoryArchetype.SERVICE);
    io.quarkus.narayana.jta.QuarkusTransaction.requiringNew()
        .run(() -> repositoryNameRepository.ensureAlias(project, "creds", repo));
    long before = repositoryRepository.count("project.id = ?1", project.id);

    var outcomes = outcomesByName(reconcileService.reconcile(project.id));

    for (String name : List.of("creds", "query", "fragment", "fileurl", "localpath")) {
      var line = outcomes.get(name);
      assertNotNull(line, name + " has a line");
      assertEquals(WrapperReconcileService.Outcome.SKIPPED, line.outcome(), name);
      assertTrue(
          line.warning()
              .startsWith("The entry's backup url was refused, so the entry was not read: "),
          name + ": " + line.warning());
    }
    assertEquals(
        1,
        repositoryRepository.count("id = ?1 and url = ?2", repo.id, twin.toString()),
        "the credentialed entry did not retarget the row");
    for (String name : List.of("query", "fragment", "fileurl", "localpath")) {
      assertEquals(null, byName(project.id, name), name + " was not cloned");
    }
    assertEquals(
        before, repositoryRepository.count("project.id = ?1", project.id), "no row was minted");
  }

  /**
   * The cross-project claim the adopt arm made possible: a bare served under an entry's name whose
   * row belongs to <em>another</em> project was answered untouched by the adoption, and the reconcile
   * then wrote its component and registered this project's alias on it. It is never claimed now.
   */
  @Test
  public void anotherProjectsRepositoryIsNeverClaimedByAnEntryNamingIt() throws Exception {
    projectService.list().stream()
        .filter(p -> "other-claimant".equals(p.slug))
        .toList()
        .forEach(p -> projectService.delete(p.id));
    Project other = projectService.create("Reconcile Other Owner", "other-claimant", null);
    try {
      gitHostRepositories.ensure("submodule-shared", "main");
      Repository theirs =
          repositoryService.adoptExistingOrigin(
              other, "submodule-shared", "submodule-shared", null, null);
      Project project = projectWithManifest("Reconcile Claim");

      reconcileService.reconcile(project.id);

      assertEquals(
          1,
          repositoryRepository.count(
              "id = ?1 and project.id = ?2 and component is null", theirs.id, other.id),
          "the other project's row keeps its project and its component");
      assertEquals(
          List.of("submodule-shared"),
          repositoryNameRepository.find("repository.id", theirs.id).stream()
              .map(alias -> alias.name)
              .toList(),
          "and answers to its one name only");
      assertEquals(
          0,
          repositoryNameRepository.count(
              "repository.id = ?1 and project.id = ?2", theirs.id, project.id),
          "this project registered no alias on it");
      assertNotEquals(theirs.id, byName(project.id, "submodule-shared").id);
    } finally {
      projectService.delete(other.id);
    }
  }

  private Path copyBare(Path source) throws Exception {
    Path target = Files.createTempDirectory("qits-stale-twin").resolve(source.getFileName());
    try (var paths = Files.walk(source)) {
      for (Path from : paths.toList()) {
        Path to = target.resolve(source.relativize(from).toString());
        if (Files.isDirectory(from)) {
          Files.createDirectories(to);
        } else {
          Files.createDirectories(to.getParent());
          Files.copy(from, to);
        }
      }
    }
    return target;
  }
  // ---------------------------------------------------------------------------------------------
  // qits-3501: AGENT_CONFIG and its name are the agent configuration repository's alone
  // ---------------------------------------------------------------------------------------------

  /** A copy of {@code bare} whose {@code branch} carries one more commit writing {@code file}. */
  private Path withCommit(String bare, String branch, String file, String content)
      throws Exception {
    Path copy = copyBare(Path.of(fixture(bare)));
    Path work = Files.createTempDirectory("qits-3501-work");
    run(work.getParent(), "git", "clone", "-q", "-b", branch, copy.toString(), work.toString());
    Path target = work.resolve(file);
    Files.createDirectories(target.getParent());
    Files.writeString(target, content);
    run(work, "git", "add", "-A");
    run(
        work,
        "git",
        "-c",
        "user.name=qits tests",
        "-c",
        "user.email=tests@qits.local",
        "commit",
        "-q",
        "-m",
        "test commit");
    run(work, "git", "push", "-q", "origin", branch);
    return copy;
  }

  private static String run(Path cwd, String... argv) throws Exception {
    Process process = new ProcessBuilder(argv).directory(cwd.toFile()).redirectErrorStream(true).start();
    String out = new String(process.getInputStream().readAllBytes());
    assertEquals(0, process.waitFor(), String.join(" ", argv) + ": " + out);
    return out;
  }

  /** A component stating AGENT_CONFIG in its committed config is not believed: the row keeps none. */
  @Test
  public void aCommittedAgentConfigArchetypeIsNeverApplied() throws Exception {
    Project project = projectWithManifest("Reconcile Refuses Agent Config Kind");
    Path claiming =
        withCommit(
            "sample-javalib.git",
            "master",
            ".config/qits/repository.yml",
            "version: 1\nrepository:\n  main-branch: master\n  archetype: AGENT_CONFIG\n");
    Repository repo =
        projectService.createRepositoryUnderProject(project.id, claiming.toString(), null);
    assertEquals(null, reconcileService.committedArchetype(repo.id, "master"));

    var outcome = outcomesByName(reconcileService.reconcile(project.id)).get("sample-javalib");

    assertEquals(null, outcome.archetype(), "the line reports no kind");
    assertEquals(
        0,
        repositoryRepository.count("archetype = ?1 and project.id = ?2", RepositoryArchetype.AGENT_CONFIG, project.id),
        "and no row of the project became the agent configuration");
  }

  /** The agent configuration row keeps its kind whatever a commit in it states. */
  @Test
  public void theAgentConfigRowsArchetypeIsNeverChanged() throws Exception {
    Project project = projectWithManifest("Reconcile Keeps Agent Config Kind");
    Repository repo =
        projectService.createRepositoryUnderProject(
            project.id, fixture("sample-javalib.git"), RepositoryArchetype.SERVICE);
    io.quarkus.narayana.jta.QuarkusTransaction.requiringNew()
        .run(() -> repositoryService.get(repo.id).archetype = RepositoryArchetype.AGENT_CONFIG);

    reconcileService.reconcile(project.id);

    assertEquals(
        1,
        repositoryRepository.count(
            "id = ?1 and archetype = ?2", repo.id, RepositoryArchetype.AGENT_CONFIG),
        "the committed DAEMON was not applied over it");
  }

  /** A wrapper entry naming the reserved name is skipped and leaves the real row alone. */
  @Test
  public void anEntryNamingTheAgentConfigRepositoryIsSkipped() throws Exception {
    String gitmodules =
        run(Path.of(fixture("qits-qits.git")), "git", "show", "main:.gitmodules")
            + "[submodule \"qits-agent-config\"]\n"
            + "\tpath = components/agents/qits-agent-config\n"
            + "\turl = ../qits-agent-config.git\n";
    Path wrapper = withCommit("qits-qits.git", "main", ".gitmodules", gitmodules);
    Project project =
        projectService.create("Reconcile Skips Agent Config", "qits", null, wrapper.toString());
    String agentConfig = projectService.ensureAgentConfigRepository(project.id).repository().id;

    var outcome = outcomesByName(reconcileService.reconcile(project.id)).get("qits-agent-config");

    assertEquals(WrapperReconcileService.Outcome.SKIPPED, outcome.outcome());
    assertEquals(null, outcome.repositoryId(), "the line names no row");
    Repository row = repositoryService.get(agentConfig);
    assertEquals(RepositoryArchetype.AGENT_CONFIG, row.archetype);
    assertEquals(null, row.component, "the entry did not mount it anywhere");
  }
}
