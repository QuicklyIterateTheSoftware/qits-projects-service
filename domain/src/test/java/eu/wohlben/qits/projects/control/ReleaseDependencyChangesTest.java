package eu.wohlben.qits.projects.control;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import eu.wohlben.qits.projects.control.approval.BranchWorkItems;
import eu.wohlben.qits.projects.dto.CommitDto;
import eu.wohlben.qits.projects.dto.ReleaseDependencyChangeDto;
import eu.wohlben.qits.projects.dto.ReleaseDependencyTicketDto;
import eu.wohlben.qits.projects.dto.ReleaseDependencyVersionDto;
import eu.wohlben.qits.projects.dto.ReleaseRequestCommitsDto;
import eu.wohlben.qits.projects.dto.ReleaseRequestDependencyChangesDto;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * {@link ReleaseDependencyChanges} (qits-2995): which of a fold's commits are bumps, how what
 * qits-maintenance answers is flattened and labelled, and every empty answer's sentence.
 */
class ReleaseDependencyChangesTest {

  private static final String FOLD = "f".repeat(40);
  private static final String BUMP = "b".repeat(40);
  private static final String CHORE_BUMP = "c".repeat(40);
  private static final String WORK = "a".repeat(40);

  private final List<List<String>> asked = new ArrayList<>();

  private DependencyChanges.Answer answer = DependencyChanges.Answer.of(List.of());

  /** The bean, its lookups answered from maps instead of the database. */
  private ReleaseDependencyChanges changes() {
    ReleaseDependencyChanges bean =
        new ReleaseDependencyChanges() {
          @Override
          Optional<String> upstreamProjectSlug(String projectId, String name) {
            return Optional.ofNullable(Map.of("contract-javalib", "contract").get(name));
          }

          @Override
          String projectSlug(String projectId) {
            return Map.of("p-contract", "contract").get(projectId);
          }
        };
    bean.port =
        new FixedInstance<>(
            shas -> {
              asked.add(shas);
              return answer;
            });
    bean.workItems =
        new FixedInstance<>(
            new BranchWorkItems() {
              @Override
              public Optional<WorkItem> workItemOf(String branch) {
                return Optional.empty();
              }

              @Override
              public Optional<WorkItem> itemOf(String qualifiedId) {
                return "contract-12".equals(qualifiedId)
                    ? Optional.of(
                        new WorkItem(
                            "contract-12", "p-contract", "DONE", "TICKET", "BUG",
                            "Round totals half to even"))
                    : Optional.empty();
              }
            });
    return bean;
  }

  private static CommitDto commit(String sha, String message, boolean fold) {
    return new CommitDto(
        sha, sha.substring(0, 7), "a", "a@b", "2026-01-01", message, List.of(), List.of(), fold);
  }

  private static ReleaseRequestCommitsDto folded(CommitDto... commits) {
    return new ReleaseRequestCommitsDto(FOLD, List.of(commits), null);
  }

  @Test
  void onlyTheFoldsOwnBumpCommitsAreAskedAbout() {
    changes()
        .of(
            "p-contract",
            folded(
                commit(FOLD, "bump(qits-1): 1 dependencies", true),
                commit(BUMP, "bump(qits-2844): 2 dependencies\n\nbody", false),
                commit(CHORE_BUMP, "chore(qits-1945, qits-2739): bump(qits-2948): 18 dependencies", false),
                commit(WORK, "feat(qits-12): bump the counter for 3 dependencies", false),
                commit("d".repeat(40), "Describe the bump(x): 2 dependencies in the README", false),
                commit("e".repeat(40), "Body only\nbump(qits-1): 1 dependencies", false)));

    assertEquals(List.of(List.of(BUMP, CHORE_BUMP)), asked);
  }

  @Test
  void theSubjectRuleMatchesBothShapes() {
    assertTrue(ReleaseDependencyChanges.isBump("bump(qits-2844): 1 dependencies"));
    assertTrue(ReleaseDependencyChanges.isBump("chore(qits-1945): bump(qits-1945): 1 dependency"));
    assertFalse(ReleaseDependencyChanges.isBump("rebump(qits-1): 1 dependencies"));
    assertFalse(ReleaseDependencyChanges.isBump("bump(qits-1): some dependencies"));
    assertFalse(ReleaseDependencyChanges.isBump(null));
  }

