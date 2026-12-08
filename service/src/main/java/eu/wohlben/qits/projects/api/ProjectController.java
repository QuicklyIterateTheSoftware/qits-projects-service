package eu.wohlben.qits.projects.api;

import eu.wohlben.qits.projects.control.BackupPushService;
import eu.wohlben.qits.projects.control.ProjectReconcileService;
import eu.wohlben.qits.projects.control.ProjectReconciliation;
import eu.wohlben.qits.projects.control.ProjectService;
import eu.wohlben.qits.projects.control.RepositoryService;
import eu.wohlben.qits.projects.control.WrapperReconcileService;
import eu.wohlben.qits.projects.dto.ProjectDto;
import eu.wohlben.qits.projects.dto.RepositoryDto;
import eu.wohlben.qits.projects.entity.ProjectDnsRecord;
import eu.wohlben.qits.projects.entity.ProjectDnsRecordType;
import eu.wohlben.qits.projects.error.DomainException;
import eu.wohlben.qits.projects.error.NotFoundException;
import eu.wohlben.qits.projects.mapper.ProjectMapper;
import eu.wohlben.qits.projects.mapper.RepositoryMapper;
import eu.wohlben.qits.projects.persistence.RepositoryNameRepository;
import eu.wohlben.qits.projects.security.AgentAccess;
import eu.wohlben.qits.projects.validation.DnsFqdn;
import eu.wohlben.qits.projects.validation.DnsRecordValue;
import eu.wohlben.qits.projects.validation.NotBlankIfPresent;
import eu.wohlben.qits.projects.validation.ProjectSlug;
import io.quarkus.security.identity.SecurityIdentity;
import jakarta.inject.Inject;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.DELETE;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.PUT;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.core.MediaType;
import java.util.Comparator;
import java.util.List;
import org.eclipse.microprofile.openapi.annotations.Operation;
import org.eclipse.microprofile.openapi.annotations.media.Content;
import org.eclipse.microprofile.openapi.annotations.media.Schema;
import org.eclipse.microprofile.openapi.annotations.responses.APIResponse;
import org.jboss.resteasy.reactive.ResponseStatus;

@Path("/projects")
@Produces(MediaType.APPLICATION_JSON)
@Consumes(MediaType.APPLICATION_JSON)
@jakarta.annotation.security.RolesAllowed({"qits:admin", "qits:admin-agent", "qits:desk-admin"})
public class ProjectController {

  @Inject ProjectService projectService;

  /** The manual drift remedy's orchestration — see {@link #reconcile}. */
  @Inject ProjectReconcileService projectReconcileService;

  /** The wrapper-driven repository reconcile — see {@link #reconcileRepositories}. */
  @Inject WrapperReconcileService wrapperReconcileService;

  /** The debounced backup runner the project-wide trigger hands off to. */
  @Inject BackupPushService backupPushService;

  @Inject RepositoryService repositoryService;

  @Inject ProjectMapper projectMapper;

  @Inject RepositoryMapper repositoryMapper;

  @Inject SecurityIdentity identity;

  /**
   * The project's delivery desk ({@code qits:desk}, qits-1596) holds the coordinator's project
   * writes here — the name and description, the dns reconcile, the repository reconcile and the two
   * additive creates (as {@code qits:agent}) — bound to its token's {@code project}: the project is
   * read first, so an unknown id is still a 404, then another project's is a 403. Every other caller
   * passes untouched. Creating a project, deleting one and the backup push stay off the desk: a new
   * project is outside the one it is bound to, deleting its own takes the desk and its rights with
   * it, and a backup is a push.
   */
  private void requireDeskProject(String projectId) {
    if (AgentAccess.isDesk(identity)) {
      projectService.get(projectId); // 404 for an unknown project, before the binding
      AgentAccess.requireDeskProject(identity, projectId);
    }
  }

  /**
   * Binds every caller that does not reach every project ({@link AgentAccess#isPlatformWide}) to its
   * token's {@code project} claim (qits-3436): an agent and the desk's coordinator rights as well as
   * the desk, where {@link #requireDeskProject} binds only a {@code qits:desk} token. The project is
   * read first, so an unknown id is still a 404; another project's, or a token with no {@code
   * project} claim at all, is a 403.
   */
  private void requireCallerProject(String projectId) {
    if (AgentAccess.isPlatformWide(identity)) {
      return;
    }
    projectService.get(projectId); // 404 for an unknown project, before the binding
    AgentAccess.requireDeskProject(identity, projectId);
    if (!AgentAccess.coversProject(identity, projectId)) {
      throw new DomainException(
          403, "This token may act only in its own project, and this belongs to another.");
    }
  }

