package eu.wohlben.qits.projects.control;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;
import java.util.Optional;
import org.eclipse.microprofile.config.inject.ConfigProperty;

/**
 * Which git host a call goes to while the Java and the Go githost run side by side (epic qits-3133,
 * qits-3142): the one seam every githost address in this service passes through.
 *
 * <p>Each {@link Stage} is one qits-toggles toggle. When it is on and {@code qits.githost-go.url}
 * is set, {@link #base} answers the Go githost's base; otherwise it answers the base the caller
 * already had, unchanged — so with every toggle off nothing differs from before. The toggle is read
 * at call time; the reader caches an answer for a few seconds at most.
 *
 * <p>Temporary: this class, its toggles and {@code qits.githost-go.url} go with qits-3168.
 */
@ApplicationScoped
public class GitHostRouting {

  /** The toggles this service follows. CI reads ({@code githost-go-ci-reads}) are not its own. */
  public enum Stage {
    /** REST reads of the git host and the mirror's clone, fetch and {@code ls-remote}. */
    API_READS("githost-go-api-reads"),
    /** The clone and fetch base of a desk container, baked in at its creation. */
    AGENT_READS("githost-go-agent-reads"),
    /** Pushes and every repository-changing API call. */
    WRITES("githost-go-writes");

    private final String slug;

    Stage(String slug) {
      this.slug = slug;
    }

    public String slug() {
      return slug;
    }
  }

  /** The Go githost: scheme, host and port, no path — the shape of {@code qits.githost.url}. */
  @ConfigProperty(name = "qits.githost-go.url")
  Optional<String> goUrl = Optional.empty();

  @Inject Instance<GitHostToggles> toggles;

  /** Whether {@code stage} goes to the Go githost now. */
  public boolean on(Stage stage) {
    return goBase().isPresent() && reader().map(reader -> reader.on(stage.slug())).orElse(false);
  }

  /** A unit test's reader, in place of the injected one. */
  GitHostToggles testReader;

  private Optional<GitHostToggles> reader() {
    if (testReader != null) {
      return Optional.of(testReader);
    }
    return toggles != null && toggles.isResolvable()
        ? Optional.of(toggles.get())
        : Optional.empty();
  }

  /**
   * The Go githost's base when {@code stage} is on, else {@code today} exactly. A blank {@code
   * today} (a flow switched off by its own key) stays blank.
   */
  public String base(Stage stage, String today) {
    if (today == null || today.isBlank() || !on(stage)) {
      return today;
    }
    return goBase().orElse(today);
  }

  /** {@code null}-safe {@link #base}: a context without the bean (a plain unit test) is off. */
  public static String base(GitHostRouting routing, Stage stage, String today) {
    return routing == null ? today : routing.base(stage, today);
  }

  private Optional<String> goBase() {
    if (goUrl == null || goUrl.isEmpty()) {
      return Optional.empty();
    }
    String base = goUrl.get().trim();
    while (base.endsWith("/")) {
      base = base.substring(0, base.length() - 1);
    }
    return base.isEmpty() ? Optional.empty() : Optional.of(base);
  }
}
