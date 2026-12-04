package eu.wohlben.qits.projects.control;

import eu.wohlben.qits.projects.error.BadRequestException;
import eu.wohlben.qits.projects.error.InternalServerErrorException;
import eu.wohlben.qits.projects.error.NotFoundException;
import eu.wohlben.qits.projects.dto.CommitChangesDto;
import eu.wohlben.qits.projects.dto.CommitDto;
import eu.wohlben.qits.projects.dto.CommitFileChangeDto;
import eu.wohlben.qits.projects.dto.CommitFileDiffDto;
import eu.wohlben.qits.projects.dto.CommitLogDto;
import eu.wohlben.qits.projects.entity.Repository;
import eu.wohlben.qits.projects.gitmirror.GitMirrorException;
import eu.wohlben.qits.projects.gitmirror.RepoMirror;
import eu.wohlben.qits.projects.persistence.ReleasedTagPendingMergeRepository;
import eu.wohlben.qits.projects.persistence.RepositoryRepository;
import io.quarkus.narayana.jta.QuarkusTransaction;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;
import java.io.File;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Reads the commit log for a branch, scoped to the commits unique to it. The "parent" a branch is
 * compared against is the parent of the workspace that owns the branch, falling back to the
 * repository's main branch when the branch isn't workspace-backed.
 */
@ApplicationScoped
public class CommitService {

  /** Field separator between log fields ({@code %x1f}); never appears in any single field. */
  private static final String FIELD_SEP = "\u001f";

  /**
   * Record separator ({@code %x1e}) prefixing each commit, so the per-commit file lists that {@code
   * --name-only} appends (each on its own line) can be split back apart.
   */
  private static final String RECORD_SEP = "\u001e";

  /** Hash, short hash, parents ({@code %P}, space-separated), author, email, date, subject. */
  private static final String LOG_FORMAT =
      "--format=%x1e%H%x1f%h%x1f%P%x1f%an%x1f%ae%x1f%cI%x1f%s";

  @Inject RepositoryRepository repositoryRepository;

  /**
   * SEAM (migration-plan.md §6): was {@code WorkspaceRepository}. The `workspace` table is
   * qits-workspaces', in another database — see {@link WorkspaceLookup} for the absent-behaviour
   * contract.
   */
  @Inject Instance<WorkspaceLookup> workspaces;

  @Inject GitExecutor git;

  @Inject GitMirrorRegistry gitMirrors;

  @Inject GitHostRepositories gitHostRepositories;

  /** Every release this service recorded: what a fold is read against ({@link #shippedBefore}). */
  @Inject ReleasedTagPendingMergeRepository releasedTags;

  /**
   * Lists the commits on {@code branch} that are not on its parent ({@code git log
   * parent..branch}). When the parent can't be resolved (or equals the branch) the full branch
   * history is returned instead, so the view degrades gracefully rather than erroring.
   */
  public CommitLogDto listCommits(String repoId, String branch) {
    // `branch` is user-supplied: reject blank or dash-leading names so a value like
    // "-D"/"--all" can't be smuggled to git as a flag (argv flag injection).
    if (branch == null || branch.isBlank() || branch.startsWith("-")) {
      throw new BadRequestException("Invalid branch name: " + branch);
    }

    Repository repo =
        repositoryRepository
            .findByIdOptional(repoId)
            .orElseThrow(() -> new NotFoundException("Repository not found: " + repoId));

    RepoMirror mirror = requireMirror(repoId);

    String parent = resolveParent(repoId, repo, branch);
    boolean usableParent =
        parent != null && !parent.isBlank() && !parent.startsWith("-") && !parent.equals(branch);
    String range = usableParent ? parent + ".." + branch : branch;

    try {
      // `--` terminates option parsing so the refspec is never read as a flag.
      String output =
          git.exec(mirror.gitDir().toFile(), "git", "log", "--name-only", LOG_FORMAT, range, "--");
      return new CommitLogDto(branch, usableParent ? parent : null, parseCommits(output));
    } catch (Exception e) {
      throw new InternalServerErrorException("Git log failed: " + e.getMessage());
    }
  }

  /**
   * Lists the commits a fast-forward or merge would bring into a workspace's branch from its parent
   * — the commits the parent has that the branch doesn't yet ({@code git log branch..parent}),
   * newest first. Returns an empty list when the workspace has no resolvable parent, is already up
   * to date, or the refs can't be read. Used for the "commits about to be pulled in" hover popover.
   */
  public CommitLogDto listIncomingCommits(String repoId, String workspaceId) {
    repositoryRepository
        .findByIdOptional(repoId)
        .orElseThrow(() -> new NotFoundException("Repository not found: " + repoId));
    WorkspaceLookup.WorkspaceView workspace =
        workspaces.isUnsatisfied()
            ? null
            : workspaces.get().findActive(repoId, workspaceId).orElse(null);
    if (workspace == null) {
      // With no workspaces implementation wired in there is no such workspace as far as this
      // context can tell — the same 404 an unknown id already produced.
      throw new NotFoundException("Workspace not found: " + workspaceId);
    }

    RepoMirror mirror = requireMirror(repoId);

    // The branch is the workspace's stored column (there is no host checkout to read it from — the
    // checkout lives in the container). The log range below runs against the mirror, which holds
    // every workspace branch as a ref.
    String branch = workspace.branch();
    String parent = workspace.parent();
    boolean usable =
        branch != null
            && !branch.isBlank()
            && !branch.startsWith("-")
            && parent != null
            && !parent.isBlank()
            && !parent.startsWith("-")
            && !parent.equals(branch);
    if (!usable) {
      return new CommitLogDto(branch, null, List.of());
    }

    // `branch..parent` = commits reachable from the parent but not the branch — exactly what a
    // fast-forward (or merge) would add. `--` terminates options so the range can't be read as
    // flag.
    String range = branch + ".." + parent;
    try {
      String output =
          git.exec(mirror.gitDir().toFile(), "git", "log", "--name-only", LOG_FORMAT, range, "--");
      return new CommitLogDto(branch, parent, parseCommits(output));
    } catch (Exception e) {
      throw new InternalServerErrorException("Git log failed: " + e.getMessage());
    }
  }

