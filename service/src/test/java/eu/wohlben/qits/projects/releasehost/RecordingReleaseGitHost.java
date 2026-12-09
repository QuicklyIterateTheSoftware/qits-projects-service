package eu.wohlben.qits.projects.releasehost;

import eu.wohlben.qits.projects.control.ReleaseGitHost;
import jakarta.enterprise.context.ApplicationScoped;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/**
 * The suite's {@link ReleaseGitHost}: a git host that is a map. An ordinary bean over the {@code
 * @DefaultBean} HTTP adapter, so it wins the injection simply by existing and no test reaches a git
 * host; state through <b>methods</b>, the package convention (the injected reference is a CDI client
 * proxy).
 *
 * <p><b>It is a real little repository, not a stub that says yes.</b> The tree is a path → content
 * map, a commit rewrites those entries and mints a fresh sha, and a tag is a name in a set — so the
 * happy path really reads the manifests it bumps, really commits the bytes the bump produced, and
 * the assertions can be about <em>what the poms say afterwards</em> rather than about which methods
 * were called. That is what makes the tag-exists retry arm meaningful: the second attempt has to
 * re-read the tree the first attempt's commit left behind.
 */
@ApplicationScoped
public class RecordingReleaseGitHost implements ReleaseGitHost {

  /** One commit as it was asked for. */
  public record Commit(
      String ref,
      String message,
      Map<String, String> files,
      Map<String, String> gitlinks,
      String sha,
      String parent) {}

  /** One tag as it was asked for, and what the host said. */
  public record Tag(String name, String sha, String message, TagResult result) {}

  /**
   * The address pair one write carried — {@code commit}, {@code tag} or {@code delete} — which the
   * real git host announces the move under. Recorded apart from the payloads so that a test about
   * a commit's bytes does not have to spell out names it is not about.
   */
  public record Addressed(String write, String projectId, String repoName) {}

  /**
   * One delete as it was asked for (qits-3592): the branch and the head it was pinned to, null where
   * the caller pinned it to nothing — whether it landed or was refused.
   */
  public record Deletion(String branch, String expectedSha) {}

  /** The tree, keyed by the sha it belongs to. */
  private final Map<String, Map<String, String>> trees =
      Collections.synchronizedMap(new LinkedHashMap<>());

  private final List<Commit> commits = Collections.synchronizedList(new ArrayList<>());
  private final List<Tag> tags = Collections.synchronizedList(new ArrayList<>());
  private final List<String> deletedBranches = Collections.synchronizedList(new ArrayList<>());
  private final List<Deletion> deletions = Collections.synchronizedList(new ArrayList<>());
  private final List<Addressed> addressed = Collections.synchronizedList(new ArrayList<>());

  /**
   * Called with {@code (repoId, branch)} as each delete lands — standing in for the real git host
   * announcing it as {@code SCMDeleteBranch} and the head listener consuming that at once, which is
   * the tightest the race between a release's own deletions and its settle can be drawn.
   */
  private final AtomicReference<java.util.function.BiConsumer<String, String>> onDelete =
      new AtomicReference<>();

  /** Tag names the host already holds — the version-uniqueness refusal, staged. */
  private final List<String> taken = Collections.synchronizedList(new ArrayList<>());

  /** Branch heads by {@code <repoId>@<branch>} — the port's branch-resolution read, staged. */
  private final Map<String, Answer<String>> heads =
      Collections.synchronizedMap(new LinkedHashMap<>());

  /**
   * Gitlink pins by {@code <rev>|<path>} — the mode-160000 entries of a staged tree. Kept beside the
   * trees rather than in them, because a pin is not content: the file map is what {@code tree} and
   * {@code file} answer from, and a gitlink has neither bytes nor a path a blob read could hit.
   */
  private final Map<String, Answer<String>> pins =
      Collections.synchronizedMap(new LinkedHashMap<>());