  // --- Project CRUD ---

  /**
   * @param slug the git-safe, immutable, <b>unique</b> project identity the wrapper repository is
   *     named after ({@code <slug>-<slug>}) and the upstream backup organisation is named by.
   *     Optional — derived from {@code name} when omitted, and a derived one takes the next free
   *     {@code -2}, {@code -3}, …. Supplied and already taken is a <b>409</b>, because the value is
   *     then a statement about which upstream this project backs up to. Unlike {@code name} it can
   *     never be changed afterwards, so a wrapper's alias cannot go stale.
   * @param url an existing upstream to adopt as the wrapper repository. Optional — omitted, the
   *     wrapper is initialized locally with no backup remote. An adopted upstream may be completely
   *     empty (it is seeded with the project template skeleton) but its basename must be exactly
   *     {@code <slug>-<slug>}.
   * @param dns the domain the project resolves through — <b>required</b>. A project is a deployable
   *     application and a deployable application has an address; asking for it here is what stops
   *     "which hostname is this?" from being a question answered later, by hand, per project. The
   *     columns behind it are nullable and {@code ProjectDto} carries null back out, because rows
   *     created before this field existed and self-seeded projects without a configured domain both
   *     exist — but there is no way to create a new one that way. See {@code ProjectDnsRecord} for
   *     why the whole field is a declared placeholder.
   */
  public static record CreateProjectRequest(
      @NotBlank String name,
      @ProjectSlug String slug,
      String description,
      String url,
      @NotNull @Valid DnsSpec dns) {
    /**
     * The record handed to the domain registrar port verbatim.
     *
     * <p>Its own type rather than {@code ProjectDnsRecordDto}: the response DTO is nullable in all
     * three fields (a legacy row has none) while every field here is required, and one shared type
     * would have to describe the looser of the two — which would put the requiredness of a
     * <em>request</em> field out of the document a client is generated from.
     *
     * @param domain the whole fully-qualified name, lowercase, never zone-relative
     * @param value the address or CNAME target — required for every type, a CNAME included
     */
    public record DnsSpec(
        @NotNull @DnsFqdn String domain,
        @NotNull ProjectDnsRecordType type,
        @NotNull @DnsRecordValue String value) {}

    /**
     * @param wrapper the wrapper repository project creation always ends with.
     */
    public record Response(ProjectDto project, RepositoryDto wrapper) {}
  }

  @POST
  @APIResponse(responseCode = "200", description = "The project exists, with its wrapper repository")
  @APIResponse(
      responseCode = "409",
      description = "The supplied slug already names another project — slugs are unique")
  @jakarta.annotation.security.RolesAllowed({"qits:admin", "qits:admin-agent"})
  public CreateProjectRequest.Response create(@Valid CreateProjectRequest request) {
    var project =
        projectService.create(
            request.name(),
            request.slug(),
            request.description(),
            request.url(),
            toEntity(request.dns()));
    var wrapper = projectService.findWrapper(project.id).orElseThrow();
    return new CreateProjectRequest.Response(
        projectMapper.toDto(project), repositoryMapper.toDto(wrapper));
  }

  /**
   * The request's dns object as the embeddable the service stores. Null-tolerant even though the
   * field is {@code @NotNull}: Bean Validation is the guard, not this method, and a null here would
   * be a validation hole rather than something to throw a second, worse error about.
   */
  private static ProjectDnsRecord toEntity(CreateProjectRequest.DnsSpec dns) {
    return dns == null ? null : new ProjectDnsRecord(dns.domain(), dns.type(), dns.value());
  }

  public static record GetProjectRequest() {
    public record Response(ProjectDto project) {}
  }

  @GET
  @jakarta.annotation.security.RolesAllowed({"qits:admin", "qits:admin-agent", "qits:desk-admin", "qits:agent"})
  @Path("/{id}")
  @Operation(operationId = "getProject")
  public GetProjectRequest.Response get(@PathParam("id") String id) {
    var project = projectService.get(id);
    return new GetProjectRequest.Response(projectMapper.toDto(project));
  }

  public static record ListProjectsRequest() {
    public record Response(List<Entry> entries) {
      public record Entry(ProjectDto project) {}
    }
  }