  /**
   * What a merge commit brought in, and whether the commit is still there to be asked.
   *
   * @param present whether the mirror holds the merge object at all. False is an ordinary answer
   *     rather than a failure: a release request that was withdrawn has had its backing branch
   *     deleted, and a fold nothing references is pruned by the git host's own housekeeping.
   * @param commits the commits in the range, newest first; empty on a fold that added nothing
   */
  public record MergeRange(boolean present, List<CommitDto> commits) {}

  /**
   * The commit each of {@code refs} points at in the repository's mirror, keyed by the full ref; a
   * ref the mirror does not hold is absent. An annotated tag answers the commit it tags.
   */
  public Map<String, String> resolveRefs(String repoId, List<String> refs) {
    if (refs.isEmpty()) {
      return Map.of();
    }
    RepoMirror mirror = requireMirror(repoId);
    List<String> command =
        new ArrayList<>(
            List.of(
                "git",
                "for-each-ref",
                "--format=%(refname)%09%(objectname)%09%(*objectname)",
                "--"));
    command.addAll(refs);
    try {
      String output = git.exec(mirror.gitDir().toFile(), command.toArray(String[]::new));
      Map<String, String> out = new java.util.HashMap<>();
      for (String line : output.split("\n")) {
        String[] f = line.split("\t", -1);
        if (f.length == 3 && refs.contains(f[0])) {
          out.put(f[0], f[2].isBlank() ? f[1] : f[2]);
        }
      }
      return out;
    } catch (Exception e) {
      throw new InternalServerErrorException("Git for-each-ref failed: " + e.getMessage());
    }
  }

  /** Whether {@code sha} has two or more parents in the repository's mirror; false if unknown. */
  public boolean isMerge(String repoId, String sha) {
    requireRef(sha, "commit");
    RepoMirror mirror = requireMirror(repoId);
    try {
      GitExecutor.ExecResult result =
          git.execAllowNonZero(
              mirror.gitDir().toFile(), "git", "rev-list", "--parents", "-n", "1", sha, "--");
      return result.exitCode() == 0 && result.output().trim().split(" ").length > 2;
    } catch (Exception e) {
      return false;
    }
  }

  /**
   * The commits a release request's fold merged: everything the fold reaches that no earlier
   * release shipped.
   *
   * <p><b>The base is the earlier releases, not {@code ^1} and not {@code main}.</b> {@code ^1..}
   * under-reports twice over: a re-folded request's first parent is its own <em>previous fold</em>
   * (so the range shrinks to whatever the last re-fold added), and a first fold with nothing on the
   * target fast-forwards onto a source head (so there is no fold commit to have parents at all).
   * {@code main} as it stands now answers differently every time somebody else releases, and
   * nothing at all once this release itself reaches it. What is stable is the platform's own
   * invariant: {@code main} only ever advances by merging released commits — so "already shipped"
   * IS "reachable from an earlier release", and the honest range is the fold minus every release
   * that does not contain it. A release that <em>does</em> contain the fold is this release itself
   * or a later one, and subtracting it would erase the answer.
   *
   * <p><b>The recorded releases are the authority, the tags only a fallback</b> (qits-1211). {@code
   * TagCollector} deletes old release tags on purpose and the mirror prunes them with the host, so
   * a base built from tags alone reaches further back every night: an older request's range first
   * stretches to the oldest tag left, then — once every remaining tag contains the fold — to the
   * whole history. {@code released_tag_pending_merge} keeps every release's commit for ever, so
   * those are subtracted as bare shas; the tags still in the mirror are subtracted beside them,
   * which covers releases older than that table and a tag cut by hand. See {@link #shippedBefore}.
   *
   * <p>Two consequences are deliberate. A sibling release folded in as an implicit source is
   * excluded — its release does not contain this fold, so its commits read as shipped, which they
   * are. And a repository that has never released answers its whole history, because its first
   * release ships exactly that.
   *
   * <p><b>A missing object is an answer, never a 500.</b> The fold is probed with {@code cat-file
   * -e} first, because {@code git log} against an unknown rev exits non-zero the same way a real
   * failure does and the caller must be able to tell "that commit is gone" from "the read broke".
   * The same holds one level down: a recorded release the mirror does not hold is left out of the
   * base rather than handed to {@code git log}.
   */
  public MergeRange listMergeRange(String repoId, String mergedSha) {
    requireRef(mergedSha, "commit");
    RepoMirror mirror = requireMirror(repoId);
    try {
      GitExecutor.ExecResult probe =
          git.execAllowNonZero(
              mirror.gitDir().toFile(), "git", "cat-file", "-e", mergedSha + "^{commit}");
      if (probe.exitCode() != 0) {
        return new MergeRange(false, List.of());
      }
      List<String> command = new ArrayList<>();
      command.addAll(List.of("git", "log", "--name-only", LOG_FORMAT, mergedSha));
      for (Shipped shipped : shippedBefore(repoId, mirror, mergedSha)) {
        command.add("^" + shipped.rev());
      }
      // `--` terminates option parsing so no rev is ever read as a flag.
      command.add("--");
      String output = git.exec(mirror.gitDir().toFile(), command.toArray(String[]::new));
      return new MergeRange(true, parseCommits(output));
    } catch (Exception e) {
      throw new InternalServerErrorException("Git log failed: " + e.getMessage());
    }
  }

  /**
   * The one commit a fold's diff is taken against, and whether the fold is there to be asked at all.
   *
   * @param present whether the mirror holds the fold object — same ordinary answer as {@link
   *     MergeRange#present()}, for the same reasons (a withdrawn request's branch is deleted, and a
   *     fold nothing references is pruned)
   * @param base the commit to diff against, or null for the empty tree ({@link #EMPTY_TREE}) — a
   *     repository that has never released has no earlier release to stand on
   * @param baseTag the release the base was resolved from, by its version, so a page can say "since
   *     2026.910.180413" rather than print a sha — whether or not that tag still exists. Null
   *     exactly when {@code base} is null.
   */
  public record MergeDiffBase(boolean present, String base, String baseTag) {}