  /**
   * Commits the fake's repositories hold, keyed {@code <repoName>@<sha>} — what {@code resolves}
   * says yes to. A pin nobody staged is a pin the host cannot resolve, which is the guard's whole
   * subject and the state a test gets by simply not staging one.
   */
  private final Map<String, Answer<Boolean>> resolvable =
      Collections.synchronizedMap(new LinkedHashMap<>());

  /**
   * Containment by {@code <repoId>@<earlier>-><later>}. Nothing staged is a plain <b>no</b>, for
   * {@link #resolves}' reason one map down: a fake that answered yes to a lineage nobody described
   * would let a test pass on a decision the real host would refuse.
   *
   * <p><b>Two writers describe a lineage: a test staging it, and a fold that landed.</b> {@link
   * RecordingBackingBranchMerger} calls {@link #folded} for every source of a fold it answered as
   * landed, because a merge commit really does contain what it merged — so main after a
   * finalization contains the tag that was merged, with nobody having to stage it. Ancestry is
   * transitive and reflexive in git and it is here: {@link #contains} walks the {@code true} edges,
   * so a tag a release folded in is contained in whatever later merges that release.
   */
  private final Map<String, Answer<Boolean>> containment =
      Collections.synchronizedMap(new LinkedHashMap<>());

  /**
   * Containment reads that fail for one commit whatever it is asked to be in — for the case where
   * the container is a sha the test cannot know in advance, such as main after a merge the fake
   * minted a fresh sha for.
   */
  private final Map<String, Answer<Boolean>> containmentFailures =
      Collections.synchronizedMap(new LinkedHashMap<>());

  public RecordingReleaseGitHost() {
    // A class that never calls reset() still has an ordinary repository's main to be gated by.
    trees.put("refs/heads/main", new LinkedHashMap<>(GATED_MAIN));
  }

  private final AtomicInteger commitCounter = new AtomicInteger();

  /** How many more tags answer {@code tag-exists} whatever they are named. */
  private final AtomicInteger tagCollisions = new AtomicInteger();

  /** Scripted failures, each replacing the ordinary answer of one verb. */
  private final AtomicReference<Answer<List<String>>> treeFailure = new AtomicReference<>();

  private final AtomicReference<Answer<String>> commitFailure = new AtomicReference<>();

  private final AtomicReference<TagAnswer> tagFailure = new AtomicReference<>();

  /**
   * A tree read that parks its caller until the test lets it go — see {@link #holdNextTreeRead}.
   *
   * @param entered counted down when the read arrives, so the test knows the caller is parked
   * @param released what the parked read waits on
   */
  public record Hold(String repoId, CountDownLatch entered, CountDownLatch released) {

    /** Wait for the held read to arrive; false if it never did within the bound. */
    public boolean awaitEntered() throws InterruptedException {
      return entered.await(10, TimeUnit.SECONDS);
    }

    public void release() {
      released.countDown();
    }
  }

  private final AtomicReference<Hold> hold = new AtomicReference<>();

  /** A hold at the next tag, after the bump commit landed (qits-1647). */
  private final AtomicReference<Hold> tagHold = new AtomicReference<>();

  /**
   * Where each branch ref points, as the folds and commits in this fake left it (qits-1647):
   * {@code repoId@refs/heads/<branch>} → sha. A ref with no entry is not checked.
   */
  private final Map<String, String> branchTips = Collections.synchronizedMap(new LinkedHashMap<>());

  /**
   * A source's head when a test pushed it (qits-1647): {@code repoId@refs/heads/<branch>} → sha.
   * Without an entry the head resolves to the ref name itself, which the folds' containment edges
   * are keyed by.
   */
  private final Map<String, String> pushed = Collections.synchronizedMap(new LinkedHashMap<>());

  /** Every {@link #containment} read, in order (qits-3606): {@code repoId|commit|in}. */
  private final List<String> containmentAsks = Collections.synchronizedList(new ArrayList<>());

  /** The containment reads made so far, as {@code repoId|commit|in}. */
  public List<String> containmentAsks() {
    return List.copyOf(containmentAsks);
  }

