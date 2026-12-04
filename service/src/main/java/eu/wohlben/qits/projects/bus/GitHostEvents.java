package eu.wohlben.qits.projects.bus;

/**
 * The names of the git host's four push events, as they cross the wire. This service reads their
 * payloads as JSON ({@code readTree}) and takes the few fields it needs, so it needs the names and
 * no vocabulary jar (qits-3177: the git host's jar has no home once the Java git host retires, and
 * the platform rule is to read another service's event through local types).
 */
public final class GitHostEvents {

  /** A branch moved: repoId, branch, oldSha, sha. */
  public static final String SCM_PUBLISH_COMMIT = "SCMPublishCommit";

  /** A tag was created: repoId, tagName, sha. */
  public static final String SCM_PUBLISH_TAG = "SCMPublishTag";

  /** A branch was deleted: repoId, branch, sha. */
  public static final String SCM_DELETE_BRANCH = "SCMDeleteBranch";

  /** A tag was deleted: repoId, tagName, sha. */
  public static final String SCM_DELETE_TAG = "SCMDeleteTag";

  private GitHostEvents() {}
}