  /**
   * The diff base for a release request's fold: {@code merge-base(mergedSha, newest earlier release
   * that does not contain it)}, or null — the empty tree — when the repository has never released.
   *
   * <p><b>It is not {@code mergedSha^1}.</b> A re-folded request's first parent is its own previous
   * fold, so {@code ^1} shows only what the last push added; and a fold whose sources are all
   * contained in one head is a fast-forward, writing no merge commit at all, so {@code ^1} is then
   * just the branch's own previous commit. Worse, {@code git diff-tree} against a merge commit with
   * no base takes the first parent and reports <em>nothing</em> — a silently empty answer for the
   * octopus case this exists for.
   *
   * <p><b>It is not the same base {@link #listMergeRange} uses.</b> That answers a commit
   * <em>list</em> with the same invariant but expressed as N negative tips, which a diff cannot
   * express: one diff has one base tree, so the set is resolved to a single commit. The two agree
   * in the ordinary case; where they differ <b>the commit list is the authority</b> and this read
   * names the base it actually used.
   *
   * <p><b>It is not {@code merge-base(mergedSha, main)}</b>, however identical the answer looks
   * today. {@code main} only ever advances by merging released commits, so the newest
   * non-containing release <em>is</em> the main the fold was built on — until this release reaches
   * {@code main}, at which point that merge base collapses to {@code mergedSha} itself and the
   * whole diff goes empty. A released request's page is read months later, so that is not an edge
   * case.
   *
   * <p>The set is {@link #listMergeRange}'s — the recorded releases first, the tags still in the
   * mirror as a fallback — and for the same reason: the tag a page was diffed against yesterday may
   * be one {@code TagCollector} deleted last night. The newest is newest <b>by time, never by
   * name</b>: a recorded release by its {@code releasedAt}, a tag by its {@code creatordate}, the
   * later of the two winning. The names are the platform's calvers today and this arithmetic must
   * not depend on that staying true.
   *
   * <p>Unrelated histories are the one case where a release exists and no merge base does ({@code
   * merge-base} exits non-zero); that answers the empty tree too, which is what a fold sharing no
   * history with any release has in fact added. It is also the failing-closed answer (qits-3134):
   * the empty tree over-reports, so a fold-reading approval is asked rather than skipped.
   */
  public MergeDiffBase resolveDiffBase(String repoId, String mergedSha) {
    requireRef(mergedSha, "commit");
    RepoMirror mirror = requireMirror(repoId);
    try {
      GitExecutor.ExecResult probe =
          git.execAllowNonZero(
              mirror.gitDir().toFile(), "git", "cat-file", "-e", mergedSha + "^{commit}");
      if (probe.exitCode() != 0) {
        return new MergeDiffBase(false, null, null);
      }
      Shipped newest =
          shippedBefore(repoId, mirror, mergedSha).stream()
              .max(Comparator.comparing(Shipped::at))
              .orElse(null);
      if (newest == null) {
        return new MergeDiffBase(true, null, null);
      }
      GitExecutor.ExecResult mergeBase =
          git.execAllowNonZero(
              mirror.gitDir().toFile(), "git", "merge-base", newest.rev(), mergedSha, "--");
      if (mergeBase.exitCode() != 0 || mergeBase.output().isBlank()) {
        return new MergeDiffBase(true, null, null);
      }
      return new MergeDiffBase(true, mergeBase.output().trim(), newest.version());
    } catch (Exception e) {
      throw new InternalServerErrorException("Git merge-base failed: " + e.getMessage());
    }
  }

  /**
   * One earlier release, as a fold's base subtracts it.
   *
   * @param rev what git is handed: a recorded release's bare sha, or a tag's full {@code
   *     refs/tags/…} spelling, so a tag can never be read as anything else
   * @param version the version it names — the row's {@code tagName}, or the tag's own name
   * @param at when it was cut — the row's {@code releasedAt}, or the tag's {@code creatordate}
   */
  private record Shipped(String rev, String version, Instant at) {}

  /**
   * Git's empty tree ({@code git hash-object -t tree /dev/null}), which every SHA-1 repository
   * knows without storing it: the base a null diff base stands for (qits-3134).
   */
  static final String EMPTY_TREE = "4b825dc642cb6eb9a060e54bf8d69288fbee4904";

  /** A full object id, the only shape a recorded sha is handed to git in. */
  private static final Pattern FULL_SHA = Pattern.compile("[0-9a-f]{40}");

  /**
   * <b>Every earlier release that does not contain {@code mergedSha}</b> — the set {@link
   * #listMergeRange} subtracts and {@link #resolveDiffBase} picks the newest of.
   *
   * <p>Two sources, and the order is the authority. First the repository's recorded releases
   * ({@link ReleasedTagPendingMergeRepository#listByRepository}), which are never deleted; then the
   * release tags still in the mirror, which {@code TagCollector} thins out nightly but which are
   * the only record of a release older than that table, or of a tag cut by hand. A release present
   * in both is subtracted twice, which costs git nothing.
   *
   * <p>A recorded sha is kept only when the mirror holds it as a commit and it does not contain the
   * fold. Absent is ordinary — history rewritten on the host, or a row from before a re-clone — and
   * is skipped rather than handed to {@code git log}, which would fail the whole read for one
   * unreachable release. Containing the fold is the request's own release, or a later one that
   * folded it in; subtracting either would erase the answer. Both questions are one git call each
   * rather than one per row: {@code rev-list --no-walk --ignore-missing} lists the present ones,
   * and {@code rev-list --ancestry-path ^mergedSha} lists exactly the commits that descend from
   * the fold, so a candidate in that list (or the fold itself) contains it.
   *
   * <p>The rows are read in a transaction of their own: everything else here is git, run outside
   * one, and a page read must not hold a connection while the mirror walks history.
   */
  private List<Shipped> shippedBefore(String repoId, RepoMirror mirror, String mergedSha)
      throws Exception {
    File gitDir = mirror.gitDir().toFile();
    List<Shipped> shipped = new ArrayList<>();

    Map<String, Shipped> recorded = new LinkedHashMap<>();
    for (Shipped row :
        QuarkusTransaction.requiringNew()
            .call(
                () ->
                    releasedTags.listByRepository(repoId).stream()
                        .map(r -> new Shipped(r.releasedSha, r.tagName, r.releasedAt))
                        .toList())) {
      if (row.rev() != null && FULL_SHA.matcher(row.rev()).matches() && row.at() != null) {
        recorded.put(row.rev(), row);
      }
    }
    if (!recorded.isEmpty()) {
      List<String> present =
          new ArrayList<>(List.of("git", "rev-list", "--no-walk", "--ignore-missing"));
      for (String sha : recorded.keySet()) {
        present.add(sha + "^{commit}");
      }
      present.add("--");
      Set<String> held = lines(git.exec(gitDir, present.toArray(String[]::new)));
      recorded.keySet().retainAll(held);
    }
    if (!recorded.isEmpty()) {
      List<String> descendants =
          new ArrayList<>(List.of("git", "rev-list", "--ancestry-path", "^" + mergedSha));
      descendants.addAll(recorded.keySet());
      descendants.add("--");
      Set<String> containing = lines(git.exec(gitDir, descendants.toArray(String[]::new)));
      containing.add(mergedSha);
      recorded.keySet().removeAll(containing);
      shipped.addAll(recorded.values());
    }

    for (String line :
        git.exec(
                gitDir,
                "git",
                "for-each-ref",
                "--no-contains",
                mergedSha,
                "--format=%(refname)%09%(creatordate:unix)",
                "refs/tags")
            .split("\n")) {
      String[] f = line.split("\t", -1);
      if (f.length == 2 && f[0].startsWith("refs/tags/") && !f[1].isBlank()) {
        shipped.add(
            new Shipped(
                f[0],
                f[0].substring("refs/tags/".length()),
                Instant.ofEpochSecond(Long.parseLong(f[1].trim()))));
      }
    }
    return shipped;
  }