  /**
   * {@code branch} was pushed to {@code sha} (qits-3606): a containment read of its ref resolves to
   * {@code sha}, which no fold contains unless a test or a later fold says so.
   */
  public void pushed(String repoId, String branch, String sha) {
    pushed.put(repoId + "@" + refOf(branch), sha);
  }

  /** A push that lands just before the next delete of that branch (qits-1647). */
  private final Map<String, String> pushBeforeDelete =
      Collections.synchronizedMap(new LinkedHashMap<>());

  private static String refOf(String branch) {
    return branch.startsWith("refs/") ? branch : "refs/heads/" + branch;
  }

  /** A fold or a commit moved {@code branch} to {@code sha}. */
  public void branchAt(String repoId, String branch, String sha) {
    branchTips.put(repoId + "@" + refOf(branch), sha);
    foldShas.add(repoId + "|" + sha);
  }

  /**
   * Commits a fold or a move produced, by {@code repoId|sha}. A fold is main plus its sources, so a
   * test that stages no tree for one reads main's tree there (qits-3130: the gate reads the fold's
   * release declaration). A tree staged for the sha still wins.
   */
  private final Set<String> foldShas = ConcurrentHashMap.newKeySet();

  /** Where this fake says {@code branch} points, or null when nothing moved it. */
  public String tipOf(String repoId, String branch) {
    return branchTips.get(repoId + "@" + refOf(branch));
  }

  /** A push to {@code branch} lands just before the release deletes it. */
  public void pushBeforeDelete(String repoId, String branch, String sha) {
    pushBeforeDelete.put(repoId + "@" + refOf(branch), sha);
  }

  /** Hold the next tag until the test lets it go; the bump commit has landed by then. */
  public Hold holdNextTag(String repoId) {
    Hold armed = new Hold(repoId, new CountDownLatch(1), new CountDownLatch(1));
    tagHold.set(armed);
    return armed;
  }

  // ---------------------------------------------------------------------------------------------
  // Staging
  // ---------------------------------------------------------------------------------------------

  /**
   * The repository's release declaration, and the reason it has a name here: an {@code archetype:}
   * in it on a repository's {@code main} is the <b>CI gate</b>, which {@code ReleaseGates} reads
   * through this fake. Every repository on the platform carries one, so {@link #reset} stages it —
   * see {@link #GATED_MAIN}.
   */
  public static final String RELEASE_CONFIG = ".config/qits/release.yml";

  /**
   * The content that turns {@link #RELEASE_CONFIG} into the CI gate: an archetype and nothing else.
   * qits-ci composes the QA pipeline from the named archetype, so naming one is the whole of what
   * this service reads — it never opens the archetype file.
   */
  public static final String GATING_RELEASE_CONFIG = "archetype: java-service\n";

  /**
   * What an ordinary repository's {@code main} looks like to the gate resolver: a release
   * declaration naming an archetype and nothing else, so the CI gate applies and neither the
   * approval nor the deployment gate does. <b>{@link #reset} stages it at {@code
   * refs/heads/main}</b>, because that is the state every repository on this platform is in and the
   * state every suite here was written against — a fake whose main could not be read would put
   * every request in front of an unknown gate set instead.
   *
   * <p>It used to be {@code .config/qits/ci-event-release-request.yml}, whose bare presence was the
   * CI gate, until that pair of hand-written pipeline files left the estate and this service stopped
   * reading them (2026-09-18). <b>Which file says "CI-gated" moved; nothing about the gate did</b>,
   * which is why every suite below asserts exactly what it asserted before.
   *
   * <p>A test wanting a different configuration stages {@code refs/heads/main} itself, which
   * replaces this; one wanting an <em>unreadable</em> one calls {@link #mainUnreadable}.
   */
  public static final Map<String, String> GATED_MAIN =
      Map.of(RELEASE_CONFIG, GATING_RELEASE_CONFIG);

  /** Put a tree at a sha — what a release will read its manifests out of. */
  public void tree(String sha, Map<String, String> files) {
    trees.put(sha, new LinkedHashMap<>(files));
  }