  /**
   * <b>Two kinds of caller, so two roles.</b> The projects overview is a browser's, and the machine
   * that seeds this platform has to find the project the platform's own repositories belong to
   * before it can register any of them — it holds a name, and this is where a name becomes an id.
   * Spelled in full because a method-level {@code @RolesAllowed} REPLACES the class-level one.
   */
  @GET
  @jakarta.annotation.security.RolesAllowed({"qits:admin", "qits:admin-agent", "qits:desk-admin", "qits:system", "qits:agent"})
  @Operation(operationId = "listProjects")
  public ListProjectsRequest.Response list() {
    var projects = projectService.list();
    var entries =
        projects.stream()
            .map(p -> new ListProjectsRequest.Response.Entry(projectMapper.toDto(p)))
            .toList();
    return new ListProjectsRequest.Response(entries);
  }

  public static record UpdateProjectRequest(@NotBlankIfPresent String name, String description) {
    public record Response(ProjectDto project) {}
  }

  @PUT
  @Path("/{id}")
  @jakarta.annotation.security.RolesAllowed({"qits:admin", "qits:admin-agent", "qits:desk-admin", "qits:desk"})
  public UpdateProjectRequest.Response update(
      @PathParam("id") String id, @Valid UpdateProjectRequest request) {
    requireDeskProject(id);
    var project = projectService.update(id, request.name(), request.description());
    return new UpdateProjectRequest.Response(projectMapper.toDto(project));
  }

  /**
   * The manual drift remedy (main-environment-plan.md §5): re-assert this project's stored dns
   * record through the domain registrar port, synchronously, and answer with what it came to.
   *
   * <p>Nothing implements that port today — qits-platform-dns did and is gone from the platform — so
   * the answer is currently {@code FAILED} saying no registrar is wired. The route stays because it
   * is the remedy the moment one ships.
   *
   * <p><b>A failure is still a 200.</b> The outcome <em>is</em> the result, so the only error is the
   * one thing that makes the request itself wrong: an unknown project, a 404 like every other
   * project route.
   *
   * <p>It used to re-assert a deployment environment against qits-cd too. qits-cd owns environments
   * now — deliberate tiers created over its REST surface, not one per project.
   *
   * <p>It also re-asserts the project's announced configuration (qits-386): the wrapper's {@code
   * project.yml} is read again and {@code ProjectChanged} restates {@code supportsEnvironments} and
   * {@code frontDeskLifecycle} as stored, so an edge that lost the frame of a move is put right. Best
   * effort, and the answer has no field for it — the response shape is unchanged.
   */
  public static record ReconcileProjectRequest() {
    /**
     * @param domain what re-asserting the dns record came to — {@code NOT_CONFIGURED} when the
     *     project stores none, which is not a failure
     * @param domainDetail why, when the outcome does not say it: the name no zone contained, the
     *     receiver's refusal, or that no registrar is wired at all. Null when there is nothing to
     *     add.
     */
    public record Response(ProjectReconciliation.DomainOutcome domain, String domainDetail) {}
  }

  /**
   * Deliberately <b>not</b> {@code @Operation(hidden = true)}: this is the one operation in this
   * controller a person invokes on purpose — the qits-ci {@code cancelRun} precedent — so it
   * belongs in the document a client is generated from.
   */
  @POST
  @Path("/{projectId}/reconcile")
  @jakarta.annotation.security.RolesAllowed({"qits:admin", "qits:admin-agent", "qits:desk-admin", "qits:desk"})
  @Operation(
      summary = "Re-assert a project's domain through the dns registrar",
      description =
          "Project creation registers the dns record fire-and-forget, so a receiver that was down"
              + " when a project was created leaves the record missing with nothing to carry it"
              + " forward. This re-asserts it synchronously and reports the outcome; the receiver is"
              + " idempotent, so it is safe to repeat, and it is also how a project created before"
              + " the hook existed gets its record. No registrar is wired at present, so the outcome"
              + " is FAILED saying so and dns records are configured by hand at the external"
              + " provider. It also re-asserts the project's announced configuration: the wrapper's"
              + " project.yml is read again and ProjectChanged restates supportsEnvironments and"
              + " frontDeskLifecycle as stored, best effort and absent from the answer.")
  @APIResponse(
      responseCode = "200",
      description =
          "The reconcile ran. A failed re-assertion is still a 200 — the outcome is the result.")
  @APIResponse(responseCode = "403", description = "The delivery desk naming another project")
  @APIResponse(responseCode = "404", description = "No such project")
  public ReconcileProjectRequest.Response reconcile(@PathParam("projectId") String projectId) {
    requireDeskProject(projectId);
    var reconciliation = projectReconcileService.reconcile(projectId);
    return new ReconcileProjectRequest.Response(
        reconciliation.domain().outcome(), reconciliation.domain().detail());
  }