  /** The non-blank lines of a git answer, trimmed. */
  private static Set<String> lines(String output) {
    Set<String> out = new LinkedHashSet<>();
    for (String line : output.split("\n")) {
      if (!line.isBlank()) {
        out.add(line.trim());
      }
    }
    return out;
  }

  /**
   * The files one commit changed, as the {@code listCommitChanges} endpoint answers them: against
   * the explicit {@code parent} when given (echoed as given), otherwise against the commit's first
   * parent, <b>resolved here</b> to a sha and answered as {@code parent} — {@code null} only for a
   * root commit, which is diffed against the empty tree.
   *
   * <p>The resolution is not cosmetic. {@code git diff-tree --root <merge>} with no base prints
   * nothing at all, so a merge commit read without one answered {@code files: []} however much it
   * changed (qits-1793). {@link #listChanges(String, String, String)} keeps its own meaning of a
   * null base — "never released, the empty tree" for {@link ReleaseRequests} and {@link
   * MirrorFoldChanges} — which is why the endpoint resolves here rather than there.
   */
  public CommitChangesDto listCommitChanges(String repoId, String commit, String parent) {
    return listChanges(repoId, commit, givenOrFirstParent(repoId, commit, parent));
  }

  /**
   * The patch of one file in one commit, as the {@code getCommitFileDiff} endpoint answers it:
   * against the same base {@link #listCommitChanges} resolves, so a merge commit's file has a patch
   * rather than an empty {@code diff}.
   */
  public CommitFileDiffDto commitFileDiff(
      String repoId, String commit, String parent, String path) {
    return getFileDiff(repoId, commit, givenOrFirstParent(repoId, commit, parent), path);
  }

  /**
   * The explicit {@code parent} as given, or {@code commit}'s first parent resolved in the mirror
   * ({@code rev-parse --verify -q <commit>^1^{commit}}); {@code null} when there is none, i.e. a
   * root commit. A commit that names nothing also answers {@code null}, and the diff that follows
   * fails it as it always has.
   */
  private String givenOrFirstParent(String repoId, String commit, String parent) {
    requireRef(commit, "commit");
    String given = normalizeParent(parent);
    if (given != null) {
      return given;
    }
    RepoMirror mirror = requireMirror(repoId);
    try {
      GitExecutor.ExecResult firstParent =
          git.execAllowNonZero(
              mirror.gitDir().toFile(),
              "git",
              "rev-parse",
              "--verify",
              "-q",
              commit + "^1^{commit}");
      return firstParent.exitCode() == 0 && !firstParent.output().isBlank()
          ? firstParent.output().trim()
          : null;
    } catch (Exception e) {
      throw new InternalServerErrorException("Git rev-parse failed: " + e.getMessage());
    }
  }

  /**
   * Lists the files a commit changed relative to its diff base. The base is the explicit {@code
   * parent} when given, otherwise <b>the empty tree</b> ({@link #EMPTY_TREE}), so every path the
   * commit holds reads as added. That is the internal callers' contract, where a null base means
   * "never released" (or no merge base with any release); {@code parent} in the result is the base
   * as passed, so {@code null} here. The endpoint resolves the first parent first, through {@link
   * #listCommitChanges}, and passes null only for a root commit, where the empty tree is its parent.
   *
   * <p><b>Never {@code --root}</b> (qits-3134). {@code git diff-tree --root <commit>} means the empty
   * tree only when the commit IS a root; for any other commit it diffs against the first parent,
   * and for a merge it prints nothing. A never-released repository's re-fold was read that way, so
   * its approvals saw only the last push and a {@code .config/qits/} change from an earlier fold
   * went unapproved.
   */
  public CommitChangesDto listChanges(String repoId, String commit, String parent) {
    return listChanges(repoId, commit, parent, null);
  }