  /**
   * The same, with the gating release declaration added — for a test that stages {@code
   * refs/heads/main} for some other reader (a test staging the wrapper's branches) and does
   * not mean to change which gates the repository configures.
   */
  public void gatedTree(String rev, Map<String, String> files) {
    Map<String, String> tree = new LinkedHashMap<>(files);
    tree.putAll(GATED_MAIN);
    trees.put(rev, tree);
  }

  /** Leave {@code main} unreadable, so the gate set resolves UNKNOWN. */
  public void mainUnreadable() {
    trees.remove("refs/heads/main");
  }

  /**
   * A tree belonging to ONE repository at one rev, which wins over the rev-keyed staging above.
   *
   * <p>The fake was keyed by rev alone because every reader here was a release, and a release is
   * about one repository at a time. {@code ReleaseGates} broke that: a test with two repositories in
   * it — a wrapper that requires manual review and a plain repository that does not — needs two
   * different {@code refs/heads/main}s at once, and a rev-keyed map can only hold one.
   */
  public void treeFor(String repoId, String rev, Map<String, String> files) {
    trees.put(repoId + "|" + rev, new LinkedHashMap<>(files));
  }

  /** {@link #treeFor} with the gating release declaration added, so staging a main does not remove
   * the CI gate. */
  public void gatedTreeFor(String repoId, String rev, Map<String, String> files) {
    Map<String, String> tree = new LinkedHashMap<>(files);
    tree.putAll(GATED_MAIN);
    trees.put(repoId + "|" + rev, tree);
  }

  /** The tree a reader of {@code (repoId, rev)} sees: this repository's own, else the rev's. */
  private Map<String, String> treeOf(String repoId, String rev) {
    Map<String, String> own = trees.get(repoId + "|" + rev);
    if (own != null) {
      return own;
    }
    Map<String, String> staged = trees.get(rev);
    if (staged == null && foldShas.contains(repoId + "|" + rev)) {
      return treeOf(repoId, "refs/heads/main");
    }
    return staged;
  }

  /** A tag name the host already holds, so the next attempt at it answers {@code tag-exists}. */
  public void alreadyTagged(String name) {
    taken.add(name);
  }

  /** Stage a branch head, as {@code head} will answer it. */
  public void headOf(String repoId, String branch, String sha) {
    heads.put(repoId + "@" + branch, Answer.of(sha));
  }

  /** Stage a branch whose head read fails. */
  public void headUnreadable(String repoId, String branch, Answer<String> answer) {
    heads.put(repoId + "@" + branch, answer);
  }

  /** Pin {@code path} at {@code rev} to a commit, as a mode-160000 entry of that tree. */
  public void pin(String rev, String path, String sha) {
    pins.put(rev + "|" + path, Answer.of(sha));
  }

  /** Stage a pin read that fails, so the guard's classified refusal arm is reachable. */
  public void pinUnreadable(String rev, String path, Answer<String> answer) {
    pins.put(rev + "|" + path, answer);
  }

  /** Say that the repository named {@code repoName} holds {@code sha}. */
  public void holds(String repoName, String sha) {
    resolvable.put(repoName + "@" + sha, Answer.of(true));
  }

  /**
   * Say that {@code later} contains {@code earlier} in the repository {@code repoId} — the lineage
   * half of a gitlink conflict's decision, staged.
   */
  public void containsCommit(String repoId, String earlier, String later) {
    containment.put(repoId + "@" + earlier + "->" + later, Answer.of(true));
  }

  /**
   * Say that {@code later} does <b>not</b> contain {@code earlier} — a plain no, winning over the
   * edge an earlier fold recorded. The shape of a branch pushed past a fold: {@code refs/heads/<b>}
   * resolves to the new head now, which the fold it was folded into never saw (qits-1615).
   */
  public void doesNotContain(String repoId, String earlier, String later) {
    containment.put(repoId + "@" + earlier + "->" + later, Answer.of(false));
  }