  @Test
  void eachPinIsOneEntryLabelledWithSlugsAndTickets() {
    answer =
        DependencyChanges.Answer.of(
            List.of(
                new DependencyChanges.Commit(
                    BUMP,
                    List.of(
                        new DependencyChanges.Dependency(
                            "maven", "service/pom.xml", "eu.wohlben.qits:contract-javalib",
                            "1", "3", "contract-javalib",
                            List.of(
                                new DependencyChanges.Version(
                                    "2", "contract-javalib-rr-4", List.of("contract-12"), true),
                                new DependencyChanges.Version(
                                    "3", "contract-javalib-rr-5", List.of("gone-7"), true))),
                        new DependencyChanges.Dependency(
                            "maven", "pom.xml", "io.quarkus.platform:quarkus-bom", "3.40.0",
                            "3.40.1", null, List.of()))),
                new DependencyChanges.Commit(
                    CHORE_BUMP,
                    List.of(
                        new DependencyChanges.Dependency(
                            "npm", "package.json", "@elsewhere/lib", "1.0.0", "1.1.0",
                            "elsewhere-jslib",
                            List.of(new DependencyChanges.Version("1.1.0", null, List.of(), false)))))));

    ReleaseRequestDependencyChangesDto dto =
        changes()
            .of(
                "p-contract",
                folded(
                    commit(CHORE_BUMP, "chore(x-1): bump(x-1): 1 dependencies", false),
                    commit(BUMP, "bump(x-2): 2 dependencies", false)));

    assertEquals(FOLD, dto.mergedSha());
    assertNull(dto.detail());
    assertEquals(
        List.of(
            new ReleaseDependencyChangeDto(
                CHORE_BUMP, "npm", "package.json", "@elsewhere/lib", "1.0.0", "1.1.0",
                "elsewhere-jslib",
                List.of(new ReleaseDependencyVersionDto("1.1.0", null, null, false, List.of()))),
            new ReleaseDependencyChangeDto(
                BUMP, "maven", "service/pom.xml", "eu.wohlben.qits:contract-javalib", "1", "3",
                "contract-javalib",
                List.of(
                    new ReleaseDependencyVersionDto(
                        "2", "contract-javalib-rr-4", "contract", true,
                        List.of(
                            new ReleaseDependencyTicketDto(
                                "contract-12", "Round totals half to even", "contract"))),
                    new ReleaseDependencyVersionDto(
                        "3", "contract-javalib-rr-5", "contract", true,
                        List.of(new ReleaseDependencyTicketDto("gone-7", null, null))))),
            new ReleaseDependencyChangeDto(
                BUMP, "maven", "pom.xml", "io.quarkus.platform:quarkus-bom", "3.40.0", "3.40.1",
                null, List.of())),
        dto.dependencies());
  }

  @Test
  void anUnansweringMaintenanceIsADetailNeverAnError() {
    answer = DependencyChanges.Answer.failed("HTTP 503");

    ReleaseRequestDependencyChangesDto dto =
        changes().of("p-contract", folded(commit(BUMP, "bump(x-2): 2 dependencies", false)));

    assertEquals(FOLD, dto.mergedSha());
    assertTrue(dto.dependencies().isEmpty());
    assertEquals("qits-maintenance did not answer: HTTP 503", dto.detail());
  }

  @Test
  void aThrowingPortIsTheSameDetail() {
    ReleaseDependencyChanges bean = changes();
    bean.port =
        new FixedInstance<>(
            shas -> {
              throw new IllegalStateException("boom");
            });

    ReleaseRequestDependencyChangesDto dto =
        bean.of("p-contract", folded(commit(BUMP, "bump(x-2): 2 dependencies", false)));

    assertTrue(dto.dependencies().isEmpty());
    assertTrue(dto.detail().startsWith("qits-maintenance did not answer: "), dto.detail());
  }

  @Test
  void aFoldWithNoBumpCommitIsEmptyAndAsksNobody() {
    ReleaseRequestDependencyChangesDto dto =
        changes().of("p-contract", folded(commit(WORK, "Add the CSV export", false)));

    assertTrue(dto.dependencies().isEmpty());
    assertEquals("The fold carries no dependency bump", dto.detail());
    assertTrue(asked.isEmpty());
  }

  @Test
  void aBumpMaintenanceDoesNotKnowIsNoBump() {
    ReleaseRequestDependencyChangesDto dto =
        changes().of("p-contract", folded(commit(BUMP, "bump(x-2): 2 dependencies", false)));

    assertTrue(dto.dependencies().isEmpty());
    assertEquals("The fold carries no dependency bump", dto.detail());
  }

  @Test
  void nothingFoldedAndAnEmptyFoldKeepTheirSentences() {
    ReleaseRequestDependencyChangesDto unfolded =
        changes().of("p-contract", new ReleaseRequestCommitsDto(null, List.of(), "x"));
    assertNull(unfolded.mergedSha());
    assertEquals("Nothing has been folded yet", unfolded.detail());

    ReleaseRequestDependencyChangesDto pruned =
        changes()
            .of(
                "p-contract",
                new ReleaseRequestCommitsDto(
                    FOLD, List.of(), "The fold is no longer in the repository's history"));
    assertEquals("The fold is no longer in the repository's history", pruned.detail());
    assertTrue(asked.isEmpty());
  }

  @Test
  void atMostFiftyBumpsAreAskedAboutAndTheDetailSaysSo() {
    List<CommitDto> commits = new ArrayList<>();
    for (int i = 0; i < 52; i++) {
      commits.add(commit(String.format("%040x", i), "bump(x-" + i + "): 1 dependencies", false));
    }
    answer =
        DependencyChanges.Answer.of(
            List.of(
                new DependencyChanges.Commit(
                    String.format("%040x", 0),
                    List.of(
                        new DependencyChanges.Dependency(
                            "maven", "pom.xml", "a:b", "1", "2", null, List.of())))));

    ReleaseRequestDependencyChangesDto dto =
        changes().of("p-contract", new ReleaseRequestCommitsDto(FOLD, commits, null));

    assertEquals(50, asked.get(0).size());
    assertEquals(1, dto.dependencies().size());
    assertEquals("The fold carries 52 dependency bumps; the newest 50 are listed", dto.detail());
  }
}
