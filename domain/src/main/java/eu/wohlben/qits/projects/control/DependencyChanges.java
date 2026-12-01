package eu.wohlben.qits.projects.control;

import java.util.List;

/**
 * <b>What each bump commit moved, as qits-maintenance recorded it</b> (qits-2995, epic qits-2913) —
 * the one read behind a release request's dependency changes, as a port in the house shape:
 * qits-maintenance keeps the bumps and their changelogs, this service keeps none, and the one
 * implementation is an HTTP client in {@code service/…/maintenancehost/}.
 *
 * <p>Never throws. A failure — no address, no credential, unreachable, refused, an answer that will
 * not parse — is an {@link Answer} carrying the reason, which the caller turns into the read's
 * {@code detail}: the list is decoration, and qits-maintenance being down is never a 5xx here.
 */
public interface DependencyChanges {

  /** How many commits one call may ask about — qits-maintenance's own bound. */
  int MAX_SHAS = 50;

  /**
   * One release of a pin's upstream repository that a bump pulled in.
   *
   * @param releaseRequestQualifiedId the request that released it, null where none was recorded
   * @param tickets the qualified ids its changelog names
   * @param ticketsRead whether the changelog was read at all — false means "unknown", not "none"
   */
  record Version(
      String version, String releaseRequestQualifiedId, List<String> tickets, boolean ticketsRead) {

    public Version {
      tickets = tickets == null ? List.of() : List.copyOf(tickets);
    }
  }

  /** One pin a bump moved, {@code from} → {@code to}, with the upstream releases it pulled in. */
  record Dependency(
      String ecosystem,
      String manifestPath,
      String name,
      String from,
      String to,
      String upstreamRepository,
      List<Version> versions) {

    public Dependency {
      versions = versions == null ? List.of() : List.copyOf(versions);
    }
  }

  /** One bump commit and every pin it moved, in qits-maintenance's order. */
  record Commit(String sha, List<Dependency> dependencies) {

    public Commit {
      dependencies = dependencies == null ? List.of() : List.copyOf(dependencies);
    }
  }

  /**
   * What the call came back with: the bump commits among the shas asked about, or why there is no
   * answer ({@code failure} non-null, {@code commits} empty).
   */
  record Answer(List<Commit> commits, String failure) {

    public Answer {
      commits = commits == null ? List.of() : List.copyOf(commits);
    }

    public static Answer of(List<Commit> commits) {
      return new Answer(commits, null);
    }

    public static Answer failed(String reason) {
      return new Answer(List.of(), reason);
    }

    public boolean answered() {
      return failure == null;
    }
  }

  /**
   * {@code GET /maintenance/api/dependency-changes?sha=…&sha=…}: the bump commits among {@code
   * shas} (at most {@link #MAX_SHAS}, full 40-hex), in the order asked. A sha no bump pushed is left
   * out of the answer. Never throws.
   */
  Answer of(List<String> shas);
}