  public static record DeleteProjectRequest() {
    public record Response(boolean success) {}
  }

  @DELETE
  @Path("/{id}")
  @jakarta.annotation.security.RolesAllowed({"qits:admin", "qits:admin-agent"})
  public DeleteProjectRequest.Response delete(@PathParam("id") String id) {
    projectService.delete(id);
    return new DeleteProjectRequest.Response(true);
  }

  // --- Repository associations ---

  public static record ListProjectRepositoriesRequest() {
    /**
     * @param wrapper the project's manifest as the wrapper's {@code .gitmodules} declares it, or
     *     null for a project with no wrapper repository (only projects predating wrappers). An
     *     entry with no {@code repositoryId}, or a repository named by no entry, is exactly the
     *     drift the reconcile action resolves.
     */
    public record Response(List<Entry> entries, WrapperReconcileService.WrapperView wrapper) {
      /**
       * The entries are sorted by repository name.
       *
       * @param declared whether the wrapper's {@code .gitmodules} names this repository — false is
       *     a row that is not part of the project any more, which the reconcile reports {@code
       *     UNDECLARED} and never deletes on its own. True for everything membership does not apply
       *     to: the wrapper itself, an archetype a repository is not a component of its project
       *     with ({@code FORK}, {@code SERVICE_TEMPLATE}), a project with no wrapper, and a
       *     manifest that is unreadable or declares nothing. A row with <b>no</b> archetype is
       *     judged like any other member, exactly as the write guard judges it — an honest {@code
       *     declared: false} is what a row nobody has stated the kind of should read as.
       */
      public record Entry(
          RepositoryDto repository,
          @Schema(description = "The wrapper's .gitmodules names this repository") boolean declared) {}
    }
  }

  /**
   * The project's components — <b>two callers, two roles</b>. qits-workspaces reads the wrapper's
   * submodule closure with its machine identity to create an aggregate branch, and the projects
   * overview reads the same list through a browser session. A method-level {@code @RolesAllowed}
   * <b>replaces</b> the class-level {@code qits:admin} rather than adding to it, so both roles are
   * spelled here; dropping either one refuses a caller that exists today.
   */
  @GET
  @Path("/{projectId}/repositories")
  @jakarta.annotation.security.RolesAllowed({"qits:admin", "qits:admin-agent", "qits:desk-admin", "qits:system", "qits:agent"})
  @Operation(operationId = "listProjectRepositories")
  public ListProjectRepositoriesRequest.Response listRepositories(
      @PathParam("projectId") String projectId) {
    var repos = projectService.getRepositories(projectId);
    var wrapper = wrapperReconcileService.view(projectId);
    // The one reading of membership both listings take (WrapperReconcileService.declares), off the
    // view already computed for the response. A second spelling of the rule here is how the page,
    // the catalogue and the write guard would drift.
    var entries =
        repos.stream()
            .map(
                r ->
                    new ListProjectRepositoriesRequest.Response.Entry(
                        repositoryMapper.toDto(r),
                        WrapperReconcileService.declares(wrapper, r.id, r.archetype)))
            // By name: the rows come back in no guaranteed order, and a reader (the CLI's
            // pact, a person scanning the list) should see the same one on every call.
            .sorted(
                Comparator.comparing(
                    (ListProjectRepositoriesRequest.Response.Entry e) -> e.repository().name(),
                    Comparator.nullsLast(Comparator.naturalOrder())))
            .toList();
    return new ListProjectRepositoriesRequest.Response(entries, wrapper);
  }

  /**
   * The name-to-id resolution's request shape — see the route below. (A create-request javadoc used
   * to sit here, describing fields this record does not have; it has moved onto {@link
   * CreateProjectRepositoryRequest}, which is the record it was always about.)
   */
  public static record ResolveRepositoryNameRequest() {
    /**
     * @param repositoryId the repository the name addresses — the opaque storage key this service
     *     and qits-githost share, which is what the caller needs to reach the bare and is never a
     *     name.
     */
    public record Response(String repositoryId) {}
  }

