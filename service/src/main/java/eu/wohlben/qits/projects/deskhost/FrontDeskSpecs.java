package eu.wohlben.qits.projects.deskhost;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import eu.wohlben.qits.projects.agenthost.ContainerProxyPath;
import eu.wohlben.qits.projects.control.AgentSurfaceConfigurationService;
import eu.wohlben.qits.projects.control.GitHostRouting;
import eu.wohlben.qits.projects.control.GitIdentity;
import eu.wohlben.qits.projects.control.ProjectService;
import eu.wohlben.qits.projects.entity.FrontDesk;
import eu.wohlben.qits.projects.entity.FrontDeskLifecycle;
import eu.wohlben.qits.projects.entity.Project;
import eu.wohlben.qits.projectsdaemon.protocol.DaemonProtocol;
import eu.wohlben.qits.projectsdaemon.protocol.ProjectAgentImage;
import eu.wohlben.qits.trust.TrustAnchors;
import io.quarkus.narayana.jta.QuarkusTransaction;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.function.Supplier;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.jboss.logging.Logger;

/**
 * What a project's front desk container is (qits-767): {@link #compose} turns a project and its
 * {@code front_desk} row into a {@link DeskSpec}, its canonical JSON and the SHA-256 of that JSON —
 * the {@code spec_hash} a roll compares. Since epic qits-1481 the spec is a DESK lease's {@code
 * LeaseSpec{image, env, user, limits}} ({@code targethost/DeskLeases}), and qits-system's runner
 * runs it.
 *
 * <p><b>Pure.</b> {@link #compose(Settings, Project, FrontDesk, Map, String)} reads nothing but its
 * arguments, so a golden test pins the whole spec for a fixed project, token and domain; the bean
 * method only gathers the configuration, the git identity and the agent configuration document.
 *
 * <p><b>Edge-only.</b> The desk runs on a runner's node and reaches the platform only through the
 * public edge, so every address it is given is a {@code <app>.qits.<domain>} one: there is no {@code
 * QITS_COMMISSIONED_*}, no {@code *_AUTH_TOKEN_URL} and no {@code *.internal}, {@code -qits-} or
 * {@code *.localhost} value.
 *
 * <p><b>One token.</b> The desk authenticates with its own {@code qits_tok_} ({@code QITS_TOKEN},
 * idp kind {@code agent-container}, {@code qits:agent}) — the daemon's, and nothing a session runs
 * on. {@code QITS_PROJECTS_DAEMON_DELIVERY} is always stated; it carries no interval, because the
 * delivery desk has no tick and runs only when a person prompts it (qits-1597). The tokens the
 * desk's sessions run on — the delivery token ({@code desk-delivery},
 * {@code qits:agent} and {@code qits:desk}) while the loop is on, the session token and every
 * refinement room's — are in <b>no</b> spec (qits-1482): {@link DeskSessionCredentials} hands them to
 * the daemon over the control socket ({@code sessionCredentials}), because anything in the
 * container's environment is readable by every process in it. {@code QITS_DELIVERY_TOKEN} left the
 * env with the daemon pin that reads the frame (capability 2): an older daemon would read no
 * delivery token at all, so the two ship together.
 * A domain that is blank, has no dot, or is {@code localhost}/{@code *.localhost} refuses to compose
 * ({@link EdgePlaneUnconfigured}, the belt qits-workspaces-service's {@code WorkspaceAddressPlane}
 * carries), and the desk reads FAILED with {@link #EDGE_PLANE_UNCONFIGURED}.
 *
 * <p><b>Mounts, network, init and the restart policy are not in the spec</b>: they are the DESK
 * slot policy of qits-system's runner, which also owns {@code HOME}, {@code CLAUDE_CONFIG_DIR} and
 * {@code BUILDKIT_HOST} and refuses a spec naming one ({@link #POLICY_OWNED_ENV}). {@code
 * CLAUDE_CONFIG_DIR} is therefore not in the env: the policy sets it to the same {@code
 * /claude-home/.claude} the desk always had.
 *
 * <p>The pieces moved here from {@code AgentContainerFactory} (the direct path qits-1111 deletes):
 * the image pin rule ({@link #imageVersion()}), the git identity env, the agent configuration
 * document, the limits, the user (the host uid) and the claude mount.
 */