  /** Stage a containment read that fails outright — neither a yes nor a no. */
  public void containmentUnreadable(
      String repoId, String earlier, String later, Answer<Boolean> answer) {
    containment.put(repoId + "@" + earlier + "->" + later, answer);
  }

  /**
   * Stage every containment read of {@code commit} in {@code repoId} to fail outright, whatever it
   * is asked to be in — "could not ask", which must never be read as "no" nor as "yes".
   */
  public void containmentOfUnreadable(String repoId, String commit, Answer<Boolean> answer) {
    containmentFailures.put(repoId + "@" + commit, answer);
  }

  /**
   * A fold landed: {@code into} now contains {@code source}. Called by {@link
   * RecordingBackingBranchMerger}; never overwrites what a test staged for the same pair.
   */
  public void folded(String repoId, String source, String into) {
    containment.putIfAbsent(repoId + "@" + source + "->" + into, Answer.of(true));
  }

  /** Stage a resolution read that fails outright — neither a yes nor a no. */
  public void resolutionUnreadable(String repoName, String sha, Answer<Boolean> answer) {
    resolvable.put(repoName + "@" + sha, answer);
  }

  /**
   * Refuse the next {@code times} tags as already existing, whatever they are named.
   *
   * <p>Staged by count rather than by name because the caller cannot know the name: the version is
   * stamped from the clock inside the attempt. That is the same reason the real collision is
   * reachable at all — two releases in one second stamp one string.
   */
  public void refuseTagsAsExisting(int times) {
    tagCollisions.set(times);
  }

  /**
   * <b>Park the next tree read of {@code repoId}</b> until {@link Hold#release} — one read, then the
   * hold is spent and every later read answers at once.
   *
   * <p>It exists for the race in {@code ReleaseRequests.evaluate}: the gate set is read from {@code
   * main}'s tree <em>inside</em> the transaction that decides the gate, so a read held here is a
   * gate transaction held open, which is what a second concurrent evaluation has to meet for the
   * race to be reproducible rather than lucky. Pair it with {@code ReleaseGates.forget}, or the
   * cached gate set answers without reading the tree at all.
   */
  public Hold holdNextTreeRead(String repoId) {
    Hold armed = new Hold(repoId, new CountDownLatch(1), new CountDownLatch(1));
    hold.set(armed);
    return armed;
  }

  public void failTreeWith(Answer<List<String>> answer) {
    treeFailure.set(answer);
  }

  public void failCommitWith(Answer<String> answer) {
    commitFailure.set(answer);
  }

  public void failTagWith(TagAnswer answer) {
    tagFailure.set(answer);
  }

  /**
   * One tree read as it was made: which repository, at which rev, and when it started and ended — so
   * a test can count the reads a page made and see whether they overlapped (qits-1203).
   */
  public record TreeRead(String repoId, String rev, long startedNanos, long endedNanos) {}

  private final List<TreeRead> treeReads = Collections.synchronizedList(new ArrayList<>());

  /** The standing park of every tree read, or null — see {@link #parkTreeReads}. */
  private final AtomicReference<ReadPark> treePark = new AtomicReference<>();

  /**
   * <b>Park every tree read, of every repository,</b> until {@link ReadPark#release} or {@link
   * #releaseTreeReads} — a git host that has not answered yet, for as long as the test needs it not
   * to. Arming a new park releases the one before it.
   *
   * <p>A parked read is not in {@link #treeReads} until it is released (a read is recorded when it
   * ends); {@link ReadPark#arrived} is how a test sees it while it waits.
   */
  public ReadPark parkTreeReads() {
    ReadPark park = new ReadPark();
    ReadPark before = treePark.getAndSet(park);
    if (before != null) {
      before.release();
    }
    return park;
  }

  /** Release the standing tree-read park, if any; later tree reads answer at once. */
  public void releaseTreeReads() {
    ReadPark park = treePark.getAndSet(null);
    if (park != null) {
      park.release();
    }
  }

  /** Every tree read since the last {@link #reset} or {@link #clearTreeReads}, in arrival order. */
  public List<TreeRead> treeReads() {
    synchronized (treeReads) {
      return List.copyOf(treeReads);
    }
  }