  /**
   * {@link #listChanges(String, String, String)} narrowed to a single {@code pathspec}, for a caller
   * that already knows which entry it is asking about and must not pay for the whole tree's diff to
   * find out what that entry is. A path that the commit did not touch answers an empty list, which
   * is the honest answer rather than an error.
   *
   * <p><b>The read is {@code --raw -z}, and both flags are load-bearing.</b>
   *
   * <p>{@code --raw} is what carries the tree <em>modes</em> and the two object ids. Without them a
   * gitlink is indistinguishable from a file: the change set said {@code MODIFIED
   * components/qits-ci/qits-ci-service} and the only way to discover that the entry was a {@code
   * 160000} at all was to fetch its patch and read the {@code Subproject commit} lines back out of
   * the text — the very opacity this read exists to remove.
   *
   * <p>{@code -z} is what makes the parse honest. {@code --name-status} separates its fields with a
   * tab and <b>git-quotes</b> any path holding a tab, a newline or a non-ASCII byte — wrapping it in
   * double quotes and C-escaping the offending bytes — so the old split-on-tab parser answered
   * {@code "sch\303\266n.txt"} for a path that is simply {@code schön.txt}, and could be made to
   * split a path in half outright. With {@code -z} every field is NUL-terminated and nothing is
   * quoted or escaped at all, so a path arrives as the bytes it is.
   *
   * <p>The framing, verified against git rather than assumed, is one flat run of NUL-terminated
   * fields with <b>no separator between records</b>:
   *
   * <pre>
   * :&lt;oldMode&gt; &lt;newMode&gt; &lt;oldSha&gt; &lt;newSha&gt; &lt;STATUS&gt; NUL &lt;path&gt; NUL
   * :100644 100644 587be6b… d735d34… M NUL a file.txt NUL
   * :100644 100644 d735d34… d735d34… R100 NUL a file.txt NUL renamed file.txt NUL
   * :160000 160000 f796365… 51a476a… M NUL sub/child NUL
   * </pre>
   *
   * The status sits inside the header field with no tab before it, and {@code R}/{@code C} carry a
   * second path field for the destination. That is why the parser walks fields rather than lines.
   */
  public CommitChangesDto listChanges(
      String repoId, String commit, String parent, String pathspec) {
    requireRef(commit, "commit");
    if (pathspec != null && (pathspec.isBlank() || pathspec.startsWith("-"))) {
      throw new BadRequestException("Invalid path: " + pathspec);
    }
    String base = normalizeParent(parent);
    RepoMirror mirror = requireMirror(repoId);

    List<String> cmd =
        new ArrayList<>(List.of("git", "diff-tree", "-r", "--raw", "-M", "-z", "--no-commit-id"));
    cmd.add(base != null ? base : EMPTY_TREE);
    cmd.add(commit);
    cmd.add("--"); // terminate options so refs/paths can't be read as flags
    if (pathspec != null) {
      cmd.add(pathspec);
    }

    try {
      String output = git.exec(mirror.gitDir().toFile(), cmd.toArray(String[]::new));
      return new CommitChangesDto(commit, base, parseChanges(output));
    } catch (Exception e) {
      throw new InternalServerErrorException("Git diff-tree failed: " + e.getMessage());
    }
  }

  /**
   * The commits in {@code from..to} — what {@code to} reaches that {@code from} does not — newest
   * first, in exactly the shape {@link #listMergeRange} answers.
   *
   * <p>It exists for the one question a wrapper's gitlink asks: the pair of pins says the submodule
   * moved from one commit to another, and what a person wants to read is the <em>sibling's</em>
   * commits in between. The range is one-sided on purpose — {@code from..to} is "what the new pin
   * adds", not the symmetric difference — so a pin that moved sideways onto a rebuilt branch answers
   * what it brings rather than a list mixing in what it dropped. The caller is the one holding the
   * context to say so, and {@link ReleaseRequests} does say so, in a sentence, when {@code from} is
   * not an ancestor of {@code to}.
   *
   * <p>A rev that names nothing is the caller's to rule out first — this method's non-zero exit is
   * an {@code InternalServerErrorException} like every other broken git read, and "that pin is not
   * in this repository's history" is a fact a caller should be answering with a sentence rather than
   * discovering here.
   */
  public List<CommitDto> listCommitRange(String repoId, String from, String to) {
    requireRef(from, "commit");
    requireRef(to, "commit");
    RepoMirror mirror = requireMirror(repoId);
    try {
      // `--` terminates option parsing so the range is never read as a flag.
      String output =
          git.exec(
              mirror.gitDir().toFile(),
              "git",
              "log",
              "--name-only",
              LOG_FORMAT,
              from + ".." + to,
              "--");
      return parseCommits(output);
    } catch (Exception e) {
      throw new InternalServerErrorException("Git log failed: " + e.getMessage());
    }
  }

  /**
   * {@link #readSubjectLog}'s format: {@link #LOG_FORMAT}'s fields with the <b>parents</b> ({@code
   * %P}, space-separated) after the short hash, which is what tells a merge from an ordinary commit.
   * A format of its own rather than a widened {@link #LOG_FORMAT}, because {@link CommitDto} is a
   * published contract and carries no parents.
   *
   * <p>The message is the raw one ({@code %B}), last, and cut at its first newline by the parser —
   * not {@code %s}, which joins a first paragraph's lines with spaces and so is not the first line
   * qits-githost's commit-message check reads (qits-706).
   */
  private static final String SUBJECT_LOG_FORMAT =
      "--format=%x1e%H%x1f%h%x1f%P%x1f%an%x1f%ae%x1f%cI%x1f%B";

  /**
   * One commit as the subject-compliance read sees it.
   *
   * @param parents how many parents it has — more than one is a merge
   * @param date the committer date, ISO-8601, as {@link CommitDto} carries it
   * @param subject the first line of the message, exactly: everything before its first {@code \n}
   */
  public record SubjectLine(
      String hash,
      String shortHash,
      int parents,
      String authorName,
      String authorEmail,
      String date,
      String subject) {}

  /**
   * The newest {@code limit} commits on a branch.
   *
   * @param branch the branch actually read — the repository's main branch when none was asked for
   * @param commits newest first, at most {@code limit}
   */
  public record SubjectLog(String branch, List<SubjectLine> commits) {}