@ApplicationScoped
public class FrontDeskSpecs {

  private static final Logger LOG = Logger.getLogger(FrontDeskSpecs.class);

  /** The failure detail of a desk whose spec cannot be composed for want of a public domain. */
  public static final String EDGE_PLANE_UNCONFIGURED = "EDGE_PLANE_UNCONFIGURED";

  /**
   * The env a held trust-anchor bundle travels as (qits-2637, epic qits-2524): {@code
   * eu.wohlben.qits.trust.TrustAnchors#envEntry()}'s key. Left out of a {@link DeskSpec} entirely
   * while no bundle is held yet — graceful degradation, never a failed compose — and, once held,
   * added to {@link #compose(Project, FrontDesk)}'s env <em>after</em> the pure {@link
   * #compose(Settings, Project, FrontDesk, Map, String)} returns, so neither the golden-tested pure
   * method nor a consumer pact recording it ever has to know this key exists. {@link
   * #canonicalMap(DeskSpec)} strips it back out before hashing or serializing to canonical JSON, so
   * a bundle rotation — the poll runs every ten minutes, with nothing here driving it — changes
   * neither {@code spec_hash} nor the stored {@code spec_json}: it can never be what {@link
   * eu.wohlben.qits.projects.deskhost.FrontDeskSpecRoll} reads as "the desk has a new spec", and so
   * it can never roll or recreate a running desk by itself. The env a lease actually sends the
   * target ({@code DeskLeases#leaseSpec}, read off {@link DeskSpec#env()} directly) still carries
   * whatever value was held at that moment — a create, or an unrelated roll the hash-compared
   * fields did trigger, picks up the current bundle, which is exactly "it applies at the next
   * creation" (and costs nothing extra on a roll some other change already caused).
   */
  public static final String TRUST_ANCHORS_ENV = "QITS_TRUST_ANCHORS";

  /**
   * The environment keys qits-system's slot policy owns: a lease spec naming one is FAILED by the
   * target (qits-system-runner's {@code SlotPolicy.OWNED_ENV}).
   */
  public static final java.util.Set<String> POLICY_OWNED_ENV =
      java.util.Set.of("HOME", "CLAUDE_CONFIG_DIR", "BUILDKIT_HOST");

  /** Where the target mounts the node's agent home in a desk. */
  public static final String CLAUDE_MOUNT = "/claude-home";

  static final String MAVEN_MOUNT = "/caches/m2";

  static final String PNPM_MOUNT = "/caches/pnpm";

  static final String PLATFORM_PROJECT = "qits";

  /** The daemon's own environment name for the resolved agent configuration document. */
  public static final String AGENT_CONFIGURATION_ENV = "QITS_PROJECTS_DAEMON_AGENT_CONFIGURATION";

  /** Where the daemon writes {@link #AGENT_CONFIGURATION_ENV} before it starts anything. */
  public static final String AGENT_CONFIGURATION_PATH_ENV =
      "QITS_PROJECTS_DAEMON_AGENT_CONFIGURATION_PATH";

  /** Canonical JSON: sorted keys at every level, nulls written. */
  private static final ObjectMapper CANONICAL =
      new ObjectMapper().configure(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS, true);

  /** The image repository, registry host included ({@code registry.qits.<domain>/...}). */
  @ConfigProperty(name = "qits.projects.agent-image-repo")
  String imageRepo;

  /** The emergency hatch over the pin; shipped unset. */
  @ConfigProperty(name = "qits.projects.agent-image-version-override")
  Optional<String> imageVersionOverride;

  @ConfigProperty(name = "qits.domain")
  Optional<String> domain;

  @ConfigProperty(name = "qits.projects.agent-timezone")
  Optional<String> timezone;

  @ConfigProperty(name = "qits.projects.agent-memory-limit")
  Optional<String> memoryLimit;

  @ConfigProperty(name = "qits.projects.agent-pids-limit")
  Optional<String> pidsLimit;

