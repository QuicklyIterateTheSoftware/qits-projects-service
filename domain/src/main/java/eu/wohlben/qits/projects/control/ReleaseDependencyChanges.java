package eu.wohlben.qits.projects.control;

import eu.wohlben.qits.projects.control.approval.BranchWorkItems;
import eu.wohlben.qits.projects.dto.CommitDto;
import eu.wohlben.qits.projects.dto.ReleaseDependencyChangeDto;
import eu.wohlben.qits.projects.dto.ReleaseDependencyTicketDto;
import eu.wohlben.qits.projects.dto.ReleaseDependencyVersionDto;
import eu.wohlben.qits.projects.dto.ReleaseRequestCommitsDto;
import eu.wohlben.qits.projects.dto.ReleaseRequestDependencyChangesDto;
import eu.wohlben.qits.projects.entity.RepositoryName;
import eu.wohlben.qits.projects.persistence.ProjectRepository;
import eu.wohlben.qits.projects.persistence.RepositoryNameRepository;
import io.quarkus.narayana.jta.QuarkusTransaction;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.regex.Pattern;
import org.jboss.logging.Logger;

/**
 * <b>What the dependency bumps in a release request's fold moved</b> (qits-2995, epic qits-2913):
 * the read behind {@code GET …/release-requests/{requestId}/dependency-changes}, which {@link
 * ReleaseRequests#dependencyChanges} hands the fold's commits.
 *
 * <ol>
 *   <li>The bump commits are the fold's own commits — not its fold merges — whose first line
 *       matches {@link #BUMP_SUBJECT}: {@code bump(qits-2844): 2 dependencies}, also behind a
 *       {@code chore(…): } prefix. At most {@link DependencyChanges#MAX_SHAS}, the newest.
 *   <li>qits-maintenance says what each moved ({@link DependencyChanges}).
 *   <li>One entry per moved pin, in the fold's commit order and then the bump's own; each upstream
 *       release labelled with the project of the repository that released it, each ticket with its
 *       title and project as this service knows them.
 * </ol>
 *
 * <p><b>Decoration, never an error.</b> qits-maintenance unreachable, unconfigured or refusing is an
 * empty list and a {@code detail} naming why — mirroring {@code ReleaseRequestChangesDto.detail} —
 * and an unknown repository or ticket is a null label rather than a missing entry.
 */
@ApplicationScoped
public class ReleaseDependencyChanges {

  private static final Logger LOG = Logger.getLogger(ReleaseDependencyChanges.class);

  /** A bump commit's subject: {@code bump(<ids>): <n> dependenc…}, alone or behind {@code x(…): }. */
  static final Pattern BUMP_SUBJECT = Pattern.compile("(?:^|: )bump\\([^)]*\\): \\d+ dependenc");

  static final String NOTHING_FOLDED = "Nothing has been folded yet";

  static final String NO_BUMP = "The fold carries no dependency bump";

  static final String NOT_ANSWERED = "qits-maintenance did not answer: ";

  @Inject Instance<DependencyChanges> port;

  @Inject Instance<BranchWorkItems> workItems;

  @Inject RepositoryNameRepository names;

  @Inject ProjectRepository projects;

  /**
   * The dependency changes of the fold {@code folded} lists, for a request of {@code projectId} —
   * the project whose repository of an upstream's name is preferred where several projects have
   * one.
   */
  public ReleaseRequestDependencyChangesDto of(String projectId, ReleaseRequestCommitsDto folded) {
    String mergedSha = folded.mergedSha();
    if (mergedSha == null) {
      return new ReleaseRequestDependencyChangesDto(null, List.of(), NOTHING_FOLDED);
    }
    if (folded.commits().isEmpty() && folded.detail() != null) {
      // The fold pruned out of history, or one that brought nothing in: the commits read's own
      // sentence says it better than ours could.
      return new ReleaseRequestDependencyChangesDto(mergedSha, List.of(), folded.detail());
    }
    List<String> bumps = bumpCommits(folded.commits());
    if (bumps.isEmpty()) {
      return new ReleaseRequestDependencyChangesDto(mergedSha, List.of(), NO_BUMP);
    }
    String partial = null;
    if (bumps.size() > DependencyChanges.MAX_SHAS) {
      partial =
          "The fold carries "
              + bumps.size()
              + " dependency bumps; the newest "
              + DependencyChanges.MAX_SHAS
              + " are listed";
      bumps = List.copyOf(bumps.subList(0, DependencyChanges.MAX_SHAS));
    }
    DependencyChanges.Answer answer = ask(bumps);
    if (!answer.answered()) {
      return new ReleaseRequestDependencyChangesDto(
          mergedSha, List.of(), NOT_ANSWERED + answer.failure());
    }
    Map<String, DependencyChanges.Commit> bySha = new HashMap<>();
    answer.commits().forEach(commit -> bySha.putIfAbsent(commit.sha(), commit));
    Map<String, Optional<String>> slugs = new HashMap<>();
    Map<String, ReleaseDependencyTicketDto> tickets = new HashMap<>();
    List<ReleaseDependencyChangeDto> out = new ArrayList<>();
    for (String sha : bumps) {
      DependencyChanges.Commit commit = bySha.get(sha);
      if (commit == null) {
        continue;
      }
      for (DependencyChanges.Dependency dependency : commit.dependencies()) {
        List<ReleaseDependencyVersionDto> versions = new ArrayList<>();
        String upstream = dependency.upstreamRepository();
        for (DependencyChanges.Version version : dependency.versions()) {
          String slug =
              upstream == null
                  ? null
                  : slugs
                      .computeIfAbsent(upstream, name -> upstreamProjectSlug(projectId, name))
                      .orElse(null);
          List<ReleaseDependencyTicketDto> named =
              version.tickets().stream()
                  .filter(Objects::nonNull)
                  .map(id -> tickets.computeIfAbsent(id, this::ticket))
                  .toList();
          versions.add(
              new ReleaseDependencyVersionDto(
                  version.version(),
                  version.releaseRequestQualifiedId(),
                  slug,
                  version.ticketsRead(),
                  named));
        }
        out.add(
            new ReleaseDependencyChangeDto(
                sha,
                dependency.ecosystem(),
                dependency.manifestPath(),
                dependency.name(),
                dependency.from(),
                dependency.to(),
                upstream,
                List.copyOf(versions)));
      }
    }
    if (out.isEmpty()) {
      return new ReleaseRequestDependencyChangesDto(mergedSha, List.of(), NO_BUMP);
    }
    return new ReleaseRequestDependencyChangesDto(mergedSha, List.copyOf(out), partial);
  }