  /**
   * The raw material of the commit-subject compliance read (qits-302): the last {@code limit}
   * commits reachable from {@code branch} — merges included, since telling them apart is the
   * reader's job — with their parent counts and authors. Classifying is not done here: the variants
   * live in the service module ({@code CommitMessageVariants}) and are read in one place only.
   *
   * <p>{@code branch} null or blank means the repository's main branch. A branch the mirror does not
   * hold is a 404 rather than the 500 a failed {@code git log} would be.
   */
  public SubjectLog readSubjectLog(String repoId, String branch, int limit) {
    Repository repo =
        repositoryRepository
            .findByIdOptional(repoId)
            .orElseThrow(() -> new NotFoundException("Repository not found: " + repoId));
    String read = branch == null || branch.isBlank() ? repo.mainBranch : branch;
    if (read == null || read.isBlank() || read.startsWith("-")) {
      throw new BadRequestException("Invalid branch name: " + read);
    }
    if (limit < 1) {
      throw new BadRequestException("Invalid limit: " + limit);
    }
    RepoMirror mirror = requireMirror(repoId);
    try {
      GitExecutor.ExecResult tip =
          git.execAllowNonZero(
              mirror.gitDir().toFile(),
              "git",
              "rev-parse",
              "--verify",
              "--quiet",
              read + "^{commit}");
      if (tip.exitCode() != 0 || tip.output().isBlank()) {
        throw new NotFoundException("Branch not found in " + repoId + ": " + read);
      }
      String sha = tip.output().trim();
      // The tip's sha rather than the name from here on, so the log reads one commit's history.
      String output =
          git.exec(
              mirror.gitDir().toFile(),
              "git",
              "log",
              SUBJECT_LOG_FORMAT,
              "-n",
              Integer.toString(limit),
              sha,
              "--");
      return new SubjectLog(read, parseSubjectLines(output));
    } catch (NotFoundException e) {
      throw e;
    } catch (Exception e) {
      throw new InternalServerErrorException("Git log failed: " + e.getMessage());
    }
  }

  /**
   * Parses {@link #SUBJECT_LOG_FORMAT}: one {@link #RECORD_SEP}-prefixed record per commit, the
   * message last and cut to its first line.
   */
  private List<SubjectLine> parseSubjectLines(String output) {
    List<SubjectLine> lines = new ArrayList<>();
    for (String block : output.split(RECORD_SEP)) {
      if (block.isBlank()) {
        continue;
      }
      // At most seven fields: the message is last and may hold anything, a separator included.
      String[] f = block.split(FIELD_SEP, 7);
      if (f.length != 7) {
        continue;
      }
      String parents = f[2].trim();
      int parentCount = parents.isEmpty() ? 0 : parents.split(" +").length;
      int newline = f[6].indexOf('\n');
      String firstLine = newline < 0 ? f[6] : f[6].substring(0, newline);
      lines.add(new SubjectLine(f[0], f[1], parentCount, f[3], f[4], f[5], firstLine));
    }
    return lines;
  }

  /**
   * Whether {@code repoId}'s mirror holds {@code sha} as a commit — the same {@code cat-file -e}
   * probe {@link #listMergeRange} opens with, exposed so a caller holding a pin read out of somebody
   * else's tree can tell "that commit is not here" from "the read broke". A blank or dash-leading
   * value is simply absent rather than a 400: a pin comes out of a tree entry, so refusing it would
   * turn a malformed manifest into an error page.
   */
  public boolean hasCommit(String repoId, String sha) {
    if (sha == null || sha.isBlank() || sha.startsWith("-")) {
      return false;
    }
    RepoMirror mirror = requireMirror(repoId);
    try {
      return git.execAllowNonZero(
                  mirror.gitDir().toFile(), "git", "cat-file", "-e", sha + "^{commit}")
              .exitCode()
          == 0;
    } catch (Exception e) {
      throw new InternalServerErrorException("Git cat-file failed: " + e.getMessage());
    }
  }

  /**
   * Whether {@code ancestor} is reachable from {@code descendant} in {@code repoId}. Both are
   * assumed present — probe with {@link #hasCommit} first, because {@code merge-base --is-ancestor}
   * exits non-zero for "no" and for "no such commit" alike, and this answers false to both.
   */
  public boolean isAncestor(String repoId, String ancestor, String descendant) {
    requireRef(ancestor, "commit");
    requireRef(descendant, "commit");
    RepoMirror mirror = requireMirror(repoId);
    try {
      return git.execAllowNonZero(
                  mirror.gitDir().toFile(),
                  "git",
                  "merge-base",
                  "--is-ancestor",
                  ancestor,
                  descendant,
                  "--")
              .exitCode()
          == 0;
    } catch (Exception e) {
      throw new InternalServerErrorException("Git merge-base failed: " + e.getMessage());
    }
  }

  /**
   * Whether a fold adds anything to the repository's main branch, and whether the fold is there to
   * be asked at all.
   *
   * @param present whether the mirror holds the fold object — {@link MergeDiffBase#present()}'s
   *     answer, for the same reasons
   * @param addsNothing whether the fold's tree is the tree of its merge base with {@code main}: the
   *     fold is {@code main}'s own head, an ancestor of it, or commits that net to no change. False
   *     whenever {@code present} is false
   */
  public record FoldAgainstMain(boolean present, boolean addsNothing) {}

  /**
   * {@code git diff main...mergedSha} asked for emptiness: the fold against its merge base with the
   * repository's main branch, the three-dot reading rather than a straight tree comparison with
   * {@code main}'s head, so that {@code main} advancing past a fold that already held nothing of its
   * own (a pending tag finalizing) does not turn "adds nothing" into "changes everything main gained
   * since". A fold sharing no history with {@code main} adds its whole tree. A {@code main} the
   * mirror does not hold is a failure to read, never an answer.
   *
   * <p>It is a different question from {@link #resolveDiffBase}, which diffs against the newest
   * release tag that does not contain the fold: a fold that fast-forwards onto {@code main}'s head is
   * contained by the tag that head carries, so that base is the release before it and the diff is the
   * last release's content rather than nothing.
   */
  public FoldAgainstMain foldAgainstMain(String repoId, String mergedSha) {
    requireRef(mergedSha, "commit");
    Repository repo =
        repositoryRepository
            .findByIdOptional(repoId)
            .orElseThrow(() -> new NotFoundException("Repository not found: " + repoId));
    String main =
        "refs/heads/"
            + (repo.mainBranch == null || repo.mainBranch.isBlank() ? "main" : repo.mainBranch);
    RepoMirror mirror = requireMirror(repoId);
    File dir = mirror.gitDir().toFile();
    try {
      if (git.execAllowNonZero(dir, "git", "cat-file", "-e", mergedSha + "^{commit}").exitCode()
          != 0) {
        return new FoldAgainstMain(false, false);
      }
      if (git.execAllowNonZero(dir, "git", "cat-file", "-e", main + "^{commit}").exitCode() != 0) {
        throw new IllegalStateException(main + " is not in the repository's mirror");
      }
      GitExecutor.ExecResult mergeBase =
          git.execAllowNonZero(dir, "git", "merge-base", main, mergedSha, "--");
      if (mergeBase.exitCode() != 0 || mergeBase.output().isBlank()) {
        return new FoldAgainstMain(true, false);
      }
      GitExecutor.ExecResult diff =
          git.execAllowNonZero(
              dir, "git", "diff-tree", "--quiet", mergeBase.output().trim(), mergedSha, "--");
      return switch (diff.exitCode()) {
        case 0 -> new FoldAgainstMain(true, true);
        case 1 -> new FoldAgainstMain(true, false);
        default ->
            throw new IllegalStateException(
                "git diff-tree exited " + diff.exitCode() + ": " + diff.output().trim());
      };
    } catch (IllegalStateException e) {
      throw e;
    } catch (Exception e) {
      throw new InternalServerErrorException("Git diff against main failed: " + e.getMessage());
    }
  }