  @ConfigProperty(name = "qits.projects.agent-cpus")
  Optional<String> cpus;

  @ConfigProperty(name = "qits.projects.agent-oom-score-adj", defaultValue = "800")
  Integer oomScoreAdj;

  /** {@code --user}; unset is the host uid this service runs as, as the direct path used. */
  @ConfigProperty(name = "qits.projects.agent-user")
  Optional<String> user;

  @ConfigProperty(name = "qits.projects.daemon-api-token", defaultValue = "qits-projects-daemon")
  String daemonApiToken;

  @ConfigProperty(name = "qits.projects.daemon-api-port", defaultValue = "13338")
  int daemonApiPort;

  @ConfigProperty(name = "qits.projects.daemon-hooks-port", defaultValue = "13337")
  int daemonHooksPort;

  @ConfigProperty(
      name = "qits.projects.agent-configuration-path",
      defaultValue = "/tmp/qits/agent-configuration.json")
  String agentConfigurationPath;

  @Inject GitIdentity gitIdentity;

  @Inject GitHostRouting routing;

  @Inject AgentSurfaceConfigurationService surfaces;

  @Inject ObjectMapper json;

  @Inject TrustAnchors anchors;

  /** A suite composing for a dotted domain without restarting the application; null restores. */
  private volatile String domainOverride;

  public void domainOverride(String domain) {
    this.domainOverride = domain;
  }

  /**
   * A suite's stand-in for {@link #anchors}' answer, bypassing CDI entirely; null restores the
   * injected bean. Deliberately typed as a supplier of the *answer* rather than as a second
   * {@code TrustAnchors} — Quarkus indexes this module's test classes in an unrestricted bean
   * archive, so even an unannotated {@code TrustAnchors} subclass is discovered as a second bean
   * of that type, which either wins the ambiguity and then fails every suite's boot invoking its
   * inherited, package-private {@code start(StartupEvent)} observer across two {@code
   * QuarkusClassLoader}s ({@code IllegalAccessError}), or loses it to an {@code
   * AmbiguousResolutionException} at this very field — both measured here; see {@code
   * deskhost.FakeTrustAnchors}' javadoc. A plain functional value has no type ArC would ever
   * resolve this injection point to. Set through a method call on the injected proxy, the way
   * {@link #domainOverride} already is, so it still reaches the contextual instance.
   */
  private volatile Supplier<Optional<Map.Entry<String, String>>> anchorsOverride;

  public void anchorsOverride(Supplier<Optional<Map.Entry<String, String>>> override) {
    this.anchorsOverride = override;
  }

  /** {@link #anchorsOverride} when a suite set one, else {@link #anchors}' own answer. */
  private Optional<Map.Entry<String, String>> anchorEntry() {
    Supplier<Optional<Map.Entry<String, String>>> override = anchorsOverride;
    return override != null ? override.get() : anchors.envEntry();
  }

  /** Everything a spec is composed from that is configuration rather than the project or the row. */
  public record Settings(
      String domain,
      String imageRepo,
      String imageVersion,
      String timezone,
      String user,
      String memory,
      Long pidsLimit,
      String cpus,
      Integer oomScoreAdj,
      String daemonApiToken,
      int daemonApiPort,
      int daemonHooksPort,
      String agentConfigurationPath,
      boolean gitHostGo,
      boolean gitHostGoWrites) {

    /** Settings for the Java githost: both toggles off. */
    public Settings(
        String domain,
        String imageRepo,
        String imageVersion,
        String timezone,
        String user,
        String memory,
        Long pidsLimit,
        String cpus,
        Integer oomScoreAdj,
        String daemonApiToken,
        int daemonApiPort,
        int daemonHooksPort,
        String agentConfigurationPath) {
      this(
          domain,
          imageRepo,
          imageVersion,
          timezone,
          user,
          memory,
          pidsLimit,
          cpus,
          oomScoreAdj,
          daemonApiToken,
          daemonApiPort,
          daemonHooksPort,
          agentConfigurationPath,
          false,
          false);
    }
  }