  public void clearTreeReads() {
    treeReads.clear();
  }

  public void reset() {
    treeReads.clear();
    releaseTreeReads();
    trees.clear();
    foldShas.clear();
    trees.put("refs/heads/main", new LinkedHashMap<>(GATED_MAIN));
    commits.clear();
    tags.clear();
    deletedBranches.clear();
    deletions.clear();
    addressed.clear();
    onDelete.set(null);
    taken.clear();
    heads.clear();
    pins.clear();
    resolvable.clear();
    containment.clear();
    containmentFailures.clear();
    commitCounter.set(0);
    tagCollisions.set(0);
    treeFailure.set(null);
    commitFailure.set(null);
    tagFailure.set(null);
    Hold armed = hold.getAndSet(null);
    if (armed != null) {
      armed.release();
    }
    Hold armedTag = tagHold.getAndSet(null);
    if (armedTag != null) {
      armedTag.release();
    }
    branchTips.clear();
    pushed.clear();
    pushBeforeDelete.clear();
    containmentAsks.clear();
  }

  // ---------------------------------------------------------------------------------------------
  // Reading back
  // ---------------------------------------------------------------------------------------------

  public List<Commit> commits() {
    return List.copyOf(commits);
  }

  public List<Tag> tags() {
    return List.copyOf(tags);
  }

  /** Only the tags that were actually created — the released versions. */
  public List<String> createdTags() {
    return tags().stream()
        .filter(tag -> tag.result() == TagResult.CREATED)
        .map(Tag::name)
        .toList();
  }

  public List<String> deletedBranches() {
    return List.copyOf(deletedBranches);
  }

  /** Every delete asked for, with the head it was pinned to — landed or refused (qits-3592). */
  public List<Deletion> deletions() {
    return List.copyOf(deletions);
  }

  public List<Addressed> addressed() {
    return List.copyOf(addressed);
  }

  /** See {@link #onDelete}; cleared by {@link #reset}. */
  public void onDelete(java.util.function.BiConsumer<String, String> hook) {
    onDelete.set(hook);
  }

  /** The tree at a sha, as it stands — a commit's effect, read back. */
  public Map<String, String> treeAt(String sha) {
    Map<String, String> tree = trees.get(sha);
    return tree == null ? Map.of() : Map.copyOf(tree);
  }

  // ---------------------------------------------------------------------------------------------
  // The port
  // ---------------------------------------------------------------------------------------------

  /**
   * <b>A scripted tree failure does not reach {@code refs/heads/main} while one is staged there.</b>
   * Two different readers ask this verb now — a release reading the fold it is about to bump, and
   * {@code ReleaseGates} reading what the repository configures — and {@link #failTreeWith} exists
   * for the first. Letting it answer the second too would turn every test about a git host that
   * could not be read at the release into a test about a request held by an unknown gate set, which
   * is a different assertion and not the one those tests make. A test that wants the whole host
   * unreadable calls {@link #mainUnreadable} as well.
   */
  @Override
  public Answer<List<String>> tree(String repoId, String rev) {
    long started = System.nanoTime();
    try {
      return treeAnswer(repoId, rev);
    } finally {
      treeReads.add(new TreeRead(repoId, rev, started, System.nanoTime()));
    }
  }

  private Answer<List<String>> treeAnswer(String repoId, String rev) {
    ReadPark park = treePark.get();
    if (park != null) {
      park.park(repoId);
    }
    Hold armed = hold.get();
    if (armed != null && armed.repoId().equals(repoId) && hold.compareAndSet(armed, null)) {
      armed.entered().countDown();
      try {
        armed.released().await(30, TimeUnit.SECONDS);
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
      }
    }
    Answer<List<String>> failure = treeFailure.get();
    if (failure != null && !("refs/heads/main".equals(rev) && trees.containsKey(rev))) {
      return failure;
    }
    Map<String, String> tree = treeOf(repoId, rev);
    return tree == null
        ? Answer.failed("no-such-rev: " + rev)
        : Answer.of(List.copyOf(tree.keySet()));
  }