  /**
   * The bytes of a blob at {@code revision:path} in {@code repoId}, or null when the revision holds
   * no such path.
   *
   * <p>Absent is an answer rather than a failure because the one caller is reading a wrapper's
   * {@code .gitmodules} at a fold, and a fold that declares no submodules at all is an ordinary
   * commit — the same reading {@link WrapperReconcileService}'s "an empty manifest is not a
   * manifest" rule already takes. {@code git show} spells "no such path in that tree" and "that
   * revision does not exist" as the same non-zero exit, and neither is worth a 500 here.
   */
  public String readBlob(String repoId, String revision, String path) {
    requireRef(revision, "commit");
    if (path == null || path.isBlank() || path.startsWith("-")) {
      throw new BadRequestException("Invalid path: " + path);
    }
    RepoMirror mirror = requireMirror(repoId);
    try {
      GitExecutor.ExecResult result =
          git.execAllowNonZero(mirror.gitDir().toFile(), "git", "show", revision + ":" + path);
      return result.exitCode() == 0 ? result.output() : null;
    } catch (Exception e) {
      throw new InternalServerErrorException("Git show failed: " + e.getMessage());
    }
  }

  /**
   * The content of the blob {@code blobSha} in {@code repoId}'s mirror ({@code git cat-file blob}).
   * Unlike {@link #readBlob}, a blob that is not there is a failure rather than an answer: the
   * caller holds the sha from a diff of this very repository, so its absence means the mirror is
   * behind, and the caller refreshes it.
   *
   * @throws InternalServerErrorException when the blob cannot be read
   */
  public String readBlobById(String repoId, String blobSha) {
    requireRef(blobSha, "blob");
    RepoMirror mirror = requireMirror(repoId);
    GitExecutor.ExecResult result;
    try {
      result =
          git.execAllowNonZero(mirror.gitDir().toFile(), "git", "cat-file", "blob", blobSha);
    } catch (Exception e) {
      throw new InternalServerErrorException("Git cat-file failed: " + e.getMessage());
    }
    if (result.exitCode() != 0) {
      throw new InternalServerErrorException("No blob " + blobSha + " in " + repoId);
    }
    return result.output();
  }

  /**
   * The unified diff of a single {@code path} in {@code commit}, relative to the same base as
   * {@link #listChanges} — a null base included, which is the empty tree.
   * The endpoint resolves the first parent first, through {@link #commitFileDiff}. The diff text is
   * empty when the file has no textual change (binary or pure rename).
   */
  public CommitFileDiffDto getFileDiff(String repoId, String commit, String parent, String path) {
    requireRef(commit, "commit");
    if (path == null || path.isBlank() || path.startsWith("-")) {
      throw new BadRequestException("Invalid path: " + path);
    }
    String base = normalizeParent(parent);
    RepoMirror mirror = requireMirror(repoId);

    List<String> cmd = new ArrayList<>(List.of("git", "diff-tree", "-p", "-M", "--no-commit-id"));
    cmd.add(base != null ? base : EMPTY_TREE);
    cmd.add(commit);
    cmd.add("--");
    cmd.add(path);

    try {
      String diff = git.exec(mirror.gitDir().toFile(), cmd.toArray(String[]::new));
      return new CommitFileDiffDto(path, changeTypeFromPatch(diff), diff);
    } catch (Exception e) {
      throw new InternalServerErrorException("Git diff-tree failed: " + e.getMessage());
    }
  }

  /**
   * Rejects null/blank/dash-leading refs so a value like {@code -D} can't be smuggled as a flag.
   */
  private void requireRef(String ref, String name) {
    if (ref == null || ref.isBlank() || ref.startsWith("-")) {
      throw new BadRequestException("Invalid " + name + ": " + ref);
    }
  }

  /** Null/blank parent means "no explicit base" (the empty tree); otherwise validate it. */
  private String normalizeParent(String parent) {
    if (parent == null || parent.isBlank()) {
      return null;
    }
    if (parent.startsWith("-")) {
      throw new BadRequestException("Invalid parent: " + parent);
    }
    return parent;
  }

  /**
   * The mirror for {@code repoId}, cloned from the git host on first use and refreshed when the
   * freshness window has lapsed — same rule as {@code RepositoryService#requireMirror}
   * (projects-volume-decoupling-plan.md §3.5). The row check is unchanged (a 404 for an unknown id).
   *
   * <p>A refresh failure is ambiguous between "no such repository on the host" and "the host is
   * unreachable": on failure only, {@link GitHostRepositories#find} disambiguates — absent is the
   * same 404 an unknown row already gives, present (or the host still refusing to say) is a 500.
   */
  private RepoMirror requireMirror(String repoId) {
    repositoryRepository
        .findByIdOptional(repoId)
        .orElseThrow(() -> new NotFoundException("Repository not found: " + repoId));
    RepoMirror mirror = gitMirrors.of(repoId);
    try {
      mirror.refresh();
    } catch (GitMirrorException e) {
      boolean existsOnHost;
      try {
        existsOnHost = gitHostRepositories.find(repoId).isPresent();
      } catch (GitHostException hostError) {
        throw new InternalServerErrorException(
            "Git host unreachable for " + repoId + ": " + hostError.getMessage());
      }
      if (!existsOnHost) {
        throw new NotFoundException("Repository not found on the git host: " + repoId);
      }
      throw new InternalServerErrorException(
          "Could not refresh the mirror for " + repoId + ": " + e.getMessage());
    }
    return mirror;
  }