  /**
   * A desk's container, as a DESK lease's spec carries it: the image, the environment, the user and
   * the limits. The environment holds the lease's token, so it is never printed.
   */
  public record DeskSpec(
      String image,
      Map<String, String> env,
      String user,
      String memory,
      String memorySwap,
      Long pidsLimit,
      String cpus,
      Integer oomScoreAdj) {
    @Override
    public String toString() {
      return "DeskSpec[image=" + image + ", user=" + user + ", memory=" + memory + "]";
    }
  }

  /** A composed spec: the record, its canonical JSON (what {@code spec_json} holds) and the hash. */
  public record Composed(DeskSpec spec, String json, String hash) {}

  /** The domain is not one an edge-only desk can be addressed under. */
  public static final class EdgePlaneUnconfigured extends RuntimeException {
    public EdgePlaneUnconfigured(String domain) {
      super(
          EDGE_PLANE_UNCONFIGURED
              + ": qits-projects knows no public dotted domain (QITS_DOMAIN is '"
              + domain
              + "'), so a front desk has no edge address to dial");
    }
  }

  // --- the pin -----------------------------------------------------------------------------------

  /**
   * The project-agent image's tag: {@code qits.projects.agent-image-version-override} if set (blank
   * counts as unset), else {@link ProjectAgentImage#VERSION}, the pinned daemon protocol's version.
   * The one resolution of that rule: the pins route, the runner health check, the capability relay
   * and every spec read it here.
   */
  public String imageVersion() {
    return imageVersionOverride.filter(version -> !version.isBlank()).orElse(pinnedImageVersion());
  }

  /**
   * The pin alone, with no override: {@link ProjectAgentImage#VERSION}, the version of the
   * daemon-protocol jar this reactor pins. {@code ProjectAgentDaemonPinIT} proves the daemon at this
   * version still speaks this service's codec.
   */
  public static String pinnedImageVersion() {
    return ProjectAgentImage.VERSION;
  }

  /** The configured image repository, as {@code GET /projects/api/pins} names it. */
  public String imageRepo() {
    return imageRepo;
  }

  /** The image a desk runs, at the edge registry; null while the domain is unconfigured. */
  public String imageOrNull() {
    try {
      return image(settings());
    } catch (EdgePlaneUnconfigured unconfigured) {
      return null;
    }
  }

  /** Where the runner mounts the agent home; the login command lays it out the same way. */
  public String claudeMount() {
    return CLAUDE_MOUNT;
  }

  /** The uid this service runs as: the desk's {@code --user} unless {@code agent-user} is set. */
  public long hostUid() {
    try {
      Object uid = Files.getAttribute(Path.of(System.getProperty("user.home")), "unix:uid");
      return ((Number) uid).longValue();
    } catch (Exception e) {
      return 1000L;
    }
  }

  /** A desk's {@code --user}: {@code qits.projects.agent-user}, else the host uid. */
  public String deskUser() {
    return set(user).orElseGet(() -> Long.toString(hostUid()));
  }

  // --- composing ---------------------------------------------------------------------------------

  /**
   * The project's desk spec as it stands now, with the trust-anchor bundle added to its env when
   * one is held ({@link #withTrustAnchors}). Throws {@link EdgePlaneUnconfigured}.
   */
  public Composed compose(Project project, FrontDesk row) {
    Settings settings = settings();
    domainOf(settings.domain()); // refuse before building the document
    Composed composed =
        compose(settings, project, row, gitIdentity.envMap(), agentConfiguration(settings));
    return withTrustAnchors(composed);
  }