  /**
   * Resolves a project-scoped repository name to its id — the read behind qits-githost's
   * name-addressed git scheme {@code /git/<project>/<repoName>}, which it reaches
   * through its optional {@code githost.RepositoryNameResolver} port.
   *
   * <p><b>The project segment is an id or a slug.</b> The git host passes the segment through
   * verbatim, so this route is where the public spelling is decided — and the public spelling is the
   * slug: {@code /git/qits/qits-ci} is what a person is given to clone. The id keeps working
   * unchanged and is matched first, so nothing machine-addressed had to move. See {@code
   * RepositoryService#findByProjectAndName} for the precedence and why it is that way round.
   *
   * <p><b>This route alone widened.</b> {@code GET /{projectId}/repositories} and {@code POST
   * /{projectId}/repositories/adopt} stay id-only: neither is on the clone chain, both are called by
   * a machine that already holds the project id (qits-workspaces, the projects SPA, the bootstrap),
   * and a second spelling on a contract nobody spells by hand buys nothing.
   *
   * <p>This machine-facing lookup requires {@code qits:system}; network reachability alone does not
   * authorize it. The git host generates its client from {@code docs/openapi.yml}, so the one route
   * it calls belongs in that document — and this is now the ONLY such route, since
   * the post-receive intake that set the precedent is gone: the git host announces a push as a
   * durable domain event instead, consumed by {@code bus/ScmBackupTriggerListener}.
   *
   * <p>404 for an unknown project and for an unknown name alike, in the same words: a caller
   * resolving a name has nothing to do with the difference, and spelling it out would say which
   * project ids exist.
   */
  @GET
  @Path("/{projectId}/repositories/by-name/{repoName}")
  @jakarta.annotation.security.RolesAllowed({"qits:system", "qits:agent"})
  @Operation(
      operationId = "resolveRepositoryName",
      summary = "Resolve a project-scoped repository name to its id",
      description =
          "The name is the segment a committed relative submodule url (../<name>.git) resolves to,"
              + " with any .git suffix stripped. Resolution is exactly what wrapper membership"
              + " honours: the (project, name) alias, and nothing else. The projectId segment is"
              + " the project's id OR its slug — the slug is the public spelling of a clone url"
              + " (/git/qits/qits-ci) and the id is matched first, so both always resolve. The id"
              + " answered is the opaque storage key this service and qits-githost share, not a"
              + " name.")
  @APIResponse(
      responseCode = "200",
      description = "The name resolves",
      content =
          @Content(schema = @Schema(implementation = ResolveRepositoryNameRequest.Response.class)))
  @APIResponse(responseCode = "404", description = "No such project, or no repository by that name")
  public ResolveRepositoryNameRequest.Response resolveRepositoryName(
      @PathParam("projectId") String projectId, @PathParam("repoName") String repoName) {
    // A relative submodule url arrives as "<name>.git"; the alias table stores the bare name.
    // basename() is the normalization that table already registers names through, so using it here
    // is what keeps the two sides spelling one name the same way.
    String name = RepositoryNameRepository.basename(repoName);
    return repositoryService
        .findByProjectAndName(projectId, name)
        .map(repo -> new ResolveRepositoryNameRequest.Response(repo.id))
        .orElseThrow(
            () ->
                new NotFoundException(
                    "No repository named '" + name + "' in project " + projectId));
  }

  /**
   * Adds a component to the project — and to its wrapper repository, which is the same statement
   * made twice.
   *
   * @param url an existing repository to attach, mirrored in and published to the platform's git
   *     host. Exactly one of this and {@code name}.
   * @param name a blank repository to create on the platform's git host, seeded with the repository
   *     template. It becomes the component's addressable name, so it is what {@code ../<name>.git}
   *     resolves to.
   * @param archetype which kind of component this is — <b>optional</b>. Stating one is obeyed
   *     unchanged, which is what the SPA's create form does. Absent, the repository is created with
   *     a null archetype: the name decides nothing (owner ruling 2026-11-03), and the repository
   *     states its kind in its own committed {@code .config/qits/repository.yml} ({@code
   *     repository.archetype}), which the wrapper reconcile applies.
   * @param component the technical component to mount the entry under, or null to let the wrapper's
   *     own layout decide. Stating one places at {@code components/<component>/<name>}; a wrapper
   *     that has already flipped places there with or without it.
   */
  public static record CreateProjectRepositoryRequest(
      String url,
      String name,
      eu.wohlben.qits.projects.entity.RepositoryArchetype archetype,
      String component) {
    /**
     * @param wrapperPath where the wrapper now mounts it, e.g. {@code services/checkout} or {@code
     *     components/checkout/checkout}
     */
    public record Response(RepositoryDto repository, String projectId, String wrapperPath) {}
  }

