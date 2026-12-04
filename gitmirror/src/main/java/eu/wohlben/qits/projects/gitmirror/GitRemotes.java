package eu.wohlben.qits.projects.gitmirror;

import java.util.Optional;

/**
 * Where a repository answers as a git remote — the platform's own git host, and the only remote
 * this interface ever names. An external backup remote (a repository's own {@code url}) is never
 * asked here: it is deployment-external state, passed explicitly to the methods that touch it
 * ({@link RepoMirror#cloneFrom} and {@link RepoMirror#fetchIntoFetchHead}), so this module stays
 * ignorant of rows.
 *
 * <p><b>Two methods for one string, and the split is load-bearing.</b> A deployment returns the same
 * url from both (except while the githost toggles of qits-3142 send reads and writes to different
 * hosts; removed with qits-3168). A test double returns the same url from both too — but {@link #pushUrl} is asked
 * <em>once, immediately before a push</em>, which is the only instant a lost race is about, so a
 * double can stage a second writer there. Reads and fetches must not consume that hook, which is why
 * they ask {@link #fetchUrl} instead.
 */
public interface GitRemotes {

  /** The remote to read from — {@code ls-remote} and the mirror's fetch. */
  String fetchUrl(String repoId);

  /** The remote to push to, asked once per push. */
  String pushUrl(String repoId);

  /**
   * The same remote addressed by its names, {@code /git/<project slug>/<repository name>}, asked
   * once per push — so the git host can name the repository in what it announces (qits-2998: a
   * push over the id address yields an {@code SCMDeleteTag} with no {@code projectId} and no
   * {@code repoName}).
   *
   * <p>Composed here rather than handed in by the caller because the mirror attaches the machine
   * bearer to every HTTP remote it dials: an address built anywhere else could carry that bearer
   * off the platform. A missing or unusable name answers {@link #pushUrl}, which is also the
   * default, so a remote with no name scheme (a local bare) is unchanged.
   */
  default String namedPushUrl(String repoId, String projectSlug, String repositoryName) {
    return pushUrl(repoId);
  }

  /**
   * The verified machine bearer to send only to this platform remote. Empty preserves the offline
   * library/test shape; production wiring supplies it and fails before network I/O when it cannot.
   */
  default Optional<String> httpExtraHeader() {
    return Optional.empty();
  }
}