  /**
   * {@code composed} with {@link #TRUST_ANCHORS_ENV} added to its env when {@link
   * TrustAnchors#envEntry()} holds a bundle; {@code composed} unchanged otherwise. The json and the
   * hash are rebuilt from the new spec, but {@link #canonicalMap(DeskSpec)} leaves the key out of
   * both — see {@link #TRUST_ANCHORS_ENV}'s javadoc for why that is what makes a bundle rotation
   * alone unable to roll or recreate a running desk.
   */
  private Composed withTrustAnchors(Composed composed) {
    Optional<Map.Entry<String, String>> entry = anchorEntry();
    if (entry.isEmpty()) {
      return composed;
    }
    DeskSpec spec = composed.spec();
    Map<String, String> env = new LinkedHashMap<>(spec.env());
    env.put(entry.get().getKey(), entry.get().getValue());
    DeskSpec withAnchors =
        new DeskSpec(
            spec.image(),
            env,
            spec.user(),
            spec.memory(),
            spec.memorySwap(),
            spec.pidsLimit(),
            spec.cpus(),
            spec.oomScoreAdj());
    String canonical = canonical(withAnchors);
    return new Composed(withAnchors, canonical, sha256(canonical));
  }

  /** The configuration as it stands now. */
  public Settings settings() {
    String d = domainOverride != null ? domainOverride : domain.orElse(null);
    return new Settings(
        d,
        imageRepo,
        imageVersion(),
        set(timezone).orElse(null),
        deskUser(),
        set(memoryLimit).orElse(null),
        pids(),
        set(cpus).orElse(null),
        oomScoreAdj,
        daemonApiToken,
        daemonApiPort,
        daemonHooksPort,
        agentConfigurationPath,
        // githost-go-agent-reads, read when the spec is composed: a desk takes it at its next
        // creation or roll (qits-3142; removed with qits-3168).
        routing != null && routing.on(GitHostRouting.Stage.AGENT_READS),
        // githost-go-writes, read at the same time: the push base (qits-3142; qits-3168).
        routing != null && routing.on(GitHostRouting.Stage.WRITES));
  }

  /**
   * The spec, pure. {@code identity} is the git identity env, {@code document} the serialized agent
   * configuration document (ignored when {@code settings.agentConfigurationPath()} is blank).
   */
  public static Composed compose(
      Settings settings,
      Project project,
      FrontDesk row,
      Map<String, String> identity,
      String document) {
    String d = domainOf(settings.domain());
    String projectId = project.id;
    FrontDeskLifecycle lifecycle =
        project.frontDeskLifecycle == null
            ? FrontDeskLifecycle.ON_DEMAND
            : project.frontDeskLifecycle;
    Map<String, String> env = new LinkedHashMap<>();
    if (settings.timezone() != null) {
      env.put("TZ", settings.timezone());
    }
    env.put(
        "QITS_PROJECTS_DAEMON_URL",
        "wss://" + host("projects", d) + DaemonProtocol.CONTROL_SOCKET_PATH_PREFIX + projectId);
    env.put("QITS_PROJECTS_DAEMON_API_BASE_PATH", ContainerProxyPath.base(projectId));
    env.put("QITS_PROJECTS_DAEMON_PROJECT_ID", projectId);
    env.put("QITS_PROJECTS_DAEMON_REPO_NAME", ProjectService.wrapperName(project));
    // The Go githost while githost-go-agent-reads was on at composition (qits-3142; qits-3168).
    String gitHost = host(settings.gitHostGo() ? "githost-go" : "githost", d);
    env.put("QITS_PROJECTS_DAEMON_GIT_BASE", "https://" + gitHost + "/git");
    // The push base, from githost-go-writes at composition: the daemon sends every push in the
    // container here, so agent reads move no pushes (qits-3142; removed with qits-3168).
    String pushHost = host(settings.gitHostGoWrites() ? "githost-go" : "githost", d);
    env.put("QITS_PROJECTS_DAEMON_GIT_PUSH_URL", "https://" + pushHost + "/git");
    env.put("QITS_PROJECTS_DAEMON_API_TOKEN", settings.daemonApiToken());
    env.put("QITS_PROJECTS_DAEMON_API_PORT", Integer.toString(settings.daemonApiPort()));
    env.put("QITS_PROJECTS_DAEMON_HOOKS_PORT", Integer.toString(settings.daemonHooksPort()));
    env.put("QITS_PROJECTS_DAEMON_CLAUDE_MOUNT", CLAUDE_MOUNT);
    String path = settings.agentConfigurationPath();
    if (path != null && !path.isBlank() && document != null) {
      env.put(AGENT_CONFIGURATION_PATH_ENV, path);
      env.put(AGENT_CONFIGURATION_ENV, document);
    }
    env.put("QITS_PROJECTS_DAEMON_LIFECYCLE", lifecycle.name());
    env.put("QITS_PROJECTS_DAEMON_DELIVERY", project.deliveryEnabled ? "on" : "off");
    env.put("QITS_TOKEN", nullToEmpty(row.tokenValue));
    env.put("QITS_TOKEN_SUBJECT", nullToEmpty(row.tokenSubject));
    env.put("QITS_DOMAIN", d);
    env.put("GIT_CONFIG_GLOBAL", "/etc/qits-gitconfig");
    env.put("QITS_GIT_AUTH_HOST", gitHost);
    // The credential helper answers one host; it also answers the others this container reaches
    // (qits-3153). The checkout follows the Go githost, but agents still reach the public githost
    // address (clone urls); and a push base apart from the clone base needs its host too.
    Set<String> extraHosts = new LinkedHashSet<>();
    if (settings.gitHostGo()) {
      extraHosts.add(host("githost", d));
    }
    if (!pushHost.equals(gitHost)) {
      extraHosts.add(pushHost);
    }
    if (!extraHosts.isEmpty()) {
      env.put("QITS_GIT_AUTH_EXTRA_HOSTS", String.join(",", extraHosts));
    }
    env.put("QITS_PLATFORM_MCP_URL", "https://" + host("mcp", d) + "/mcp");
    if (identity != null) {
      identity.forEach(env::put);
    }
    env.put("KIMI_CODE_HOME", CLAUDE_MOUNT + "/.kimi-code");
    env.put("MAVEN_OPTS", "-Dmaven.repo.local=" + MAVEN_MOUNT);
    env.put("npm_config_store_dir", PNPM_MOUNT + "/store");
    DeskSpec spec =
        new DeskSpec(
            image(settings),
            env,
            settings.user(),
            settings.memory(),
            settings.memory(),
            settings.pidsLimit(),
            settings.cpus(),
            settings.oomScoreAdj());
    String canonical = canonical(spec);
    return new Composed(spec, canonical, sha256(canonical));
  }