  /**
   * Adds a component to the project — see {@link CreateProjectRepositoryRequest} for what the body
   * says and where the kind comes from.
   *
   * <p><b>{@code qits:admin} and {@code qits:agent}, spelled in full.</b> A method-level {@code
   * @RolesAllowed} REPLACES the class-level {@code qits:admin} rather than adding to it, so naming
   * only the agent here would lock every browser out of the one route a person creates a component
   * through — the defect class this repository has shipped twice and now pins by test.
   *
   * <p>The agent is here because an epic that adds a repository to a project is work an agent does,
   * and the alternative is a person relaying a create the agent already knows every argument to.
   * What it can do is bounded by what the route itself is: a blank repository on the platform's own
   * git host, or an attach of a url, plus the wrapper entry that makes it a member — no existing row
   * is written and nothing is destroyed. Deleting a repository stays {@code qits:admin} alone,
   * which is the line: an agent may add to a project and may not take anything out of it.
   *
   * <p><b>{@code qits:system} is deliberately NOT here.</b> The machine door onto this surface is
   * {@code POST …/repositories/adopt}, which the bootstrap presses because it alone holds the git
   * host's storage id; no caller on the estate reaches this route with a machine bearer, and adding
   * a role for a caller that does not exist widens a door for nothing.
   */
  @POST
  @Path("/{projectId}/repositories")
  @jakarta.annotation.security.RolesAllowed({"qits:admin", "qits:admin-agent", "qits:desk-admin", "qits:agent"})
  @Operation(operationId = "createProjectRepository")
  @APIResponse(responseCode = "200", description = "The repository exists and the wrapper names it")
  @APIResponse(
      responseCode = "400",
      description =
          "Neither or both of url/name, an archetype that is not a component of a project"
              + " (PROJECT, SERVICE_TEMPLATE, FORK, AGENT_CONFIG), a name already taken in the"
              + " project, or a wrapper commit the git host refused")
  public CreateProjectRepositoryRequest.Response createRepository(
      @PathParam("projectId") String projectId, @Valid CreateProjectRepositoryRequest request) {
    requireDeskProject(projectId);
    var created =
        projectService.createRepository(
            projectId,
            request.url(),
            request.name(),
            request.archetype(),
            request.component());
    return new CreateProjectRepositoryRequest.Response(
        repositoryMapper.toDto(created.repository()), projectId, created.wrapperPath());
  }

