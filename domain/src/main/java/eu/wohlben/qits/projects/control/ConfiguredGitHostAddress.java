package eu.wohlben.qits.projects.control;

import io.quarkus.arc.DefaultBean;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;
import java.util.Optional;
import java.util.regex.Pattern;
import org.eclipse.microprofile.config.inject.ConfigProperty;

/**
 * The shipped {@link GitHostAddress}: {@code qits.githost.url} plus the {@code /git/<repoId>} route
 * qits-githost serves (projects-volume-decoupling-plan.md §2.3).
 *
 * <p><b>The git host is qits-githost, not qits-artifacts.</b> The byte-plane split moved the git
 * smart-HTTP server into a service of its own — a repository is not an artifact, it only shared the
 * storage layout — so both the key and the route segment moved with it. The old spelling was {@code
 * qits.artifacts.url} plus {@code /artifacts/git/<repoId>}; a deployment still passing {@code
 * QITS_ARTIFACTS_URL} configures nothing now, which is the loud failure rather than the quiet one
 * of aiming every mirror clone, fetch, push and lifecycle call at a service that no longer serves
 * git.
 *
 * <p><b>{@code @DefaultBean}.</b> It yields to any other bean of the type, which is what lets a test
 * double point every mirror at a local bare with no change on the production side. Keep the
 * annotation: dropping it makes the two an ambiguous dependency and the build fails at {@code
 * ArcProcessor#validate}, for every test at once.
 *
 * <p>The path segment is spelled here and not configured. It is the git host's contract, not a
 * deployment's choice — {@code GitHostRoutes.BASE} in qits-githost is the same literal —
 * and a second copy in a properties file would be a second place for it to drift.
 */
@ApplicationScoped
@DefaultBean
public class ConfiguredGitHostAddress implements GitHostAddress {

  @Inject Instance<GitHostBearer> bearer;

  /** Picks the Java or the Go githost per call (qits-3142; removed with qits-3168). */
  @Inject GitHostRouting routing;

  /**
   * Scheme, host and port with <b>no path</b> — the shape {@code qits.observability.url} already
   * uses, so one value works whether the call goes direct on qits-net or through the gateway.
   *
   * <p>The value ships in {@code META-INF/microprofile-config.properties}: the git host's edge host,
   * {@code https://githost.qits.<domain>} (qits-1415), never the {@code <env>-qits-githost} wire
   * alias. No default here, so the one spelling is the shipped file's.
   */
  @ConfigProperty(name = "qits.githost.url")
  String gitHostUrl;

  /**
   * A project slug or repository name that may stand as one path segment of the named address:
   * no slash, no dot-dot, no leading dot or dash — what the catalogue's names and slugs are anyway.
   */
  private static final Pattern SEGMENT = Pattern.compile("[A-Za-z0-9][A-Za-z0-9._-]*");

  /** Follows {@code githost-go-api-reads}: the mirror's clone, fetch, ls-remote and REST reads. */
  @Override
  public String fetchUrl(String repoId) {
    return base(GitHostRouting.Stage.API_READS) + "/git/" + repoId;
  }

  /**
   * Follows {@code githost-go-writes}. With every toggle off it is the same address as {@link
   * #fetchUrl}.
   */
  @Override
  public String pushUrl(String repoId) {
    return base(GitHostRouting.Stage.WRITES) + "/git/" + repoId;
  }

  /** Follows {@code githost-go-writes}, like {@link #pushUrl}, without being a push. */
  @Override
  public String writeUrl(String repoId) {
    return base(GitHostRouting.Stage.WRITES) + "/git/" + repoId;
  }

  /**
   * {@code <qits.githost.url>/git/<project slug>/<repository name>} — the git host's named route,
   * on the same host and so under the same bearer as {@link #pushUrl}. A blank or unusable name
   * falls back to the id address, as {@code PublicCloneUrls} does for the catalogue.
   */
  @Override
  public String namedPushUrl(String repoId, String projectSlug, String repositoryName) {
    if (!isSegment(projectSlug) || !isSegment(repositoryName)) {
      return pushUrl(repoId);
    }
    return base(GitHostRouting.Stage.WRITES) + "/git/" + projectSlug + "/" + repositoryName;
  }

  private static boolean isSegment(String value) {
    return value != null && SEGMENT.matcher(value).matches() && !value.contains("..");
  }

  private String base(GitHostRouting.Stage stage) {
    String base = gitHostUrl == null ? "" : gitHostUrl.trim();
    while (base.endsWith("/")) {
      base = base.substring(0, base.length() - 1);
    }
    return GitHostRouting.base(routing, stage, base);
  }

  /** The mirror turns this into git's one-request {@code Authorization} extra header. */
  @Override
  public Optional<String> httpExtraHeader() {
    if (!bearer.isResolvable()) {
      return Optional.empty();
    }
    return bearer
        .get()
        .token()
        .filter(token -> !token.isBlank())
        .filter(token -> token.indexOf('\r') < 0 && token.indexOf('\n') < 0)
        .map(token -> "Authorization: Bearer " + token);
  }
}