  /**
   * Parses {@code diff-tree -r --raw -M -z --no-commit-id} — see {@link #listChanges(String, String,
   * String, String)} for the framing this walks and why it is not lines.
   *
   * <p>The whole output is one run of NUL-terminated fields with nothing between records, so the
   * only way to know where a record ends is to read its status: {@code R} and {@code C} take two
   * path fields, everything else takes one. Splitting on anything would be guessing, which is
   * precisely what the previous spelling did.
   */
  private List<CommitFileChangeDto> parseChanges(String output) {
    List<CommitFileChangeDto> files = new ArrayList<>();
    if (output == null || output.isEmpty()) {
      return files;
    }
    // -1 keeps the trailing empty the final NUL produces; it is skipped below like any other.
    String[] fields = output.split("\0", -1);
    int i = 0;
    while (i < fields.length) {
      String header = fields[i];
      if (header.isEmpty() || header.charAt(0) != ':') {
        // Anything that is not a header is either the trailing empty or output this parse does not
        // understand; skipping beats consuming a path field as though it were a record.
        i++;
        continue;
      }
      // ":<oldMode> <newMode> <oldSha> <newSha> <STATUS>" — five space-separated tokens, and the
      // status is inside this field rather than behind a tab.
      String[] head = header.substring(1).trim().split(" +");
      if (head.length < 5) {
        i++;
        continue;
      }
      // --raw scores renames and copies: "R100", "C75". The letter is the status; the number is a
      // similarity percentage this record does not carry.
      char code = head[4].charAt(0);
      boolean twoPaths = code == 'R' || code == 'C';
      if (i + (twoPaths ? 2 : 1) >= fields.length) {
        break; // a truncated final record: better dropped than half-read
      }
      String first = fields[i + 1];
      String second = twoPaths ? fields[i + 2] : null;
      files.add(
          new CommitFileChangeDto(
              twoPaths ? second : first,
              twoPaths ? first : null,
              changeType(code),
              mode(head[0]),
              mode(head[1]),
              objectId(head[2]),
              objectId(head[3]),
              null));
      i += twoPaths ? 3 : 2;
    }
    return files;
  }

  /** A mode of all zeroes is git's "this side does not exist"; that is an absence, not a mode. */
  private String mode(String raw) {
    return raw == null || raw.isBlank() || raw.chars().allMatch(c -> c == '0') ? null : raw;
  }

  /**
   * An object id, or null for the all-zero sentinel git prints for an absent side. Handing {@code
   * 0000000…} on would give a caller a value that looks like an id and names no object, which is the
   * kind of thing that becomes a {@code cat-file} against a commit that has never existed. Same
   * all-zeroes rule as {@link #mode}, and the same reading, so it is the same test.
   */
  private String objectId(String raw) {
    return mode(raw);
  }

  private String changeType(char code) {
    return switch (code) {
      case 'A' -> "ADDED";
      case 'D' -> "DELETED";
      case 'R' -> "RENAMED";
      case 'C' -> "COPIED";
      case 'T' -> "TYPE_CHANGED";
      default -> "MODIFIED";
    };
  }

  /** Derives the change type from the patch header, avoiding a second git call. */
  private String changeTypeFromPatch(String diff) {
    if (diff == null || diff.isBlank()) {
      return "MODIFIED";
    }
    if (diff.contains("new file mode")) {
      return "ADDED";
    }
    if (diff.contains("deleted file mode")) {
      return "DELETED";
    }
    if (diff.contains("rename from ")) {
      return "RENAMED";
    }
    if (diff.contains("copy from ")) {
      return "COPIED";
    }
    return "MODIFIED";
  }

  /**
   * The branch a workspace forked from, when {@code branch} is owned by a workspace; otherwise the
   * repository's main branch. Matched against each workspace's stored {@code branch} column (the
   * checkout lives in the container now — there is no host path to read the branch from).
   */
  private String resolveParent(String repoId, Repository repo, String branch) {
    // SEAM: with no WorkspaceLookup wired in, no branch is workspace-backed, so every branch falls
    // back to the repository's main branch — the same answer this loop already gave for a branch
    // that no workspace owns.
    if (!workspaces.isUnsatisfied()) {
      for (WorkspaceLookup.WorkspaceView wt : workspaces.get().findActiveByRepository(repoId)) {
        if (branch.equals(wt.branch())) {
          return wt.parent();
        }
      }
    }
    return repo.mainBranch;
  }

  /**
   * Parses {@code git log --name-only} output: each commit is prefixed with {@link #RECORD_SEP},
   * its first line holds the {@link #FIELD_SEP}-separated fields, and the remaining non-blank lines
   * are the paths it changed (absent for merge commits).
   */
  private List<CommitDto> parseCommits(String output) {
    List<CommitDto> commits = new ArrayList<>();
    for (String block : output.split(RECORD_SEP)) {
      if (block.isBlank()) {
        continue;
      }
      String[] lines = block.split("\n", -1);
      // Keep trailing empties (-1) so an empty commit message still yields a 7th field.
      String[] f = lines[0].split(FIELD_SEP, -1);
      if (f.length != 7) {
        continue;
      }
      List<String> files = new ArrayList<>();
      for (int i = 1; i < lines.length; i++) {
        if (!lines[i].isBlank()) {
          files.add(lines[i]);
        }
      }
      List<String> parents = f[2].isBlank() ? List.of() : List.of(f[2].trim().split(" "));
      commits.add(new CommitDto(f[0], f[1], f[3], f[4], f[5], f[6], files, parents, false));
    }
    return commits;
  }
}