  @Override
  public Answer<String> file(String repoId, String rev, String path) {
    Map<String, String> tree = treeOf(repoId, rev);
    if (tree == null) {
      return Answer.failed("no-such-rev: " + rev);
    }
    String content = tree.get(path);
    return content == null ? Answer.failed("no-such-path: " + path) : Answer.of(content);
  }

  @Override
  public Answer<String> commit(
      String repoId,
      String projectId,
      String repoName,
      String ref,
      String explicitParent,
      String expectedOld,
      String message,
      Map<String, String> files,
      Map<String, String> gitlinks) {
    addressed.add(new Addressed("commit", projectId, repoName));
    Answer<String> failure = commitFailure.get();
    if (failure != null) {
      return failure;
    }
    // The git host's compare-and-swap (qits-1647): a branch a fold moved is refused.
    String tip = tipOf(repoId, ref);
    if (expectedOld != null && tip != null && !tip.equals(expectedOld)) {
      return Answer.failedRetryable(
          "qits-githost answered 409: {\"error\":\"ref-moved\",\"detail\":\"" + ref + "\"}");
    }
    // Without an explicit parent, the newest tree this fake holds, which is what the executor's
    // own sequencing produced before qits-1647. A gitlink is not readable content, so it joins the
    // recorded commit and never the tree.
    String parent = explicitParent != null ? explicitParent : newestSha();
    Map<String, String> tree = new LinkedHashMap<>(trees.getOrDefault(parent, Map.of()));
    tree.putAll(files);
    String sha = "bumped-" + commitCounter.incrementAndGet();
    trees.put(sha, tree);
    commits.add(
        new Commit(
            ref,
            message,
            Map.copyOf(files),
            gitlinks == null ? Map.of() : Map.copyOf(gitlinks),
            sha,
            parent));
    branchAt(repoId, ref, sha);
    return Answer.of(sha);
  }

  @Override
  public Answer<String> head(String repoId, String branch) {
    Answer<String> staged = heads.get(repoId + "@" + branch);
    return staged != null ? staged : Answer.failed("no-such-branch: " + branch + " of " + repoId);
  }

  /**
   * The pin at a path, or an ok answer carrying null where nothing was staged — the port's own
   * "nothing is pinned here", which is what a declared-but-unpinned entry looks like.
   */
  @Override
  public Answer<BranchTip> tip(String repoId, String branch) {
    String sha = tipOf(repoId, branch);
    if (sha == null) {
      return Answer.failed("no-such-branch: " + branch + " of " + repoId);
    }
    synchronized (commits) {
      for (Commit commit : commits) {
        if (commit.sha().equals(sha)) {
          return Answer.of(new BranchTip(sha, List.of(commit.parent()), commit.message()));
        }
      }
    }
    return Answer.of(new BranchTip(sha, List.of(), null));
  }

  @Override
  public Answer<String> gitlinkAt(String projectId, String repoName, String rev, String path) {
    Answer<String> staged = pins.get(rev + "|" + path);
    return staged != null ? staged : Answer.of(null);
  }

  /**
   * Whether a repository holds a commit. Nothing staged is a plain <b>no</b> rather than a failure:
   * this fake is a git host that holds only what a test put in it, and a pin naming a commit nobody
   * put anywhere is exactly the broken estate the guard exists to catch.
   */
  @Override
  public Answer<Boolean> resolves(String projectId, String repoName, String sha) {
    Answer<Boolean> staged = resolvable.get(repoName + "@" + sha);
    return staged != null ? staged : Answer.of(false);
  }