  /**
   * Makes sure the project has its {@code qits-agent-config} — the repository its Claude Code agents'
   * memories, skills and enabled plugins live in (qits-1382) — and answers it.
   *
   * <p><b>201 when this call created it, 200 when it was already there</b>, with the same {@code
   * RepositoryDto} either way, so a caller that only needs the id presses it unconditionally. No
   * body: the name ({@code qits-agent-config}) and the kind ({@code AGENT_CONFIG}) are not the
   * caller's to choose — and so any content type is accepted, a missing one included, rather than
   * the class's JSON: a bodiless press that forgot the header is not a reason for a 415.
   *
   * <p>A door of its own rather than an archetype on {@code POST …/repositories}, which refuses
   * {@code AGENT_CONFIG} like every kind that is not a component of its project: what that door
   * does after creating — the wrapper entry, the main workspace, the derived backup twin — is
   * exactly what this repository must not get. It is platform state, not software.
   *
   * <p>Roles are the create door's, spelled in full for the same reason: a method-level {@code
   * @RolesAllowed} replaces the class-level one. The agent is here because the workspace daemon that
   * writes the agents' branches asks on their behalf, and all it can do is create the one repository
   * a project is meant to have, or read it back.
   *
   * <p>Every caller but {@code qits:admin} and {@code qits:admin-agent} is bound to its token's
   * {@code project} ({@link #requireCallerProject}, qits-3436): an agent, the desk and the desk's
   * coordinator rights may press it for their own project only.
   */
  @POST
  @Path("/{projectId}/agent-config-repository")
  @Consumes(MediaType.WILDCARD)
  @jakarta.annotation.security.RolesAllowed({"qits:admin", "qits:admin-agent", "qits:desk-admin", "qits:agent"})
  @Operation(
      operationId = "ensureAgentConfigRepository",
      summary = "Create the project's qits-agent-config, or answer the one it has",
      description =
          "The repository a project's agents inherit memories, skills and enabled plugins from."
              + " Seeded from the agent configuration template as one commit on main; never added to"
              + " the wrapper, never given a backup twin. Idempotent on the name.")
  @APIResponse(
      responseCode = "201",
      description = "Created, seeded and served by the git host",
      content =
          @Content(
              mediaType = MediaType.APPLICATION_JSON,
              schema = @Schema(implementation = RepositoryDto.class)))
  @APIResponse(
      responseCode = "200",
      description = "The project already had it; answered as it stands",
      content =
          @Content(
              mediaType = MediaType.APPLICATION_JSON,
              schema = @Schema(implementation = RepositoryDto.class)))
  @APIResponse(responseCode = "404", description = "No such project")
  public jakarta.ws.rs.core.Response ensureAgentConfigRepository(
      @PathParam("projectId") String projectId) {
    requireCallerProject(projectId);
    var ensured = projectService.ensureAgentConfigRepository(projectId);
    return jakarta.ws.rs.core.Response.status(
            ensured.created()
                ? jakarta.ws.rs.core.Response.Status.CREATED
                : jakarta.ws.rs.core.Response.Status.OK)
        .entity(repositoryMapper.toDto(ensured.repository()))
        .build();
  }

  /**
   * @param repositoryId the git host's storage id — what {@code /git/<repoId>} addresses, and what
   *     the caller that created the bare already holds
   * @param name the public coordinate, the {@code <repoName>} half of {@code
   *     /git/<projectId>/<repoName>}
   * @param url the forge this repository is backed up to, or null for none
   * @param archetype the kind, when the caller states one — <b>optional</b>. Absent, the row is
   *     adopted with a null archetype, never a default: the repository states its kind in its own
   *     committed {@code .config/qits/repository.yml}, which the wrapper reconcile applies (owner
   *     ruling 2026-11-03; the bootstrap no longer sends one)
   */
  public static record AdoptProjectRepositoryRequest(
      @NotBlank String repositoryId,
      @NotBlank String name,
      String url,
      eu.wohlben.qits.projects.entity.RepositoryArchetype archetype) {
    public record Response(RepositoryDto repository, String projectId) {}
  }

  /**
   * Registers a repository the git host already serves as a component of this project — the
   * bootstrap's seam, and the only one that supplies both coordinates outright.
   *
   * <p><b>{@code qits:system} and not {@code qits:admin}</b>, like the by-name resolution above and
   * for the same reason: the caller is the machine that minted the storage id. A method-level
   * {@code @RolesAllowed} REPLACES the class-level one, so a browser session is 403 here — which is
   * right, because a person has no storage id to supply and {@code POST …/repositories} is their
   * route.
   *
   * <p>Idempotent: an id the database already holds answers 200 with the row it found. There is
   * deliberately no wrapper write — an adopted repository is already a submodule of the project's
   * wrapper.
   */
  @POST
  @Path("/{projectId}/repositories/adopt")
  @jakarta.annotation.security.RolesAllowed("qits:system")
  @Operation(operationId = "adoptRepository")
  @APIResponse(
      responseCode = "200",
      description = "The repository is registered under this project, with that name as its alias")
  @APIResponse(
      responseCode = "400",
      description =
          "An id or name outside the adoptable shape, archetype PROJECT (the wrapper's, which this"
              + " route does not own), or an unusable url")
  @APIResponse(
      responseCode = "404",
      description = "No such project, or the git host holds no repository under that storage id")
  public AdoptProjectRepositoryRequest.Response adoptRepository(
      @PathParam("projectId") String projectId, @Valid AdoptProjectRepositoryRequest request) {
    var adopted =
        projectService.adoptRepository(
            projectId, request.repositoryId(), request.name(), request.url(), request.archetype());
    return new AdoptProjectRepositoryRequest.Response(
        repositoryMapper.toDto(adopted), projectId);
  }

