package eu.wohlben.qits.projects.control;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.net.URI;
import java.net.URISyntaxException;
import java.util.Locale;

/**
 * The one rule for which url a repository may be backed up to, given its project's wrapper — a
 * faithful port of qits-githost's {@code wrapper.BackupTarget} (qits-3432).
 *
 * <p>A backup twin is where {@code RepositoryService.backupToTwin} pushes {@code main} and every
 * tag, so whatever ends up in {@code Repository.url} receives the repository's whole history. A
 * wrapper commit and the adopt door both name such a url, and neither may name an arbitrary one:
 *
 * <ul>
 *   <li>the wrapper's own backup url must be a plain {@code https} url on a forge that is not qits'
 *       own git host — its scheme and host are <b>the forge</b>, its parent directory <b>the
 *       organisation</b>;
 *   <li>an absolute entry is admitted only on that forge (same scheme and host), and is refused
 *       outright when the wrapper has no backup url or one that is not on a forge;
 *   <li>a relative entry ({@code ./} or {@code ../}) is folded against the wrapper's url the way git
 *       does, and must stay inside the organisation; with no wrapper url it implies no target at
 *       all, and with an unusable one, or one that folds onto qits' own git host, only a warning;
 *   <li>every candidate is a <b>plain</b> url: letters, digits and {@code . _ ~ / : -} only (so no
 *       credentials, query, fragment, percent-encoding or whitespace), no {@code .}, {@code ..} or
 *       empty path segments.
 * </ul>
 *
 * <p><b>One deliberate deviation from the Go rule: a local-path wrapper.</b> The hermetic test
 * suite's wrappers are bare repositories on disk, so a wrapper url that is an absolute local path
 * ({@code /…}) or a {@code file:} url is read as an origin of scheme {@code file} with no host,
 * whose organisation is its parent directory. A candidate is then compared as a local path too,
 * and must lie inside that directory whether it was relative or absolute. A wrapper on an {@code
 * https} forge — every production wrapper — never admits a local path or a {@code file:} url, since
 * neither is a plain url with a host.
 */
@ApplicationScoped
public class BackupTargets {

  /**
   * What the rule came to for one url.
   *
   * @param target the backup url to store, or null when none is implied
   * @param warning why no target is applied when that is worth saying and is not a refusal, else
   *     null
   * @param refusal why the url is refused outright, else null; a refused url must not be stored,
   *     cloned, matched or acted on
   */
  public record Result(String target, String warning, String refusal) {
    static final Result NONE = new Result(null, null, null);

    static Result admitted(String target) {
      return new Result(target, null, null);
    }

    static Result warned(String warning) {
      return new Result(null, warning, null);
    }

    static Result refused(String reason) {
      return new Result(null, null, reason);
    }

    public boolean isRefused() {
      return refusal != null;
    }
  }

  @Inject GitSubmoduleParser submoduleParser;

  /** A parsed plain url: lowercase scheme, lowercase host (port included) and the raw path. */
  private record Origin(String scheme, String host, String path) {}

  /** The wrapper's forge: its origin and the organisation directory, ending in {@code /}. */
  private record Forge(String scheme, String host, String dir) {
    boolean local() {
      return "file".equals(scheme);
    }
  }

  /**
   * The backup target {@code entryUrl} implies under a wrapper backed up to {@code wrapperUrl}.
   *
   * @param wrapperUrl the wrapper row's {@code url}, or null when it has none
   * @param entryUrl a {@code .gitmodules} entry's url, or a url a caller asks to store
   */
  public Result of(String wrapperUrl, String entryUrl) {
    String raw = entryUrl == null ? "" : entryUrl.trim();
    if (raw.isEmpty()) {
      return Result.NONE;
    }
    boolean relative = raw.startsWith("./") || raw.startsWith("../");
    String wrapper = wrapperUrl == null ? "" : wrapperUrl.trim();
    Forge forge = forgeOf(wrapper);
    boolean usable = forge != null;
    if (!relative && wrapper.isEmpty()) {
      return Result.refused(
          "the url '"
              + raw
              + "' is absolute and the wrapper has no backup url to compare it with. Commit it as"
              + " a relative url, ../<name>.git.");
    }
    if (!relative && !usable) {
      return Result.refused(
          "the url '"
              + raw
              + "' is absolute and the wrapper's backup url is not an https url on a forge, so no"
              + " absolute url is accepted. Commit it as a relative url, ../<name>.git.");
    }
    if (relative && wrapper.isEmpty()) {
      return Result.NONE;
    }

    String candidate = raw;
    if (relative) {
      candidate = submoduleParser.resolveSubmoduleUrl(wrapper, raw);
      if (submoduleParser.isQitsHostUrl(candidate)) {
        return Result.warned(qitsHostWarning(candidate));
      }
      if (!usable) {
        return Result.warned(
            "The wrapper's backup url is not an https url on a forge, so the backup target this"
                + " entry implies was not applied.");
      }
    } else if (submoduleParser.isQitsHostUrl(raw)) {
      // Refused like every url off the wrapper's forge, with the reason that says what it is.
      return Result.refused(qitsHostWarning(raw));
    }

    Origin origin = forge.local() ? parseLocal(candidate) : parsePlain(candidate);
    if (origin == null) {
      return Result.refused(
          "the url '"
              + raw
              + "' is not a plain https url: no credentials, query, fragment, percent-encoding or"
              + " . and .. segments.");
    }
    if (!origin.scheme().equals(forge.scheme()) || !origin.host().equals(forge.host())) {
      return Result.refused(
          "the url '"
              + raw
              + "' is not on the wrapper's forge ("
              + forge.scheme()
              + "://"
              + forge.host()
              + ").");
    }
    // A local wrapper confines absolute entries to its directory too: the Go rule admits another
    // organisation on the same forge, but on a filesystem "the same host" is every path there is.
    if ((relative || forge.local()) && !origin.path().startsWith(forge.dir())) {
      return Result.refused(
          "the url '"
              + raw
              + "' climbs out of the wrapper's forge organisation ("
              + forge.dir()
              + ").");
    }
    return Result.admitted(candidate);
  }