  /** The fold's own bump commits, in its order: every commit not a fold merge, by its subject. */
  static List<String> bumpCommits(List<CommitDto> commits) {
    return commits.stream()
        .filter(commit -> !commit.fold())
        .filter(commit -> isBump(commit.message()))
        .map(CommitDto::hash)
        .distinct()
        .toList();
  }

  /** Whether {@code message}'s first line reads as a bump commit's subject. */
  static boolean isBump(String message) {
    if (message == null) {
      return false;
    }
    int newline = message.indexOf('\n');
    String subject = newline < 0 ? message : message.substring(0, newline);
    return BUMP_SUBJECT.matcher(subject.strip()).find();
  }

  private DependencyChanges.Answer ask(List<String> shas) {
    if (!port.isResolvable()) {
      return DependencyChanges.Answer.failed("no client is deployed");
    }
    try {
      return port.get().of(shas);
    } catch (RuntimeException e) {
      // The port promises never to throw; a label is never worth a failed read.
      LOG.warnf(e, "Could not read the dependency changes from qits-maintenance");
      return DependencyChanges.Answer.failed(e.toString());
    }
  }

  /**
   * The slug of the project whose repository is called {@code name}: the request's own project
   * first, else the one project anywhere holding that name, else none (empty where no project or
   * several do).
   */
  Optional<String> upstreamProjectSlug(String projectId, String name) {
    try {
      return QuarkusTransaction.requiringNew()
          .call(
              () -> {
                if (projectId != null) {
                  Optional<String> own =
                      names
                          .findRepositoryByProjectAndName(projectId, name)
                          .map(repository -> repository.project.slug);
                  if (own.isPresent()) {
                    return own;
                  }
                }
                List<String> slugs =
                    names.find("name", name).<RepositoryName>stream()
                        .map(alias -> alias.project.slug)
                        .distinct()
                        .toList();
                return slugs.size() == 1 ? Optional.of(slugs.get(0)) : Optional.<String>empty();
              });
    } catch (RuntimeException e) {
      LOG.debugf(e, "Could not look up the repository %s", name);
      return Optional.empty();
    }
  }

  /** The ticket {@code qualifiedId} names, labelled; title and project null where it is unknown. */
  ReleaseDependencyTicketDto ticket(String qualifiedId) {
    Optional<BranchWorkItems.WorkItem> item = Optional.empty();
    if (workItems.isResolvable()) {
      try {
        item = workItems.get().itemOf(qualifiedId);
      } catch (RuntimeException e) {
        LOG.debugf(e, "Could not read the work item %s", qualifiedId);
      }
    }
    if (item.isEmpty()) {
      return new ReleaseDependencyTicketDto(qualifiedId, null, null);
    }
    BranchWorkItems.WorkItem found = item.get();
    return new ReleaseDependencyTicketDto(
        qualifiedId, found.title(), projectSlug(found.projectId()));
  }

  String projectSlug(String projectId) {
    if (projectId == null) {
      return null;
    }
    try {
      return QuarkusTransaction.requiringNew()
          .call(() -> projects.findByIdOptional(projectId).map(project -> project.slug))
          .orElse(null);
    } catch (RuntimeException e) {
      LOG.debugf(e, "Could not look up the project %s", projectId);
      return null;
    }
  }
}