  public static record BackupSyncProjectRequest() {
    /**
     * @param scheduled how many repositories were queued — every row of the project that has a forge
     *     twin. A row without one is not counted, because nothing was scheduled for it.
     */
    public record Response(String projectId, int scheduled) {}
  }

  /**
   * Back every repository of this project up to its forge twin now — the project-wide form of the
   * per-repository button, for the case a sign-in has just fixed the credentials all of them were
   * failing on.
   *
   * <p>202: the runs are queued and debounced per repository, so pressing it twice schedules the
   * same work once. Each outcome lands on its own repository's {@code lastBackup}; there is no
   * aggregate verdict to wait for, and inventing one would mean holding the request open across
   * every forge this project pushes to.
   */
  @POST
  @Path("/{projectId}/repositories/backup-sync")
  @ResponseStatus(202)
  @Operation(
      summary = "Back up every repository of this project to its forge twin",
      description =
          "Schedules a backup per repository that has a twin, debounced per repository. Outcomes"
              + " land on each repository's lastBackup rather than in this response.")
  @APIResponse(
      responseCode = "202",
      description = "Queued; the body says how many",
      content =
          @Content(schema = @Schema(implementation = BackupSyncProjectRequest.Response.class)))
  @APIResponse(responseCode = "404", description = "No such project")
  @jakarta.annotation.security.RolesAllowed({"qits:admin", "qits:admin-agent"})
  public BackupSyncProjectRequest.Response backupSyncProject(
      @PathParam("projectId") String projectId) {
    projectService.get(projectId); // 404 for an unknown project, like every other project route
    List<String> repoIds = repositoryService.repositoryIdsWithBackupTwin(projectId);
    repoIds.forEach(backupPushService::onPush);
    return new BackupSyncProjectRequest.Response(projectId, repoIds.size());
  }

  public static record ReconcileProjectRepositoriesRequest() {
    /**
     * @param entries one line per wrapper entry, plus one {@code UNDECLARED} line per row the
     *     wrapper no longer names
     */
    public record Response(
        String projectId,
        String wrapperRepositoryId,
        String branch,
        List<WrapperReconcileService.EntryOutcome> entries) {}
  }

  /**
   * Distinct from {@code POST /{projectId}/reconcile}, which re-asserts the project's dns record.
   * This one reconciles the project's <em>repositories</em> against its wrapper.
   */
  @POST
  @Path("/{projectId}/repositories/reconcile")
  @jakarta.annotation.security.RolesAllowed({"qits:admin", "qits:admin-agent", "qits:desk-admin", "qits:desk"})
  @Operation(
      summary = "Bring a project's repositories in line with its wrapper's .gitmodules",
      description =
          "The wrapper repository is the project's configuration: every submodule entry gets a"
              + " repository (adopted when the git host already serves it, cloned from the entry's"
              + " backend otherwise), an entry's path (components/<component>/<name>) says which"
              + " component it belongs to while its name says what kind of thing it is, and a"
              + " repository no entry names is reported UNDECLARED and left alone. This never"
              + " deletes: a deleted repository loses its history on the git host, so the answer"
              + " names the strays and a person decides. Idempotent, and the way a project imported"
              + " from a wrapper url is materialized.")
  @APIResponse(
      responseCode = "200",
      description =
          "The reconcile ran. A per-entry failure is still a 200 — the outcomes are the result.")
  @APIResponse(responseCode = "400", description = "The project has no wrapper repository")
  @APIResponse(responseCode = "403", description = "The delivery desk naming another project")
  @APIResponse(responseCode = "404", description = "No such project")
  public ReconcileProjectRepositoriesRequest.Response reconcileRepositories(
      @PathParam("projectId") String projectId) {
    requireDeskProject(projectId);
    var reconciliation = wrapperReconcileService.reconcile(projectId);
    return new ReconcileProjectRepositoriesRequest.Response(
        reconciliation.projectId(),
        reconciliation.wrapperRepositoryId(),
        reconciliation.branch(),
        reconciliation.entries());
  }

  // SEAM (migration-plan.md §6, project <-> featureflow). The two feature-flow sub-resources
  // (GET/POST /projects/{projectId}/feature-flow-configurations) are cut, NOT ported. Unlike the
  // workspaces edges there is no other side to declare a port against: domain.featureflow is
  // monolith-only and deferred (§9 item 6), coupled to project in both directions, with no target
  // repository at all. An application that wants those two routes back must reinstate them
  // alongside whatever eventually owns featureflow.
}