  /** The image at the edge registry: the configured repository's registry rewritten. */
  static String image(Settings settings) {
    String d = domainOf(settings.domain());
    String reference = settings.imageRepo() + ":" + settings.imageVersion();
    int slash = reference.indexOf('/');
    if (slash <= 0) {
      return reference;
    }
    String registry = reference.substring(0, slash).toLowerCase(Locale.ROOT);
    if (!registrySpellings(settings.imageRepo(), d).contains(registry)) {
      return reference;
    }
    return host("registry", d) + reference.substring(slash);
  }

  /**
   * The registry spellings rewritten: this domain's own edge registry — the shipped repository
   * already names it once {@code ${QITS_DOMAIN}} resolves — and whatever registry host the
   * configured repository names (a first segment with a dot or a port is a host, as docker reads
   * it).
   */
  private static List<String> registrySpellings(String repo, String domain) {
    List<String> spellings = new ArrayList<>(List.of(host("registry", domain)));
    int slash = repo == null ? -1 : repo.indexOf('/');
    if (slash > 0) {
      String first = repo.substring(0, slash).toLowerCase(Locale.ROOT);
      if (first.contains(".") || first.contains(":")) {
        spellings.add(first);
      }
    }
    return spellings;
  }

  /** The folded public domain, or {@link EdgePlaneUnconfigured}. */
  static String domainOf(String domain) {
    String folded =
        domain == null
            ? ""
            : domain.trim().toLowerCase(Locale.ROOT).replaceAll("^\\.+|\\.+$", "");
    if (folded.isEmpty()
        || folded.indexOf('.') < 0
        || folded.equals("localhost")
        || folded.endsWith(".localhost")) {
      throw new EdgePlaneUnconfigured(domain == null ? "" : domain.trim());
    }
    return folded;
  }

  private static String host(String app, String domain) {
    return app + "." + PLATFORM_PROJECT + "." + domain;
  }

  // --- canonical JSON and the hash ---------------------------------------------------------------