  private static String qitsHostWarning(String url) {
    return "The backup target this entry implies ("
        + url
        + ") is qits' own git host, so it was not applied — a repository cannot be its own"
        + " backup. Commit the entry's url as a relative one and give the wrapper a forge"
        + " remote.";
  }

  /** The wrapper's forge, or null when its url is not one a backup target can be compared with. */
  private Forge forgeOf(String wrapperUrl) {
    String u = wrapperUrl.trim();
    while (u.endsWith("/")) {
      u = u.substring(0, u.length() - 1);
    }
    if (u.isEmpty()) {
      return null;
    }
    Origin origin;
    if (isLocal(u)) {
      origin = parseLocal(u);
    } else {
      origin = parsePlain(u);
      if (origin != null
          && (!"https".equals(origin.scheme()) || submoduleParser.isQitsHostUrl(u))) {
        origin = null;
      }
    }
    if (origin == null) {
      return null;
    }
    String path = origin.path();
    return new Forge(origin.scheme(), origin.host(), path.substring(0, path.lastIndexOf('/') + 1));
  }

  private static boolean isLocal(String url) {
    return url.startsWith("/") || url.regionMatches(true, 0, "file:", 0, 5);
  }

  /** Only letters, digits and {@code . _ ~ / : -}. */
  private static boolean plain(String u) {
    if (u.isEmpty()) {
      return false;
    }
    for (int i = 0; i < u.length(); i++) {
      char c = u.charAt(i);
      boolean ok =
          (c >= 'a' && c <= 'z')
              || (c >= 'A' && c <= 'Z')
              || (c >= '0' && c <= '9')
              || c == '.'
              || c == '_'
              || c == '~'
              || c == '/'
              || c == ':'
              || c == '-';
      if (!ok) {
        return false;
      }
    }
    return true;
  }

  /** No {@code ""}, {@code .} or {@code ..} segment below the leading {@code /}. */
  private static boolean cleanPath(String path) {
    if (path == null || !path.startsWith("/")) {
      return false;
    }
    for (String segment : path.substring(1).split("/", -1)) {
      if (segment.isEmpty() || segment.equals(".") || segment.equals("..")) {
        return false;
      }
    }
    return true;
  }

  /** Go's {@code parsePlain}: a plain url with a host, no userinfo, query or fragment. */
  private static Origin parsePlain(String u) {
    if (!plain(u)) {
      return null;
    }
    URI uri;
    try {
      uri = new URI(u);
    } catch (URISyntaxException e) {
      return null;
    }
    if (uri.isOpaque()
        || uri.getScheme() == null
        || uri.getRawUserInfo() != null
        || uri.getHost() == null
        || uri.getHost().isEmpty()
        || uri.getRawQuery() != null
        || uri.getRawFragment() != null) {
      return null;
    }
    String path = uri.getRawPath();
    if (!cleanPath(path)) {
      return null;
    }
    String host = uri.getHost() + (uri.getPort() == -1 ? "" : ":" + uri.getPort());
    return new Origin(
        uri.getScheme().toLowerCase(Locale.ROOT), host.toLowerCase(Locale.ROOT), path);
  }

  /**
   * A local origin: an absolute path, or a {@code file:} url with no host; plain-checked like any
   * other candidate. Only ever asked when the wrapper itself is local.
   */
  private static Origin parseLocal(String u) {
    if (!plain(u)) {
      return null;
    }
    String path;
    if (u.startsWith("/")) {
      path = u;
    } else {
      URI uri;
      try {
        uri = new URI(u);
      } catch (URISyntaxException e) {
        return null;
      }
      if (uri.isOpaque()
          || !"file".equalsIgnoreCase(uri.getScheme())
          || uri.getRawUserInfo() != null
          || (uri.getRawAuthority() != null && !uri.getRawAuthority().isEmpty())
          || uri.getRawQuery() != null
          || uri.getRawFragment() != null) {
        return null;
      }
      path = uri.getRawPath();
    }
    return cleanPath(path) ? new Origin("file", "", path) : null;
  }
}