  /**
   * Whether one commit is an ancestor of another. A staged answer for the exact pair wins, a failure
   * included; otherwise a commit contains itself, and anything reachable over the {@code true} edges
   * is contained. Nothing staged and nothing reachable is a plain no.
   */
  @Override
  public Answer<Boolean> contains(String repoId, String commit, String in) {
    Answer<Boolean> failure = containmentFailures.get(repoId + "@" + commit);
    if (failure != null) {
      return failure;
    }
    Answer<Boolean> staged = containment.get(repoId + "@" + commit + "->" + in);
    if (staged != null) {
      return staged;
    }
    if (commit.equals(in)) {
      return Answer.of(true);
    }
    return Answer.of(reachable(repoId, commit, in));
  }

  /** A walk over the {@code true} edges of one repository, from {@code commit} towards {@code in}. */
  private boolean reachable(String repoId, String commit, String in) {
    String prefix = repoId + "@";
    Map<String, List<String>> edges = new LinkedHashMap<>();
    synchronized (containment) {
      containment.forEach(
          (key, answer) -> {
            if (key.startsWith(prefix) && answer.ok() && Boolean.TRUE.equals(answer.value())) {
              String pair = key.substring(prefix.length());
              int arrow = pair.indexOf("->");
              edges
                  .computeIfAbsent(pair.substring(0, arrow), from -> new ArrayList<>())
                  .add(pair.substring(arrow + 2));
            }
          });
    }
    Set<String> seen = new HashSet<>();
    Deque<String> frontier = new ArrayDeque<>(List.of(commit));
    while (!frontier.isEmpty()) {
      String at = frontier.pop();
      if (at.equals(in)) {
        return true;
      }
      if (seen.add(at)) {
        frontier.addAll(edges.getOrDefault(at, List.of()));
      }
    }
    return false;
  }

  @Override
  public Answer<Containment> containment(String repoId, String commit, String in) {
    containmentAsks.add(repoId + "|" + commit + "|" + in);
    String resolved = pushed.getOrDefault(repoId + "@" + commit, commit);
    Answer<Boolean> contained = contains(repoId, resolved, in);
    return contained.ok()
        ? Answer.of(new Containment(resolved, Boolean.TRUE.equals(contained.value())))
        : new Answer<>(null, contained.detail(), contained.retryable());
  }

  @Override
  public TagAnswer tag(
      String repoId, String projectId, String repoName, String name, String sha, String message) {
    Hold armedTag = tagHold.get();
    if (armedTag != null && armedTag.repoId().equals(repoId) && tagHold.compareAndSet(armedTag, null)) {
      armedTag.entered().countDown();
      try {
        armedTag.released().await(30, TimeUnit.SECONDS);
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
      }
    }
    addressed.add(new Addressed("tag", projectId, repoName));
    TagAnswer failure = tagFailure.get();
    if (failure != null) {
      tags.add(new Tag(name, sha, message, TagResult.FAILED));
      return failure;
    }
    if (tagCollisions.get() > 0 || taken.contains(name)) {
      tagCollisions.decrementAndGet();
      tags.add(new Tag(name, sha, message, TagResult.ALREADY_EXISTS));
      return TagAnswer.alreadyExists("existing-tag-object");
    }
    taken.add(name);
    tags.add(new Tag(name, sha, message, TagResult.CREATED));
    return TagAnswer.created("tag-object-of-" + name);
  }

  @Override
  public boolean deleteBranch(
      String repoId, String projectId, String repoName, String name, String expectedSha) {
    addressed.add(new Addressed("delete", projectId, repoName));
    deletions.add(new Deletion(name, expectedSha));
    String key = repoId + "@" + refOf(name);
    String late = pushBeforeDelete.remove(key);
    if (late != null) {
      pushed.put(key, late);
    }
    if (expectedSha != null && !pushed.getOrDefault(key, refOf(name)).equals(expectedSha)) {
      return false; // The git host's 409 ref-moved: the branch got a push after the check.
    }
    deletedBranches.add(name);
    java.util.function.BiConsumer<String, String> hook = onDelete.get();
    if (hook != null) {
      hook.accept(repoId, name);
    }
    return true;
  }

  private String newestSha() {
    String newest = null;
    synchronized (trees) {
      for (String sha : trees.keySet()) {
        newest = sha;
      }
    }
    return newest;
  }
}