  /**
   * The spec as a map with sorted keys at every level, nulls kept — {@link #TRUST_ANCHORS_ENV}
   * excluded from {@code env} always, whether or not this exact spec carries it. That is what
   * keeps {@link #canonical} and {@link #sha256} from ever reflecting a bundle rotation: the key
   * travels in {@link DeskSpec#env()} for the lease that is actually sent, never in what a roll or
   * a create is compared against.
   */
  static Map<String, Object> canonicalMap(DeskSpec spec) {
    Map<String, Object> map = new TreeMap<>();
    map.put("image", spec.image());
    Map<String, String> env = new TreeMap<>(spec.env());
    env.remove(TRUST_ANCHORS_ENV);
    map.put("env", env);
    map.put("user", spec.user());
    map.put("memory", spec.memory());
    map.put("memorySwap", spec.memorySwap());
    map.put("pidsLimit", spec.pidsLimit());
    map.put("cpus", spec.cpus());
    map.put("oomScoreAdj", spec.oomScoreAdj());
    return map;
  }

  /** The canonical JSON of the whole spec, env included, keys sorted. */
  public static String canonical(DeskSpec spec) {
    try {
      return CANONICAL.writeValueAsString(canonicalMap(spec));
    } catch (JsonProcessingException e) {
      throw new IllegalStateException("Could not serialize a desk spec", e);
    }
  }

  /** The spec a stored {@code spec_json} holds. */
  public static DeskSpec parse(String specJson) {
    try {
      @SuppressWarnings("unchecked")
      Map<String, Object> map = CANONICAL.readValue(specJson, Map.class);
      @SuppressWarnings("unchecked")
      Map<String, Object> rawEnv = (Map<String, Object>) map.get("env");
      Map<String, String> env = new TreeMap<>();
      if (rawEnv != null) {
        rawEnv.forEach((k, v) -> env.put(k, v == null ? null : v.toString()));
      }
      Number pids = (Number) map.get("pidsLimit");
      Number oom = (Number) map.get("oomScoreAdj");
      return new DeskSpec(
          (String) map.get("image"),
          env,
          (String) map.get("user"),
          (String) map.get("memory"),
          (String) map.get("memorySwap"),
          pids == null ? null : pids.longValue(),
          (String) map.get("cpus"),
          oom == null ? null : oom.intValue());
    } catch (JsonProcessingException | ClassCastException e) {
      throw new IllegalStateException("A stored desk spec could not be read back", e);
    }
  }

  /** SHA-256 hex of the UTF-8 bytes. */
  public static String sha256(String text) {
    try {
      MessageDigest digest = MessageDigest.getInstance("SHA-256");
      return HexFormat.of().formatHex(digest.digest(text.getBytes(StandardCharsets.UTF_8)));
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException("SHA-256 is unavailable", e);
    }
  }

  // --- helpers -----------------------------------------------------------------------------------

  private String agentConfiguration(Settings settings) {
    String path = settings.agentConfigurationPath();
    if (path == null || path.isBlank()) {
      return null;
    }
    try {
      // The store is read in a transaction of its own: a spec is composed from a socket frame, a
      // sweep or a door alike, and only some of those stand in a request context.
      return json.writeValueAsString(
          QuarkusTransaction.requiringNew().call(() -> surfaces.documentForContainerSpec()));
    } catch (JsonProcessingException e) {
      throw new IllegalStateException(
          "Could not serialize the agent configuration document for a front desk", e);
    }
  }

  private Long pids() {
    String value = set(pidsLimit).orElse(null);
    if (value == null) {
      return null;
    }
    try {
      return Long.valueOf(value.trim());
    } catch (NumberFormatException e) {
      LOG.warnf("qits.projects.agent-pids-limit is not a number ('%s'); no pids cap is set", value);
      return null;
    }
  }

  private static Optional<String> set(Optional<String> value) {
    return value == null ? Optional.empty() : value.map(String::trim).filter(v -> !v.isEmpty());
  }

  private static String nullToEmpty(String value) {
    return value == null ? "" : value;
  }
}
