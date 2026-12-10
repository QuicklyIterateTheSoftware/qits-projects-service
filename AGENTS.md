# qits-projects-service — working notes

Read `README.md` first: it defines the boundary and lists the ports. This file is the working
conventions on top of it.

## The two rules that shape everything

**A clone of this repo alone builds and tests green** — no monorepo, no docker, no prior
`mvn install` elsewhere, no credentials. `./mvnw verify` is the gate. Anything that would break that
is not a tradeoff to weigh; it is the thing this repo exists to avoid.

That is why the poms duplicate versions instead of inheriting them, why the git fixtures are built
at test time instead of checked out as submodules, and why every reach into another context is an
optional port rather than a dependency.

**`service/` compiles to a GraalVM native image**, the same rule qits-workspace-daemon and
qits-gateway carry, and it extends the clone-alone rule rather than qualifying it: `.sdkmanrc` names
`25.0.2-graalce`, so `sdk env` gives you a `native-image` and `./mvnw package -Dnative` produces
`service/target/qits-projects` with no container involved.

Two consequences worth stating before you reach for a dependency:

- **A missing GraalVM does not fail the build.** Quarkus logs `Cannot find the native-image …
  Attempting to fall back to container build` and shells docker with a 1.8 GB Mandrel image. Green
  either way, so the fallback is easy to be in without noticing — recognise it by the image pull.
- **Every dependency is a decision about what the builder has to be told.** Reflection, dynamic
  proxies, `ServiceLoader`, resource loading by computed name and JNI/JNA all need registering, and
  the failure lands at *runtime* in the binary while the JVM suite stays green. Prefer what is
  already in the image — `ProcessBuilder` over a process library, `java.lang.foreign` over JNA.

That second point is not hypothetical here: it is why the sign-in terminal no longer uses pty4j.
pty4j is JNA plus per-platform `.so`s unpacked from its own jar at runtime, none of which the image
builder can see; `ForeignPty` is six libc calls through `java.lang.foreign`, with git put on the
slave device by `setsid --ctty` — so `setsid` (util-linux) is now a host requirement alongside git.

**FFM is not free of registration either, whatever you may have read.** GraalVM 25 registers zero
downcall stubs on its own — hoisting the `FunctionDescriptor`s into `static final` constants does
not help, and neither does building them inline; both were measured and both report `0 downcalls …
registered for foreign access`. The build then *fails*, parsing `ForeignPty.open` with `unexpected
input could not be handled: linkToNative`. What makes it work is two things that must both be
there and that nothing else substitutes for:

- `domain/src/main/resources/META-INF/native-image/eu.wohlben.qits/qits-projects-domain/reachability-metadata.json`
  — one entry per **distinct** descriptor, in canonical layout names, `firstVariadicArg` included
  for `ioctl`. Change a signature in `ForeignPty` and this file changes with it.
- `quarkus.native.additional-build-args=--enable-native-access=ALL-UNNAMED` in the service's
  `application.properties`, which permits the restricted calls. Without it the binary still works
  but warns on every sign-in, and the warning says it will become a refusal.

## Package and module conventions

`eu.wohlben.qits.projects.*` across `domain/` and `service/`, with disjoint sub-packages so there is
no split package, plus `eu.wohlben.qits.entities.*` in `entities/`:

- New ids are UUIDv7: mint them with `eu.wohlben.qits.id.Ids.newId()`; a SQL backfill that mints
  ids uses `uuidv7()`. `UUID.randomUUID()` only for secrets, nonces or kept prefixes, under
  `@RandomUuid` (qits-2910).
- `domain/` — `entity`, `persistence`, `dto`, `mapper`, `control`, `error`, `validation`.
  Framework-free in the sense that matters: no JAX-RS, no websockets. Entities are Panache
  active-record with public fields; mappers are MapStruct `@Mapper(componentModel = "jakarta")`.
- `service/` — `api` (JAX-RS + the remote-login websocket), `startup`, `wiring` (the git host's lifecycle client — `HttpGitHostRepositories`, a
  `java.net.http.HttpClient` as an instance field — and `GitHostNameReconcile`, the name index's
  scheduled re-push). There is **no `notify` package any more**: its
  one class implemented `ProjectDomainRegistrar` against qits-platform-dns, that service is gone from
  the platform, and the port is an unimplemented hook now — so this repo implements no creation port
  at all. Bring the package name back (qits-ci-service's `ci.notify` idiom) if a fire-and-forget notifier
  ever returns; `wiring` is deliberately not it, because a repository create is waited on and can
  fail the caller's request.
- `service/…/containershost/` — the orchestrator client: the producer that gives the jar its bean
  and its bearer, and the native-image registration. It is an *adapter* like `wiring` and `bus`
  are — what lives here is only what a deployable owes a plain jar. See "The container
  orchestrator". (Both container runtimes are gone: `ContainersAgentRuntime` with the direct agent
  path in qits-767, `ContainersRefinementRuntime` with the refinement containers in qits-1316.)
- `service/…/idphost/` — qits-idp's commission and token APIs, the same adapter shape one directory
  over: `IdpTokens`, `IdpRefinementTokens` behind `refinementhost/RefinementTokens`, and
  `IdpClients` for the legacy one-shots' client and token give-backs, `IdpFrontDeskTokens` behind
  `deskhost/FrontDeskTokens`, and the shared spellings (`IdpCommissionWire`) and failure
  (`IdpCommissionException`) they all use.
- `service/…/workspacehost/` — qits-workspaces, and `@DefaultBean` HTTP clients again. A package of
  its own rather than classes in `releasehost/` because **neither is a release verb** —
  qits-workspaces' release door left on 2026-09-03 and stays gone; what travels here are
  workspace-lifecycle facts and asks. **Three seams, one per class, and the split is the failure
  contract rather than the address:**
  - `control/ReleasedBranchWorkspaces` → `HttpReleasedBranchWorkspaces`: the POST a release makes,
    after it has already landed, to say that a branch it deleted is gone. The far side marks every
    agent that owns the branch OBSOLETE and answers `{resolved, agentIds}` (qits-1152).
    Fire-and-forget, **never throws**.

  **Since qits-1152 an agent is keyed by its work item.** A workspace is only a slot that hosts
  agents; each agent works on one ticket or epic, in its own worktree, on the wrapper branch
  `<prefix>/<qualified id>` (`ticket/qits-1002`), and names its submodule branches
  `<wrapper branch>-<its choice>`. Every call below except the release names the work item
  (`workId`, the row id), never a branch to find an agent by. See the superproject's
  `agent-workspace-decoupling-plan.md`.
  - `control/WorkspaceAgentDispatch` → `HttpWorkspaceAgentDispatch`: the POST the one dispatch
    path (`api/EntityDispatch`) makes to `/workspaces/api/agent-dispatches` with
    `{repositoryId, wrapperBranch, workId, entityId, entityTitle, entityStatus, entityBlocked,
    ticketId|epicId, instruction}`, answering `{agent, fresh, agentLaunch, agentIdentity}`. It makes
    (or adopts) the work item's one ACTIVE agent and places it; the far side derives the agent's push
    scope from the wrapper branch. A **request somebody is waiting on**, so it throws
    a `DomainException` — 502 for the exchange, 503 for a hop with no address or no credential.
    <br>Its second verb, `agentsFor`, is the **read back** of the reference that dispatch
    writes — `GET /workspaces/api/agent-dispatches/references?workId=…`, repeating,
    one call per listing, answering `entries[].agent` with the agent's pushed `branches` — and it carries the **opposite** failure contract, deliberately and inside the
    same class, because the split above is about what a failure means rather than about the address:
    this one decorates a read, so a missing address, a missing credential, a non-200, an unreachable
    far side and an unparseable answer are all one WARN and an empty list. Empty is also the honest
    degraded answer — it is exactly what these screens showed before the field existed. The liveness
    rule is the far side's and is stated there once (an ACTIVE agent row, whatever its harness
    is doing); nothing here re-decides it, and `api/DispatchedWorkspaces.referencing(WorkEntity)` is the one
    place what it answers reaches the wire — `GET /work/{qualifiedId}/workspaces`
    (`WorkWorkspacesController`). Until qits-976 it also decorated the per-archetype epic and ticket
    DTOs with a `workspaces` field; those went with their routes, and the merged shape carries none.
    <br>**The path is under `agent-dispatches` because the roles are, and that cost a release to
    learn.** It shipped against `/workspaces/api/workspaces/references` (qits-workspaces
    2026.911.151414) and answered **403** to every call: that far-side class is
    `@RolesAllowed("qits:admin")`, a person's door, and this hop presents a machine bearer carrying
    `qits:system`. The never-throw contract above then did exactly what it promises — one WARN, an
    empty list — so every ticket and every epic read `workspaces: []`, the buttons behaved as before,
    and the only evidence was a log line nobody was reading. **When a port's failure mode is
    indistinguishable from its empty success, a behaviour test on this side proves nothing about the
    far side's door**; the far side pins the roles now, and a live read is worth making before
    calling such a feature done.
    <br>Its third verb, `hasActiveAgent(workId)`, is the same GET for one row with a **third**
    contract (qits-885): never throws, but answers `Optional.empty()` — "not known" — for every
    failure `agentsFor` folds into "none", because its caller (`entitieshost/TicketUnattendedGateTickets`)
    would otherwise drop a MAINTENANCE ticket out from under the agent working on it.

  - `control/WorkspaceAgentTurns` → `HttpWorkspaceAgentTurns`: the POST that says something **to the
    work item's agent** — `POST /workspaces/api/agent-dispatches/delivery` with
    `{workId, text, compactFirst:false}`, answering
    `{agentId, delivered, launched, resumed, detail}` (`resumed`: a yielded agent was restarted with
    its session). It exists because a ticket's phases share one
    workspace and are separated by a context reset rather than by a container, so the end of a phase
    is a moment this service knows something the workspace does not. **Its contract is
    `ReleasedBranchWorkspaces`', not the dispatch's**, and that is the whole reason it is a third
    class: it is told *after* a transition that has already been recorded, so **nobody is waiting on
    it and it must never throw** — absent implementation, no address, no bearer, an unreachable far
    side and an unreadable answer are ONE behaviour, one WARN naming the work item and the reason. It
    **returns** what happened (delivered / launched / resumed / no agent / could not) because the caller
    has a thread to say it on, and **that return is advisory**: nothing retries on it and nothing
    fails on it. A well-formed request is always a 200; `agentId: null` is the ordinary answer
    and means the work item has no ACTIVE agent — **the door never creates one**, which is the
    dispatch door's job one path over. The path sits under `agent-dispatches` for the 403 reason
    above; do not tidy it. Its second caller is `api/CommentTurns` (qits-1448), which tells the
    item's agent about a comment and writes nothing on the thread about the outcome.

  - `control/WorkspaceAgentEntities` → `HttpWorkspaceAgentEntities` (qits-614, widened by
    qits-617): the POST that tells the work item's agent its ticket's or epic's title, status
    and block flag — `POST /workspaces/api/agent-dispatches/entity` with
    `{workId, title, status, blocked, blockSource?}`, answering `{agentId, applied}` — so the
    far side names its sessions `<status square> <id> <title>`, the square pale while blocked. A
    404 or 405 there is retried once on `/blocked` with the same body, for a far side older than
    `/entity`. `WorkspaceAgentTurns`' failure contract (never
    throws, one WARN) with no return value, and a 5s bound per exchange because the caller is a
    person's press. `api/AgentEntitySignals` is its one caller, always sending all three values as
    the row holds them, from three triggers each wired once and each after the write: a flag change
    (`EntityBlocks.apply`), **every** transition (`bus/EntityTransitionAnnouncer`, the single
    `TransitionAnnouncer` implementation — so the bulk `POST /work/transition` is covered, and a move signals exactly once), and a retitle (the
    `entities` port `RetitleAnnouncer`, told by `WorkEntityService.update` only when the title
    changed). It also tells the entity's refinement room through
    `refinementhost/RefinementSessions.entityChanged`, which sends the room's desk daemon its
    sessions list with the new facts (epic qits-770). The dispatch seeds the same three values
    (`entityTitle`, `entityStatus`, `entityBlocked`).

  - `control/WorkspaceAgentLookup` → `HttpWorkspaceAgentLookup` (qits-1448): the GET that says
    which work item an agent works on — `GET /workspaces/api/agents/{agentId}`, read as a `Map` for
    its `workId` (the far side's `AgentController.get` admits `qits:system`). Asked once, before the
    write, when a comment's bearer carries an `agent` claim. Never throws: a 404 is a DEBUG, every
    other failure one WARN naming the agent, both answer empty; 2 s connect, 5 s per exchange, the
    same two address keys.

  That is why the second and third are new classes and not further methods on the first: two verbs
  with opposite failure contracts do not share a class, and the standing rule stays — do not grow a
  verb onto `HttpReleasedBranchWorkspaces` on the grounds that the address is configured again. The
  address itself is `qits.projects.workspaces-url`, shipped **unset** and falling back to
  `qits.projects.release-requests.workspaces-url`, which already ships set and is what every
  environment injects; the dispatch reads the honest name and costs no configuration change to reach
  it, and **the delivery hop reads the same two keys in the same order** rather than renaming either
  or inventing a third address.
- `service/…/maintenancehost/` — qits-maintenance, the same `@DefaultBean` HTTP-client shape once
  more. `control/DownstreamComponents` is one GET,
  `/maintenance/api/repositories/{repoId}/downstream`, asked at fold time so
  `ReleaseRequestChanged` can carry what is built on top of the repository. (The automations and
  `control/DownstreamPins`, the contract-change approval source's two reads, and
  `control/AutomationKinds`, the automation-content source's kinds catalogue, and
  `control/DependencyChanges`, what a release request's bump commits moved (qits-2995, read by
  `control/ReleaseDependencyChanges` for `GET …/release-requests/{id}/dependency-changes`; a failure
  there is that read's `detail`, never a 5xx), live here too.) It is addressed by this
  service's own repository row id, which is qits-maintenance's `catalogId`. Everything about it is
  advisory: unset, unreachable, refused and 404 are one behaviour — a WARN and `Optional.empty()`,
  which becomes an absent event key a consumer reads as "unknown". A 200 with an empty array is a
  different answer (a leaf, `[]` on the wire) and the two must never be collapsed.
- `entities/` — its own package, its own error types, its own datasource, its own physical database
  (`qits_epics`) and its own Flyway lineage. It depends on neither `domain` nor any auth module, and
  it should stay that way — it is the module most likely to be lifted out next, and lifting it out
  now moves a database rather than tables out of somebody else's.

  **It was `epics/` until the unified-entity epic's last task, and the split that rename made is a
  rule.** The module holds one `entity` table discriminated by an archetype, so `epic` names an
  archetype now and nothing larger: the directory, the artifactId (`qits-projects-entities`), the
  package (`eu.wohlben.qits.entities.*`, in `service/` too) and `service/…/projects/entitieshost/`
  all say `entities`. **The datasource, the persistence unit, the Flyway location
  (`classpath:db/epics/migration`), `QITS_RESOURCE_EPICS_*` and the database `qits_epics` are still
  spelled `epics`, deliberately** — they are deployment configuration and applied migration history,
  not code, and the module name and the datasource name having been the same word was a coincidence.
  So `entities/src/main/resources/db/epics/migration/` is the intended result. Likewise unmoved by
  the rename: the REST routes of the time (`/projects/api/epics/…`, since deleted outright by
  qits-976 in favour of the archetype-free `/work` family), every DTO field, the SSE topics
  `epics`/`tickets` (see "The event bus"), and `AgentSurface`'s `project.work`, which is not
  merely shared with qits-projects-daemon but **validated against a closed list** — `AgentSurface`
  in the qits-coding-agents javalib, which both daemons refuse a surface outside of with a 400 — so
  changing it is a coordinated release of this service, its SPA and two daemons rather than a
  rename, and nothing here would notice one (the store has no check constraint and an unknown key
  reads as its shipped default). Epic qits-310 merged the two desks instead of renaming either:
  since qits-403 the one desk launches as `project.work` (`AgentSurfaceDefaults.PROJECT_WORK`,
  `AgentSurface.PROJECT_WORK` from qits-coding-agents 2026.927.4238), V30 inserted its row as a
  copy of `project.epics`, and `project.epics`/`project.tickets` were `RETIRING` for a time — still
  resolving, but launching nothing — until qits-404 deleted both rows and the constants that named
  them, so the two keys now fall through to the neutral default like any other key nobody has heard
  of. `docs/unified-entity-model.md` § "The 'epics' vocabulary rename, as
  shipped" is the full table and the argument.

  **One service and one route implementation for the four archetypes (qits-399).**
  `control/WorkEntityService` is create, read, update, lifecycle, block and delete for every
  archetype, with the archetype as a parameter — it replaced `EpicService`, `TicketService`,
  `FeatureService` and `TaskService`, four near-identical stacks over one table. What differs
  between the kinds is data, in two places: the registry (`Archetypes` — what a kind may and must
  carry, its depth, whether it has a lifecycle; the intake 400s such as `impetus is required` are
  read off its `requiredAtCreate`) and `WorkEntityService.Kind` (the noun a refusal names, the parent
  kind, the kind whose status freezes this one's scope, the dependency's wire name). A write's
  fields are one record, `control/EntityWrite` — a null leaves a property alone, a `clear*` flag
  empties it — and the registry refuses a property the kind has no slot for. The thread lives in
  `control/EntityCommentService`, since a comment is not an archetype — and since qits-551 every
  archetype has one (see "One thread per entity" under "Tickets").
  On the `service` side the wire is archetype-free: the `/work` family below is the only REST
  surface over the entity table, every rule behind it lives in `entities/api/WorkEntityDoors` (and
  `DispatchDoors` for what is dispatch-shaped), and the archetype is a
  field of the body and the answer rather than a segment of the path. The per-archetype routes
  (`/epics`, `/tickets`, `/features`, `/tasks`, `/campaigns`, `/ticket-comments`, the
  `/projects/{projectId}/epics|tickets|campaigns|entities` listings) and the whole `/entities` family
  were thin resources over one implementation, `entities/api/EntityRoutes`, until **qits-976 (phase
  3 of epic qits-965) deleted all of them** — the controllers, `EntityRoutes`, the per-archetype DTOs
  (`EpicDto`, `TicketDto`, `FeatureDto`, `TaskDto`, `TicketCommentDto`), `mapper/WorkEntityMapper`,
  `EntityStatusSchemaFilter`, `EntityRoutesGoldenTest` and its `golden/entity-routes/` fixtures. The
  lifecycle move `EntityRoutes.move` carried — `EntityResolutions` (a resolving move tears the
  refinement room down before the status lands), then the archetype's hint, then `PhaseAdvance`
  after the move is recorded and outside its transaction — is now `WorkEntityDoors.move`, behind
  `POST /work/{qualifiedId}/status`. `RetiredEntityDoorsTest` sweeps every deleted route (the 68 of
  qits-976, the five qits-399 removed, and the 17 campaign and milestone doors qits-1908 removed) and
  asserts each answers 404 against real rows with
  nothing written; a 404 there turning into anything else is a route coming back.

  **`ISSUE` is one thing the delivery desk cannot resolve on its own, for a person (qits-1819, epics
  V37).** A root that stands alone: `Archetypes.standsAlone` keeps it out of every nesting, and `Archetypes.runsNoPhase` keeps it from dispatch, block and phase turns. It has no
  branch, is not ranked and is not backlog (`api/RunningItems` reads epics and tickets). Its statuses
  are its own, `OPEN`, then `RESOLVED` or `OBSOLETE`, in `EntityStateMachine` beside the one lifecycle
  and sharing no word with it. `title` and `description` are required, the description at most
  `Archetypes.ISSUE_DESCRIPTION_LIMIT` (280) characters on every write, a 400. `relatedTo` is one item
  of its project, `entity.related_to`. The rights are in `WorkEntityDoors`: create is `qits:desk` or
  `qits:desk-admin`, bound to the desk's project, or a platform service (`qits:system`, any project;
  qits-2803, qits-deployments filing the issue of a held deploy) — a 403 for everyone else,
  `qits:admin` included; RESOLVED takes a verified person (`PersonCheck`, so asserted headers and
  `qits:admin-agent` are a 403), or the desk or a platform service with a one-line `reason`
  (qits-1870, qits-2803); OBSOLETE takes the desk or a person, with a one-line `reason`. A `reason` on a move lands
  on the thread. `POST /work/transition` refuses an issue either way (409), since a reshape would walk
  round those rules, and no API deletes one. `WorkIssueApiTest` pins all of it.

  **The `/work` family (qits-969, epic qits-965) is the archetype-free surface, addressed by
  qualified id — and, since qits-976 deleted `/entities` and the per-archetype routes it was first
  served beside, it is the whole surface.** `WorkController` (`GET`/`PUT`/`PATCH`/`DELETE
  /work/{qualifiedId}`, `POST /work`, `POST /work/transition`, `…/status`, `…/blocked`),
  `WorkCommentController` (`/work/{qualifiedId}/comments[/{commentId}]`), `WorkArchetypesController`
  (`/work/archetypes…`) and `ProjectWorkController` (`/projects/{project}/work`, id or slug). Every
  `{qualifiedId}` also takes the UUID. Every rule lives in `entities/api/WorkEntityDoors`, which
  names no controller or schema. Every entity id in a body takes a qualified id too (the
  transition's keys, `membership.parent`, `supersededBy`; a need's `item`), and
  the bulk answer is keyed exactly as the request was — this was `WorkEntityDoors.Surface.WORK`
  while the `/entities` controllers shared the doors on the UUID-only fork, and with them gone the
  fork went too. `PUT /work/{qualifiedId}` is the one-entry PUT-shaped transition (absent clears)
  under the transition's roles. Roles mirror the routes each one replaced, and `AgentReadAccessTest`
  and `EntityAgentBoundsTest`, which list only the `/work` controllers now, pin them. A refusal
  names the `/work` door, never a deleted one (a gated move says to go through `POST
  /projects/api/work/{qualifiedId}/status`).

  **qits-970 gave every remaining work-entity capability its `/work` home, beside the old routes,
  removing nothing; qits-976 then deleted the old routes, so the table below is an old→new map, not
  two live surfaces.** One controller per sub-resource path, each its own JAX-RS root (a class at
  `/work/{qualifiedId}` would shadow `WorkController`'s `…/status` under the spec's longest-literal
  rule), each resolving `{qualifiedId}` through `EntityIdResolver.resolve`:

  | deleted route(s) (qits-976) | `/work` route | class |
  | --- | --- | --- |
  | `/epics/{id}/dossier[/{pageId}[/move]]`, `/tickets/{id}/dossier[/{slug}[/move]]` | `GET`/`POST /work/{q}/dossier`, `GET`/`PUT`/`DELETE …/{page}`, `POST …/{page}/move` | `WorkDossierController` |
  | `/epics/{id}/dossier-assets[/{assetId}/content]` | `POST`/`GET /work/{q}/dossier-assets`, `GET …/{assetId}/content` | `WorkDossierAssetController` |
  | `/epics/{id}/features`, `/features/{id}/tasks` | `GET`/`POST /work/{q}/children` | `WorkChildrenController` |
  | `/epics/{id}/audit` | `GET /work/{q}/audit` | `WorkAuditController` |
  | `GET /campaigns/{id}/progress`, `/campaigns/{id}/members…` | gone with campaigns (qits-1908) | — |
  | `/entities/{id}/dispatch` | `GET`/`POST /work/{q}/dispatch` | `projects.api.WorkDispatchController` |
  | `/entities/{id}/refinement` | `GET`/`POST /work/{q}/refinement` | `projects.api.WorkRefinementController` |
  | `DELETE /epics/{id}`, `/tickets/{id}`, `/features/{id}`, `/tasks/{id}` | `DELETE /work/{q}` | `WorkController.delete` |
  | the `workspaces` field `GET /epics/{id}` and `GET /tickets/{id}` decorate (the merged shape has none) | `GET /work/{q}/workspaces` | `projects.api.WorkWorkspacesController` |

  The rules moved into shared beans both families called, and which the `/work` controllers alone
  call now — `DispatchDoors` (the press and `DispatchMode.parse`), `DossierAssetContent` (the
  sandbox headers), and `WorkEntityDoors.delete`/`children`/`createChild`/`audit` — or were already
  one service (`DossierService`, `RefinementService`). `DispatchedWorkspaces` keeps only
  `referencing(WorkEntity)`, the read behind `GET /work/{q}/workspaces`. Every entity id in a body
  takes a qualified id: a child's or a patch's need `item`. Roles mirror the route replaced; the
  delete admits `qits:agent` at the method for a feature's or task's delete and refuses it an epic's
  or a ticket's inside the door, as the per-archetype deletes it replaced did.

  **The dossier's `{page}` is the page's SLUG, with the page id accepted as a fallback.** The slug is
  minted from the title at create and never re-derived, it is unique per owner, and it is what the
  SPA's URLs carry (`?tab=dossier&page=<slug>`) — the human, stable key, as the qualified id is the
  entity's — so one key serves the reader that holds an address and the one that holds a link. The
  id still resolves (slug first, then id, and only a page of *this* owner), the way
  `{qualifiedId}` still takes a UUID, so a caller migrating off the epic half's id addressing is
  not broken. An archetype with no dossier (feature, task, issue) is a 404; only an EPIC's
  dossier inlines figures, so `dossier-assets` is a 404 for any other. The figure's `url` and
  `markdown` keep the stored `/epics/{epicId}/dossier-assets/{assetId}/content` shape: that string
  is in page bodies and is what `DossierAssetService`'s reference count parses, so it is **data, not
  a route** — qits-976 deleted the route and left the string, and the bytes are served by `GET
  /work/{qualifiedId}/dossier-assets/{assetId}/content`, onto which a consumer maps the stored
  reference (see "The one hardened content route" under the dossier). The children answer the merged shape (`{"children":
  [...]}`), the add is `POST /work`'s create of the child kind under the path's parent (201); the
  audit answers a root's whole subtree and a feature's or task's own rows, and a UUID naming a
  deleted root still answers. The members' move and remove answer `{"members": [...]}`.

`control/` is flat. The monorepo split this code across `domain.project.*`, `domain.repository.*`
and `domain.seeding.*` to break cycles that do not exist here.

## Paths

**This service serves no web UI** (qits-3038: the platform's one UI is qits-landing-app), so the
root of its own host (`projects.<env>.<domain>`) answers 404; every surface keeps the segment
`/projects` — see the table in the README. Two things about that are easy to get wrong:

- **`@WebSocket` does not follow `quarkus.rest.path`.** The remote-login socket spells
  `/projects/api/...` out as a literal and has to be kept in step with the key by hand. Anything new
  registered straight onto the Vert.x router is the same.
- **This service serves no MCP server.** qits-1174 deleted the `repository` server and the
  `quarkus-mcp-server` dependencies. Agents reach this service through the central `qits` server
  (see "The agent harness"), which calls the REST doors.

Path parameters naming a repository are `{repoId}` everywhere. Parameter names are visible in the
generated client, so keep them uniform. Note the two reconciles under a project are deliberately
different routes: `POST /{projectId}/reconcile` re-asserts the dns record, and
`POST /{projectId}/repositories/reconcile` reconciles the project's repositories against its
wrapper.

## The event bus

`service/…/bus/` is the whole of the bus's **SEAMS**. The machinery is the published
`qits-eventstream` jar. The git host's four push events are read as JSON by name
(`bus/GitHostEvents`), with no vocabulary jar (qits-3177). The bus's rules live in that library's
own repository and are not restated here.

**This service publishes exactly one event, and it stopped being consume-only for it.**
`RepositoryRenamed` — projectId, repositoryId, oldName, newName, occurredAt — announced by
`bus/RepositoryRenamedAnnouncer` over the `control/RepositoryAnnouncer` port, from
`RepositoryService.rename`. It publishes because a rename is the one thing this service knows that
nothing else can derive: the bare does not move (it is keyed by the row's id), so a consumer holding
a stale `(projectId, repoName)` pair has no way to notice. Four things travel with that and each is
a rule rather than a detail:

- **The event class lives in `service/…/bus/`, not in a published vocabulary module.** Nothing
  consumes it yet, and a jar this platform's Maven registry does not serve is a build that resolves
  from a developer's `~/.m2` and fails in a release pipeline's step container. A consumer decodes it
  with `CanonicalJson.payloadTo` into a local record of its own, which is the platform's standing
  answer. Publishing it as a jar is a decision to make when a second repo needs the type.
- **It is registered in `EventWireReflection`.** The envelope was already there for the day
  something first published; the payload record is what turns that prediction into a line, and its
  absence is qits-ci's measured failure — every publish dying inside `CanonicalJson` with "no
  serializer found", the JVM suite green throughout.
- **The announcement is made AFTER the rename's transaction, never inside it.** That write is
  `DbRetry.inNewTx` and its body re-runs on a retry; an announcement in it would be made twice.
- **The port is optional and the adapter is `@DefaultBean`**, so the suite's
  `RecordingRepositoryAnnouncer` wins the injection and no test reaches the bus.

**The word is SEAMS now, not "the bus", and the narrowing was deliberate (2026-08-10).** The
eventstream jar also carries the platform's causation *persistence vocabulary* — `CausedRow`,
`CausationStamp`, `@Uncaused`, three jakarta-persistence-shaped types with no publish, no subscribe
and no wire in them — and six entities implement it, so the jar sits in `domain`'s and `entities`' poms
now. That is not a crack in `entities`' "depends on `domain` and on `auth/*` not at all": a lift-out of
that module takes three annotations along in one jar and no CDI graph. What the rule still forbids
is control flow — no listener, no publisher, no `EventFrame`, no `QitsEventBus` outside
`service/…/bus/`. What the dependency costs is honest and paid in the suites: the jar's persistence
unit boots in both modules' tests too, so each `testdb/*EmbeddedPgConfigSource` feeds it a database
of its own, the test properties keep the bus dark, and — the surprise — both modules now open an
HTTP server they never wanted, because vertx-http rides in with the jar. That is what
`quarkus.http.test-port=0` is doing in two more properties files; without it the suites die on
`Port already bound: 8081`, which is the platform's own npm registry and not a code failure.

**`CausationStamp` is an entity LISTENER, and two persistence units resolving one listener race.**
That third unit is what makes it bite here. `JPAConfig.startAll()` gives **every** persistence unit
its own bare thread and joins only afterwards, and every unit's registry resolves the same
`@Singleton` `QuarkusArcBeanContainer` — whose Hibernate superclass `AbstractCdiBeanContainer` keeps
its `beanCache` in a plain `HashMap` and its `registeredBeans` in a plain `ArrayList`, with nothing
synchronized anywhere in the class. `@EntityListeners` is resolved through that container (a
`ListenerCallback` calls `registry.getBean`), and entities in **both** `projects` and `epics` carry
`@EntityListeners(CausationStamp.class)` — so two threads hit `registeredBeans.add` on a still-empty
list and one writes index 1 of a length-0 array. The gate then fails at boot with `Failed to start
quarkus` / `Unable to build Hibernate SessionFactory` / `ArrayIndexOutOfBoundsException: Index 1 out
of bounds for length 0` at `AbstractCdiBeanContainer.createBean` — **measured at 2 runs in 7**, on
either unit, in a different test class each time. Adding an entity to either unit widens it; commit
2c6b3c0 (two more `epics` entities) is what made it loud. **A wandering boot failure in an unrelated
`@TestProfile` is this, not a flaky test — do not re-run past it and do not chase the test it
names.**

`startup/HibernateBeanContainerWarmup` is the fix and its javadoc carries the full reasoning. It
resolves every type this application reaches that container for — a **list**,
`RESOLVED_THROUGH_THE_CONTAINER`, holding `CausationStamp` and nothing else today — once, under its
own lock, on each unit's startup thread before that thread builds its `SessionFactory`, after which
every later lookup is a cache hit and `registeredBeans.add` never runs a second time. It is named
for the container and not for the stamp because **the hazard is the container's**: the stamp is
merely its only occupant. Six things about it are rules:

- **There is no configuration for this.** `QuarkusManagedBeanRegistryInitiator` never reads its
  settings map, so no property gives a unit its own bean container or serialises the threads; and no
  ordinary lifecycle hook is early enough, because the step that calls `startAll()` *produces*
  `ServiceStartBuildItem` and `StartupEvent` is fired only after all of those. The seam used is the
  eager `@PersistenceUnitExtension` `StatementInspector` lookup in
  `FastBootEntityManagerFactoryBuilder.populate()`, which is the one application-reachable point on
  the unit's own thread ahead of the SessionFactory. The `StatementInspector` is a carrier; it
  inspects nothing.
- **One bean per unit — a repeated `@PersistenceUnitExtension` resolves for NONE of them.** The
  annotation is `@Repeatable` and stacking three on one class is accepted, removes nothing and runs
  nothing. It was measured here, and the suite was **green** while the warm-up never executed once.
- **So the test asserts the warm-up RAN, not that it is declared.** `HibernateBeanContainerWarmupTest`
  compares the units that actually reached it against the `quarkus.hibernate-orm.*.datasource` keys,
  so a new persistence unit fails the build until it is warmed.
- **The entity listener is not the only way into that container, and the second test is what keeps
  the list complete.** An `AttributeConverter`, a `UserType`, a `CompositeUserType`, an
  `EmbeddableInstantiator`, a custom `org.hibernate.Interceptor` or a custom `Generator` is resolved
  through the identical `registeredBeans.add`, and adding one in a commit about something else would
  silently reopen the race — the audit that said "`CausationStamp` is the only such type here" was a
  hand audit, true when it was made and ageing from that moment.
  `HibernateBeanContainerCoverageTest` makes it standing: it reads every one of those shapes out of
  the bytecode of `domain`, `entities` and the eventstream jar, reads the classes every
  `@EntityListeners` names, and requires the discovered set to **equal**
  `RESOLVED_THROUGH_THE_CONTAINER`. Proven by construction — a stub `@Converter` added to `domain`
  fails it naming the class. It also asserts each shape name still **resolves**, because a
  type matched by string that no longer exists is a guard that reads enabled and does nothing
  (qits-arch-rules' own lesson). `StatementInspector` is deliberately not among them: Quarkus
  resolves it through Arc and not through Hibernate's container, which is the whole reason the
  warm-up can ride on it without racing itself.
- **A mapped superclass is NOT the better fix, and the estate change is declined** (re-verified
  2026-09-20; the previous note here said the opposite). Declaring the callback on a
  `@MappedSuperclass` compiles to an `EntityCallback` that never touches the container, and the
  shared rule `CausationRowRules.everyCausedRowAttachesTheStamp` really does refuse it — it reads
  `@EntityListeners` off the class itself and the annotation is not `@Inherited`, so the rule would
  have to be widened in qits-arch-rules and released first. All of that is true and none of it is
  the reason. The reasons are:
  - **It would not remove the seam.** The defect is one unsynchronised container shared by
    concurrent startup threads, not the annotation; every shape in the bullet above reaches it and
    none has a mapped-superclass spelling. The move deletes today's only occupant of a seam that has
    to stay, be warmed and be guarded anyway.
  - **This is the only exposed repository on the estate.** The race needs two persistence units
    resolving at once. Measured across `/workspace/components`: 31 `CausedRow` entities in 5
    repositories, and qits-projects is the only one with more than one application persistence unit
    — qits-ci, qits-containers, qits-deployments and qits-workspaces declare exactly one each, and
    the eventstream jar's unit resolves nothing. Nine entities would move to fix a race four
    repositories cannot have.
  - **It is not additive the way it would need to be.** All 31 are `extends PanacheEntityBase
    implements CausedRow` and there is no `@MappedSuperclass` anywhere on the estate, so a
    jar-shipped one must itself extend `PanacheEntityBase` — spending every consumer entity's single
    inheritance on qits-eventstream for ever, and putting another jar's `@MappedSuperclass` into
    units that claim packages explicitly, which is unverified and costs a release of a jar 10
    repositories consume to find out.
  - **The train is real:** arch-rules released (14 consumers) → eventstream released (10) → 31
    entities in 5 repositories → 6 `ArchRulesTest` gates that fail loudly on any out-of-order step.

  So the listener annotation is unchanged on all 31 estate entities (22 here) and stays that way,
  the shared rule stays exactly as it is, and **nothing in this repository is waiting on another
  one.** The full argument is in `HibernateBeanContainerWarmup`'s javadoc under "This is the
  permanent answer, not a workaround for one" — do not re-open it without new evidence, and the
  evidence that would change it is a second application persistence unit appearing elsewhere.

- **`ScmBackupTriggerListener` is a `QitsDurableEventListener`, and durable is the point.** It
  replaced `api/GitHostEventController`, a fire-and-forget `POST /projects/api/events/post-receive`
  the git host made from inside somebody's `git push` — so a push landing while this process was
  restarting cost a backup with nothing to say so. Now the claim and the schedule commit together
  and a disconnect window is caught up from the log.
- **All four events map to one call.** `SCMPublishCommit`, `SCMPublishTag`, `SCMDeleteBranch` and
  `SCMDeleteTag` each say "the refs in this repository are not what the twin holds", whichever door
  moved them — a push, or one of the git host's own write doors the release flow uses. Tags and
  deletions **never used to trigger a backup at all** — the old hook fanned out branch updates only
  — so that is a fix rather than a translation.
- **`consumerId()` is `projects-backup-push` and it is STORAGE.** It names every `consumed_event`
  row and the watermark. Change it and you mint a brand-new consumer that initializes at the head of
  the log, silently skipping everything in between.
- **Nothing here throws.** `onPush` returns immediately and always and swallows every backup
  failure, so the only reachable failure on this thread is a payload that will not parse or names no
  repository — the same bytes forever, which is the poison case: a WARN and a return.
- **`ScheduledBackupSweep` stays.** Durable delivery narrows what it is for without emptying it: an
  unreachable forge, an expired credential and a backup that failed on its own are none of them
  missing events.
- **Causation is stamped on every push TO the git host, and on no push to a forge.**
  `bus/EventstreamPushCausation` implements `control/PushCausation` over `CausationScope`;
  `GitMirrorRegistry` hands it to `GitMirrors` as a `Supplier<String>`, and `RepoMirror.push` turns
  it into `-c http.extraHeader=X-Qits-Causation-Id: <uuid>`. One place, so `createBranch`,
  `deleteBranch` and every hand-built `PushSpec` carry it without a call site remembering to. The
  header name is a literal in `gitmirror` (that module depends on **nothing**, and stays that way);
  `EventstreamPushCausationTest` asserts it equals `CausationHeader.NAME`. A value that will not
  parse as a UUID is dropped rather than interpolated — a cause is advisory and must never fail a
  push, and a newline in an HTTP header would be injection. Backup pushes go to GitHub through the
  domain's own `git` invocation, never through `RepoMirror`, so they cannot pick it up.
- **The jar brings a MANDATORY deployment resource.** `.config/qits/deployments.yml` declares
  `postgresql:eventstream:qits_projects_eventstream`, and the resource **name** is load-bearing
  because the jar reads `QITS_RESOURCE_EVENTSTREAM_*`. `qits.eventstream.enabled=false` (`%dev`,
  `%test`) stops publishing, sweeping and dialling — never the datasource, which Quarkus opens and
  migrates at boot regardless. That is why the suite hands out a third database
  (`testdb/ServiceEmbeddedPgConfigSource`) and why `PackagedSurfaceIT` supplies a third triple.
- **`DeploymentActiveListener` is the only reason `main` ever moves, and it is the platform's first
  consumer of the deployment lifecycle events.** A release is a tag; `main` is finalized when
  qits-deployments says the version is live, and `control/ReleaseFinalization` is where every
  decision behind that sits — the correlation (by tag name, because `DeploymentActive` names an
  *application* and the application `qits-ci` is built from the repository `qits-ci-service`), the
  merge through `BackingBranchMerger` onto `refs/heads/main`, and the bookkeeping that follows
  (`ReleaseRequests.onMainMoved`, the only writer of `merged_at`: it asks the git host whether
  main's new head contains each pending tag, so an obsoleted tag that rode in inside its successor
  leaves the implicit set too; a push to main asks the same question). Three things travel
  with it: the payload is a **local record** because the platform's Maven registry serves nothing
  under `qits-platform-deployments-events` (measured 2026-09-03) and a jar it does not serve is a
  release pipeline that cannot build; `consumerId()` is `projects-main-finalization` and initializes
  at the **head** of the log, because replaying from the epoch would try to merge every deployment
  this platform has ever made; and **a merge that will not apply is never thrown** — it is recorded
  on the released tag's row (`merge_requested_at`/`merge_detail`, V13) and retried by
  `ReleaseRequestSweep.sweepFinalizations`, because a throw would hold this consumer's watermark
  behind one repository's stuck merge and stop every other application's deployment from being read.
  A conflict there is an ERROR on every attempt: `main` only advances through this path and every
  release folds the pending tags in, so a released tag that will not merge is an anomaly rather than
  traffic.
- **`ReleaseFinalization.onReleased` is the same phase's TEMPORARY second gate, and its whole
  content is one question.** A library, an SPA and a docs repository deploy nothing, so
  `DeploymentActive` never comes for them and their `main` would never move again — so **at the
  release**, the released tag's tree is read and a repository declaring no
  `.config/qits/deployments.yml` is finalized there and then. **The fork lives in exactly one place**
  (`ReleaseFinalization.deployability`, reached only from `fork`), it reads the TREE and not the file
  (a tree listing separates "declares nothing" from "could not be asked"; `file` answers "failed" to
  both), and a repository that *does* declare a deployment is left entirely alone — merging early
  would put the commit on `main` before the deployment, the ordering this epic exists to fix. It goes
  when qits-maintenance becomes the lifecycle for libraries and a consumer's bump becomes the
  deployment it already is.
  **It hung off qits-ci's `SoftwareRelease` until 2026-09-04 and that was a gate only half the
  platform could pass**: that event was emitted by a repository's own `ci-event-release.yml` recipe
  — the pipeline files the estate has since retired — so
  every recipe-less repository — every SPA — released tags that never reached `main` at all
  (qits-deployments-platform-frontend 2026.904.151913, `merged_at` null, main one commit behind for
  ever). A release is something this service performs itself, so the fork hangs off that now and
  needs no subscription: `SoftwareReleaseListener` and its `projects-non-deployable-publish`
  consumer are **gone**. It never throws (a tag exists by the time it runs; nothing after it may fail
  the release), and crash-safety is the **catch-up** half of `ReleaseFinalization.sweep()`, which
  re-asks the deployability question of every ungated `released_tag_pending_merge` row — one cheap
  tree listing per release in flight, and the thing that heals anything stranded.
- **Every event names its project by the slug (qits-2952, epic qits-2909)**, except the project's
  own lifecycle below. `projectId` on the work-item, idea, pitch, refinement, named-agent, release
  request, branch delivery, `SCMRelease` and `RepositoryRenamed` events, and
  `EntityTransitioned`'s `entities[].projectId`, carry the slug; each announcer turns the id the
  port hands it into the slug through `bus/ProjectSlugs` (`DomainProjectSlugs`: a `requiringNew`
  read of the project row, kept for good because a slug never changes). When the slug cannot be
  read the id goes out unchanged and the event is still published, because every consumer reads
  `projectId` as a UUID or a slug (qits-3077 to qits-3083, qits-3095, qits-3160). Every other UUID
  field stays a machine id beside its readable twin (owner ruling qits-2983). The static `event(…)`
  builders keep their shape for the contract tests, with `ProjectSlugs.NONE`; the recording doubles
  match a project by its id or its slug.
  - **`ProjectCreated`/`ProjectChanged`/`ProjectDeleted` keep the id.** They are where a consumer
    learns which slug an id has (qits-events `ProjectNames`), and they
    carry `slug` beside it already.
- **`ProjectCreated` / `ProjectDeleted` are the project's own lifecycle, and the slug is the whole
  point of them.** `bus/ProjectLifecycleAnnouncer` over the `control/ProjectAnnouncer` port, from
  `ProjectService.create` and `.delete`. Payloads are `{projectId, slug, projectName, createdAt}`
  and `{projectId, slug, deletedAt}` — pinned by `ProjectLifecycleContractTest`, because qits-certificates
  derives a project's certificate names (`*.<slug>.<domain>`) from those literals and no vocabulary jar
  carries the type. Four rules ride with them, and the first is not about projects at all:
  - **A payload field may not spell one of the envelope's words** — `signature`, `name`, `eventId`,
    `occurredAt`. `QitsEvent.name()` is a default method the `CanonicalJson` mix-in `@JsonIgnore`s,
    and Jackson matches a mix-in to a record's accessor **by name**, so a component called `name`
    has the getter `name()` and is **dropped from every payload with nothing failing anywhere**.
    Measured here: the display name was `name` in the first draft and published three keys where it
    meant four. It is `projectName` for that reason and no other.
  - **Both announcements are made AFTER the transaction**, which is why `delete` stopped being
    `@Transactional` and drives its rows through an explicit `QuarkusTransaction.requiringNew()` the
    way `create` always has. A self-invoked `@Transactional` helper would not be intercepted at all.
    `delete` reads the slug *before* the block, because afterwards there is nowhere left to read it.
  - **Every project is announced, with a dns record or without one.** The `ProjectDomainRegistrar`
    loop beside it is gated on `project.dns`; the announcement is not, and gating it would let an
    unrelated placeholder field decide whether the platform ever hears about a project.
  - **`startup/ProjectAnnounceBackfill` catches up what predates the event**, latched by
    `Project.announced_at` (V15): create stamps the column on the insert, the backfill selects the
    nulls, and it **publishes before it stamps** — a crash in between re-publishes into an
    idempotent projection next boot, while the reverse order would lose the announcement for ever.
    It is dark when `qits.eventstream.enabled` is false (`%dev`, `%test`), because a stamp written
    against an event that never left is exactly the unrecoverable half; the suite drives
    `backfill()` directly.
- **`ReleaseRequestStateChanged` says how a release request stands (qits-1153).** Payload
  `{releaseRequestId, projectId?, repoId, repoName?, state, previousState?, changedAt, mergedSha?,
  version?, detail?, branches?}`; `changedAt` is the envelope's `occurredAt`. It is what wakes an
  agent waiting on a branch (`qits wait branch <branch>`). `control/ReleaseRequestStates.move`
  is the **only** writer of `ReleaseRequest.state` — `ReleaseRequestStatesRuleTest` (ArchUnit) fails
  the build on any other assignment — and it announces once per request per transaction, **after
  the commit**, through an interposed transaction synchronization: a write to the state the row
  already has, two moves that end where they began, and a rolled-back transaction announce nothing.
  The port is `control/ReleaseRequestStateAnnouncer`, the adapter `bus/ReleaseRequestStateChangedAnnouncer`
  (`@DefaultBean`); the suite records through `RecordingReleaseRequestStateAnnouncer`.
- **`BranchDeliveryChanged` says where a branch stands (qits-1719).** Keyed by the branch, not the
  request: a release hands a late branch on, a successor supersedes a red release and carries its
  branches, and an estate branch rides one request per repository. Payload, every field top level
  because wait selections read top-level paths: `{projectId, repoId, repository, branch, requestId,
  qualifiedId, foldSha?, foldAttempt?, step, previousRequestId?, previousQualifiedId?, failure?, runId?,
  version?, everywhere, changedAt}`. `step` is `JOINED`, `MOVED`, `FAILED` (`failure`
  `CI`/`AUTOMATION`/`RELEASE`/`FOLD`, or after the tag `PUBLISH`/`DEPLOYMENT` (qits-1796), `runId`
  the red run, the newest automation run or the red publish run, absent for `RELEASE`, `FOLD` and
  `DEPLOYMENT`), `CONFLICTED`, `WITHDRAWN`, `RELEASED` or `LIVE` (`version` the tag, and on a
  `PUBLISH`/`DEPLOYMENT` FAILED).
  `foldAttempt` (qits-1725) is set on `CONFLICTED` and on `FAILED`/`FOLD` only: a conflict or a
  missing source lands no fold, so `foldSha` stays at the last fold that landed and cannot tell two
  failed attempts apart. `control/FoldAttempt` is the key — for a conflict the first 16 hex chars of
  the SHA-256 of the sorted, distinct `head@headSha` pairs joined by `\n`, for a missing source
  `missing:<ref>` (`missing:refs/heads/epic/qits-1681`). `everywhere` is the branch's least advanced step across the project's
  repositories (PUSHED/WITHDRAWN 0, JOINED/MOVED/FAILED/CONFLICTED 1, RELEASED 2, LIVE 3), named
  `PUSHED`, `JOINED`, `RELEASED` or `LIVE`.
  - **`qits-agent-config` never counts toward `everywhere` (qits-1736).** The workspace daemon
    pushes agent memory to the project's `AGENT_CONFIG` repository on the ticket branch's own name,
    and that repository is platform state, not software: it releases only on a desk approval after
    the work is live, or its request is withdrawn. Ranked with the rest, its PUSHED/JOINED/WITHDRAWN
    row kept `everywhere` short of LIVE and `qits wait branch --until live` never fired. So
    `BranchDeliveryRepository.stepsOf` — the one definition, used by the write and the read door —
    leaves out rows whose repository is `AGENT_CONFIG` (a row whose repository is gone still
    counts), and a branch known only there has `everywhere` null. Its row is still written and
    announced as before, so a wait naming `--repository qits-agent-config` still sees its `step`.
  - **A WITHDRAWN row never counts toward `everywhere` (qits-1737).** WITHDRAWN ranks 0 like
    PUSHED, but the branch no longer ships from that repository: its request was withdrawn, the
    branch was deleted while on an open request, or the wrapper's empty fold was withdrawn. Ranked,
    it pinned `everywhere` at PUSHED for good (ticket/qits-1733 LIVE in every code repository read
    PUSHED off its WITHDRAWN `qits-qits` row). `stepsOf` leaves it out too (`step <> 'WITHDRAWN'`);
    a re-push resets it to PUSHED and a new ask makes it JOINED, so it counts again then. A branch
    whose every counted row is WITHDRAWN has `everywhere` null; the WITHDRAWN step is still written,
    announced (carrying the other repositories' `everywhere`) and listed.
  - **The ledger is `branch_delivery` (V67)**, one row per (project, repository, branch);
    `control/BranchDeliveries` is its one writer and writes in the transaction that took the step
    (native upserts, so a push racing an ask cannot fail the ask), then announces after the commit
    the `ReleaseRequestStates.move` way. A step equal to the row's (step, request, fold, fold attempt
    — `fold_attempt`, V68) is neither written nor announced: a CI or automation FAILED once per
    fold, CONFLICTED and a FOLD FAILED once per attempt, JOINED once per request and position
    (again after a failure the request left, below). `PUSHED` is
    ledger-only — a push (`onBranchMoved`) of a branch no request carries — so a repository that has
    not asked yet holds `everywhere` below LIVE; a LIVE or WITHDRAWN row is reset to PUSHED by a push
    (the name was reused), and a deletion removes a row only while it is still PUSHED.
  - **Followed**: the named `BRANCH` sources only — never the default branch, `release/*`,
    `maintenance/*` or an implicit tag — plus the **carries** (qits-1830): a red release's
    branches, MOVED onto the successor that supersedes it, ride inside the tag it folds in and are
    no source of it (its only named source may be `main`). Every row naming the successor at
    JOINED/MOVED/FAILED/CONFLICTED for a branch that is not its source is one
    (`BranchDeliveryRepository.carriedBy`); the successor's FAILED, CONFLICTED and WITHDRAWN step
    them with its sources, `resumed` takes them back to JOINED like a source, and `settleReleased`
    makes them RELEASED at its version (`BranchDeliveries.carriesReleased`) — excluding every branch
    that was a source as the release settled, so a hand-on never reads RELEASED there — after which
    LIVE and the post-tag gates walk them as any RELEASED row. `obsolete` moves the earlier
    request's sources and every row still naming it at MOVED, RELEASED or FAILED, so a chain of red
    releases carries them on to the last successor.
  - **The hooks, all in `ReleaseRequests`**: JOINED in `addSourceRow` (ask, mint, join) except
    under `handOn`, **with no `foldSha`** (qits-2365): it is written before the fold that carries
    the branch is asked for, so the request's `mergedSha` then is a fold that lacks it — stamped,
    the step said "joined at" the old fold, which for a branch not yet pushed was the fold that
    went on to reject it (qits-landing-app-rr-257). `resumed`'s JOINED keeps the current fold.
    MOVED in `handOn` (previous = the releasing request, current = where `ask` put it), in `obsolete` (current = `supersededBy`) and in `moveSource` (qits-1665: previous = the
    request the source left, current = the request queued behind it); FAILED in `evaluate` (red CI, failed
    automations), in `settle` to FAILED and, with `failure` `FOLD`, in `apply`'s MISSING_SOURCE arm
    (qits-1725); CONFLICTED in `apply`;
    WITHDRAWN in `withdraw`, `onBranchDeleted` (the deleted branch, and the rest when the request is
    withdrawn), the estate wrapper's empty fold and a declined deploy (`withdrawnAfterTag`,
    qits-2271); RELEASED in `settleReleased` (the branches the
    tag carries, and the carries, qits-1830); LIVE in `settleTagsOnMain` at FINALIZED, for the rows that request RELEASED. No
    step for a decline or a queue's activation, and none for a refold to PENDING — except JOINED
    again: **a request leaving a failure takes its branches back to JOINED** (qits-1719).
    `ReleaseRequestStates.move` calls `BranchDeliveries.resumed` on every move of an existing
    request to PENDING or READY (a push's refold or re-arm, a lifted fold rejection, the UNCHANGED
    arm ending a conflict, `reconsider`, `reopenAutomationRejection`, `evaluate` to READY), and
    every row naming that request at FAILED or CONFLICTED takes JOINED at the request's current
    `mergedSha` through the ordinary step path. Without it the row kept saying FAILED for a branch
    that was healthy again, and `qits wait branch --until live`, which reads the ledger first and
    fires early on FAILED/CONFLICTED, answered "already FAILED" to an agent that had just fixed its
    build. The move reads `mergedSha` at the call, so a path moving onto a new fold sets the sha
    first (`apply`'s UNCHANGED arm does now). A retried run that is red again reads JOINED then
    FAILED at the same fold; its agent's notice is still once per fold.
    **A gate after the tag fails the branch too, and its retry re-arms it (qits-1796).** The request
    stays RELEASED when its tag's publish run goes red or its deployment fails, so the row used to
    read RELEASED until somebody retried and `--until live` neither fired nor failed.
    `ReleaseFinalization` now writes FAILED over the request's RELEASED rows
    (`BranchDeliveries.gateFailed`, in the verdict's transaction): failure `PUBLISH` with the red
    run in `onPublishVerdict`, `DEPLOYMENT` with no run in `recordDeploymentFailure` (the event,
    and again for the same sentence; the reconcile only on a row not yet recorded failed). `BranchDeliveries.gateRetried` puts every row
    naming a RELEASED request at FAILED back to RELEASED at the tag's version — the ledger has no
    failure column, so the request's state is what tells a post-release failure apart: on a
    `BuildStatusChanged` of phase `RELEASE` QUEUED/RUNNING for a tag whose `publish_state` is
    FAILED (`ReleasePipelineRunListener` → `ReleaseFinalization.onPublishRunStarted`), on an
    accepted DEPLOY rerun (`rerunPhase` → `onDeploymentRerun`), and as a belt on a green verdict
    or a `DeploymentActive` (or the reconcile finding the deployment `ACTIVE`) clearing a failure; never while the other gate is still recorded failed.
    A second red is then a new position and announced; a green one ends at LIVE as before.
    `BranchDeliveryNotices` says nothing for either failure.
  - **`control/BranchDeliveryStepListener`** hears each written step **inside** the transaction —
    the seam for a consumer whose own row must commit with the step (qits-1722's branch-keyed
    notices). The port is `control/BranchDeliveryAnnouncer`, the adapter
    `bus/BranchDeliveryChangedAnnouncer` (`@DefaultBean`); the suite records through
    `RecordingBranchDeliveryAnnouncer` and `BranchDeliveryTest` drives every step.
  - **A branch's owning agent is told when it fails its build or moves (qits-1722)**, by
    `control/BranchDeliveryNotices`, the one `BranchDeliveryStepListener`. It replaced qits-1672's
    request-keyed `ReleaseRequestFailureNotices` (`fyi: your <qualifiedId> failed its build` to
    whoever filed or joined; gone, its `release_request_failure_notice` table, V61, kept as history
    and no longer written). Texts, exactly: FAILED with failure `CI` or `AUTOMATION` (not `RELEASE`)
    → `fyi: your <branch> failed its build in <qualifiedId>`; MOVED → `fyi: your <branch> moved
    from <previousQualifiedId> to <qualifiedId>`; (qits-1725) CONFLICTED → `fyi: your <branch>
    conflicts in <qualifiedId> on <paths>`, only to a branch some conflict names as its `head`
    (`refs/heads/<branch>` or bare; a conflict whose only head is `main` or a tag tells nobody),
    `<paths>` the distinct paths of that branch's conflicts in conflict order, the first five then
    `, and <n> more`; FAILED with failure `FOLD` → `fyi: your <branch> is missing on the git host;
    <qualifiedId> cannot fold`, only to the branch whose `refs/heads/<branch>` is the missing ref.
    Every source still takes the ledger step. The conflicts reach the listener on the in-process
    `BranchDeliveryStep.conflicts` (never on `BranchDeliveryChanged`, never in the ledger), handed
    in by `BranchDeliveries.conflicted(row, conflicts)`; the missing ref is read off the step's
    `missing:<ref>` attempt (`FoldAttempt.missingRef`). **Addressed by the git_refs rule, never by
    `requester`, participants or `addedBy`**: the ACTIVE agent whose `wrapperBranch` equals the
    branch or whose `<wrapperBranch>-` it starts with, among the agents whose wrapper repository
    (`repositoryId`) is a repository of the request's project; the longest wrapper branch wins; none
    is `NO_AGENT` and nothing is said. The agents are listed by `HttpWorkspaceAgentLookup.active()`
    — `GET /workspaces/api/agents?state=ACTIVE`, reading `repositoryId` and `wrapperBranch` beside
    `agentId`/`workId` (and, since qits-1756, `activity`, `lastActivityAt` and `waits[]`, and since
    qits-3096 `phase` and `phaseSince`, optional and unpinned, which `desktriggers/AgentIdleSource` reads; a second consumer row pins those under the provider state
    `a project with agents needing attention`) — and narrowed by project on this side, so the
    consumer pact's request is unchanged. **Outbox** `branch_delivery_notice` (V69): `onStep` inserts one row per notice in the
    step's transaction, `on conflict do nothing` on `notice_key` — `FAILED:<requestId>:<foldSha>:
    <repoId>:<branch>` (once per fold and branch), `MOVED:<repoId>:<branch>:<from>:<to>`,
    `CONFLICTED:<requestId>:<foldAttempt>:<repoId>:<branch>` or (a missing source)
    `FAILED:<requestId>:<foldAttempt>:<repoId>:<branch>` (once per attempt and branch; a changed
    conflict is a new attempt and is told again) — with
    the text stored and `agent_id` null; the owner is an HTTP question, so the worker after the
    commit resolves it and records `agent_id`/`work_id` with the outcome (`DELIVERED`, `LAUNCHED`,
    `RESUMED`, `NO_AGENT`, `GAVE_UP`, and `LIFTED` for a CONFLICTED or FOLD notice whose request no
    longer stands at that attempt when it is delivered, qits-1751), claiming the row first (2 min), retrying an unreachable
    lookup or delivery up to 10 attempts and giving up on a notice older than a day.
    `ReleaseRequestSweep.sweepBranchDeliveryNotices` delivers what a crash left. The fold attempt
    has no column (no schema change): it is in the key, and `attemptPrefix(step, requestId,
    attempt)` / `attemptOf(key, requestId)` read it back. `BranchDeliveryNoticeTest` drives it.
  - **The read door** (qits-1720) is `GET /projects/api/branch-deliveries?branch=&repository=&project=`
    (`api/BranchDeliveriesController`, `getBranchDeliveries`, the release-requests list's roles,
    `qits:agent` included): `{branch, everywhere, deliveries: [{projectId, repoId, repository, step,
    requestId, qualifiedId, foldSha, runId, version, changedAt}]}`. `repository` (name or id)
    narrows `deliveries`, never `everywhere`; `project` takes an id or a slug. `deliveries` lists
    the `qits-agent-config` row and WITHDRAWN rows, `everywhere` leaves them out (qits-1736,
    qits-1737), so a branch known only there, or only WITHDRAWN, answers its rows and `everywhere`
    null. An unknown branch is
    200 with no deliveries and `everywhere` null; a branch in two projects without `project` is 400
    `branch in several projects; name --project`. Provider state `branch ticket/qits-9001 is
    RELEASED in qits-demo-service` records it for qits-platform-access-cli.
- **`ReleaseRequestSourceMoved` says a source was moved to the next request (qits-1665).** Payload
  `{projectId?, repoId, repoName?, branch, fromRequestId, fromQualifiedId, toRequestId,
  toQualifiedId, minted, movedBy?, reason, movedAt}`; `movedAt` is the envelope's `occurredAt`.
  Published once per move after the move's commit by `ReleaseRequests.moveSource`; the port is
  `control/ReleaseRequestSourceMoveAnnouncer`, the adapter `bus/ReleaseRequestSourceMovedAnnouncer`
  (`@DefaultBean`); the suite records through `RecordingReleaseRequestSourceMoveAnnouncer`. The
  branch's own step is `BranchDeliveryChanged` `MOVED`, and the left request's refold is an ordinary
  `ReleaseRequestChanged`; the queued request folds nothing, so nothing announces it as a fold.
- **`DeploymentFailedListener` records a deployment that never went live (qits-1690).** Same
  mechanics as `DeploymentActiveListener` (local payload record, head-of-log consumer
  `projects-deployment-failure`), calling `ReleaseFinalization.onDeploymentFailed`, which stamps
  `released_tag_pending_merge.deployment_failed_at`/`deployment_failed_detail` (V64,
  `"<status>: <first line>"`) while `deployment_active_at` is null. The event is not always on the
  log, so `ReleaseRequestSweep.reconcileDeployments`
  (`qits.projects.release-requests.deployment-reconcile-every`, 5m, `off` in dev/test; settle
  `…-reconcile-after`, PT5M) asks qits-deployments about every RELEASED request's tag still waiting
  under a DEPLOYMENT gate — recorded failed or not — and records a `ROLLED_BACK` or failed newest
  deployment on a row not yet recorded failed (never re-recording one: its detail-less sentence
  would re-word the row and re-fail the branches every pass). A later `DeploymentActive` clears the
  record and finalizes as before, and so does the reconcile when the newest deployment reads
  exactly `ACTIVE` (qits-2217: qits-deployments flips a FAILED deployment it later finds running to
  ACTIVE and announces nothing, so such a release, or one whose `DeploymentActive` was lost, never
  finalized). That arm is `ReleaseFinalization.wentLive`, the event's own path, on the row in hand;
  `DECOMMISSIONED`, `SUPERSEDED`, `GONE`, `SCALED_TO_ZERO`, `QUEUED`, `STARTING` and no word
  change nothing. The record makes
  `DeploymentRollbackGate` FAILED on every read, the list included, naming the remedy (`qits
  release-request rerun --request <qualifiedId> --phase DEPLOY`), and the DTO's `retryable` true for that RELEASED request. Nothing redeploys
  automatically.
- **A release is live only once every variant it declares is (qits-2296).** qits-deployments'
  main row names the release's variants (`variants: ["private"]`, written before the main deploys;
  variant rows come 10–75 s after the main went ACTIVE), and `DeploymentRequests.forReleaseWithVariants`
  (`&includeVariants=true`) lists main and variant rows together. `control/ReleaseDeploymentVerdict`
  is the one fold: LIVE when the newest main row is ACTIVE and each declared variant's newest row
  (newer than that main row — an older one predates a DEPLOY rerun) is ACTIVE; FAILED when the main
  failed or a variant is FAILED, ROLLED_BACK, IMAGE_MISSING or DECLARATION_REFUSED; else PENDING.
  The main's `DeploymentActive` stamps nothing while a variant is pending, and nothing when the
  listing cannot be read (the reconcile decides); the variant's `DeploymentActive`/`DeploymentFailed`
  are no longer dropped (qits-1985's skip is gone) and finish or fail the release. A variant failure
  is recorded as `<variant application> <status>: <first line>`.
  The reconcile reads the with-variants listing only for a main row declaring variants. The single
  read's rollback gate adds one check per declared variant, and the DEPLOY phase reads FAILED with
  the recorded sentence (or RUNNING while a variant is pending) beside an ACTIVE main. Every
  `forRelease(...).get(0)` reader keeps the main-only listing. The consumer row for the new read is
  pending until the pinned qits-deployments golden masters record `a release with a variant
  deployed`; regenerate the pact (`-Dgolden.update=true`) on that bump.
- **`EntityCreated` says a work item was created (qits-2976).** Payload `{entityId, rootEntityId,
  projectId, archetype, number, qualifiedId?, title, status?, changedBy, changedByName?,
  createdAt}`; `createdAt` is the envelope's `occurredAt` and `projectId` the project's id, as on
  the other work-item events. `WorkEntityService.create` — the one layer every create door shares —
  tells the `entities` port `control/CreationAnnouncer` after the hold returns, guarded so a failure
  never fails the create; the adapter is `bus/EntityCreatedAnnouncer` (`@DefaultBean`), the suite
  records through `RecordingEntityCreatedAnnouncer`. It is what lets the landing app's desk badge
  re-read a project's open issues when one is filed. A supersede's successor draft is not announced.
- **`bus/EventWireReflection` is the native-image registration**, and `EventWireReflectionTest`
  guards its completeness against the registered listener beans. Read that class's javadoc before
  adding a wire type; the failure it prevents is invisible to every JVM test by construction.

## Adding a dependency on another context

Don't. Declare a port in `domain/…/projects/control/`, inject it as `Instance<T>`, and make absent a
supported configuration with a documented behaviour — see the table in the README. Every port here
is optional; if you ever add a mandatory one, say why in its javadoc, the way
qits-workspaces-service's `RepositoryLookup` does.

**`qits-containers-client` is the exception that shows where the rule's real boundary is.** It is a
*client*, so it has to be read against this rule rather than waved past it — and the answer is the
one the eventstream jar already gets: what is forbidden is a dependency on another **bounded
context**, and this is **platform infrastructure**. The test is whether the jar is the platform's
single answer to a capability every module needs or one context's model. qits-events is where the
platform's events live; qits-containers is where its containers live. Three properties travel with
that, and a jar missing any of them is a client on another context whatever it is called: no domain
model crosses (images, environment and lifetimes — it cannot name a `Project` and does not want to),
every call is synchronous, bounded and **cannot throw**, and the jar brings no framework at all.

Never add a JPA relation to another context's entity. `Project ↔ Repository ↔ repository_name` are
real relations with real foreign keys because those tables are in **this** database. Anything else
is a string id through a port. (`repository_submodule` was the fourth such table; the wrapper's
`.gitmodules` is the submodule graph now, and V4 dropped it.)

Prefer widening an existing port over adding a synchronous call into another context. Where a port
call is a genuine ordering precondition — `createMainWorkspace` before a clone returns,
`releaseRepository` before a repository row goes — say so at the declaration, as
`WorkspaceLifecycle` does.

## Authentication

Every caller presents a bearer, and the identity is that token and nothing else:

- A person signs in at qits-idp. The `qits` CLI and the browser pages (PKCE, idp's SPA clients) get
  the same token: `credential_type=cli`, `sub` the user id, the person's roles in `groups`.
- A service presents its own idp client's JWT (`client_credentials`).
- An agent, a desk or a CI run presents its commissioned `qits_tok_`.

The ingress gate (qits-ingress-core) checks the credential and hands the routes `Authorization:
Bearer <JWT>`: a `qits_tok_` or a Basic client id and secret is exchanged at idp first.
`quarkus-oidc` validates the JWT, and its `groups` become the roles. No header carries an identity:
qits-auth-core has no forward-auth since qits-543, and the gate drops every inbound `X-Qits-*`
header except the call-chain attribution (`X-Qits-Caller`, `-Causation-Id`, `-Environment`,
`-Origin-Trace-Id`, `-On-Behalf-Of`) of a caller that presents a `qits:system` JWT itself.

The `qits-session` cookie is not an identity either. The gate lets it open only the session paths
(swagger-ui and the API document); every API route needs the bearer.

**Nothing on this surface is open, and the role names a kind of caller rather than a level.**

| role | how a caller holds it | what it opens |
| --- | --- | --- |
| `qits:admin` | a person's JWT that carries it in `groups` (the CLI's and the browser's token are the same kind); no header can carry it, because the ingress gate drops `X-Qits-Roles` from every caller | every REST controller here (class-level), the events stream and the remote-login socket |
| `qits:admin-agent` | an admin workspace's agent — the coding agent running inside a workspace that holds the host's docker socket; qits-idp issues it beside `qits:agent` | wherever `qits:admin` opens, for now (qits-628 follow-up, owner's rule): every check naming `qits:admin` names this role too, explicitly rather than by an augmentor or a prefix match, so an endpoint that must stay human-only can have it removed one at a time later |
| `qits:desk-admin` | the project's delivery desk — qits-idp grants it to the `desk-delivery` commission beside `qits:agent` and `qits:desk` (epic qits-1621) | wherever `qits:admin-agent` opens, except the desk's own rights and every written ref (see "The delivery desk" below); `DeskAdminParityTest` pins the parity, read off the annotations |
| `qits:system` | a machine bearer alone — qits-idp copies a client's `roles` into the token's `groups` claim, and quarkus-oidc reads that claim as roles with no configuration at all | `GET /projects/{projectId}/repositories/by-name/{repoName}` (qits-githost), `POST /projects/{projectId}/repositories/adopt` (the bootstrap) and the agent control socket `/projects/daemon/{projectId}` |

**`qits:agent` is an agent's own token (plan phase 4). An agent keeps every read and gains no
write** (user ruling, 2026-09-12):

- **Every read route takes it** — each GET, and the SSE streams — with no restriction. On a class
  that also has writes, each GET states `qits:agent` at method level, so the writes keep the class
  list. `api/AgentReadAccessTest` checks the rule for every controller class.
- **Five writes take it, bound to the agent's own work:** create, sources, priority, move
  (qits-1665) and withdraw on `ReleaseRequestController`. The repository must be in the token's
  `project`, a request must belong to that repository, and on create, sources and move the branch
  must be in the token's `git_refs` (exact, or under a trailing `/*`). Else 403. Approve and decline admit the agent too
  since epic qits-1038, unbound — see "Approval requirements and roles" below.
- **One more write takes it and is deliberately UNBOUND: `rerunPhase`.** A rerun moves no state, no
  gate and no row, and the new run reports on the bus exactly as the first one did, so there is
  nothing for a binding to protect — an agent re-asks a phase of any request, including one in a
  repository its token does not cover. It is open at all because gates die on estate conditions
  rather than on the change (an OOM-killed native-image step, a sibling service redeployed so
  buildkit cannot resolve its name), and whoever is watching a request should be able to re-ask the
  question. Approve and decline are the sign-off: they admit an agent only where a requirement of the
  fold admits one (epic qits-1038), never `qits:system`.
- **The deploy hold is unbound too** (qits-2268, `setDeployHold`): it decides nothing about the
  release, only puts a person's yes in front of its deploy, so any agent, the desk and any person
  switch it on any request (see "Holding a request's deploy").
- **The entity write doors take it, where an agent's work needs the write.** A write route in
  `entities/api` admits `qits:agent` for the writes a dispatched agent makes. The central `qits`
  MCP server reaches them with the agent's own bearer, so the door is the only check. Bound by the
  token's `project` claim against the project of the row written, resolved
  **before** the write so an id naming nothing still answers 404; `api/EntitiesAgentAccess` is the
  one helper and `entities.error.ForbiddenException` the 403. The granted set is epic create,
  feature create/update/delete, task create/update/delete, ticket create, transition, block and
  comment create, comment update, the entity thread's comment create and PATCH (qits-551), the
  block of any lifecycle archetype (`POST /work/{qualifiedId}/blocked`, qits-592), both
  dossiers' four writes each, the dossier inline-figure door, an epic's status move (never to
  SUPERSEDED), the refinement design writes (`POST`/`PUT /refinements/{rid}/designs`), and
  `POST /work/transition` (and its one-entry `PUT /work/{qualifiedId}`) — which binds **all or nothing** over every id and every parent in the
  batch, resolved in one `EntityCatalogService.byIds` read, with an unresolvable id falling through
  to the write's own 400 rather than becoming a 403. **Still `qits:admin` alone:** an epic's
  move to SUPERSEDED and an epic's or a ticket's delete — refused inside `WorkController.setStatus`
  and `WorkController.delete`, which admit the agent at the method for the kinds whose moves and
  deletes an agent makes (freezing or resolving a plan from the board is a person's door; an agent
  claims its own phase with `POST /work/{id}/status`, bound to the epic's project) — `WorkDispatchController.dispatch` and `WorkRefinementController.open` (standing a workspace
  or a room up is a person's press; their GETs are reads and admit the agent — the dispatch press
  also admits the project's delivery desk, `qits:desk`, below), and
  `WorkCommentController.delete` (deleting is on neither surface: an agent that could delete what it
  disagrees with could erase the record of its own mistake).
- **Five of the generic entity doors also take `qits:system`, UNBOUND (qits-621/qits-667):**
  `POST /work`, `GET /work/{qualifiedId}`, `GET|POST /work/{qualifiedId}/comments`, `PATCH
  /work/{qualifiedId}` and `POST /work/{qualifiedId}/status` (they were the `/entities` doors until
  qits-976 deleted those). A platform service client holds the fixed role
  `qits:system` and no `project` claim, and qits-maintenance files MAINTENANCE tickets in whichever
  project a stuck release request belongs to, then drops them through the status door — so a
  machine caller acts in any project (owner decision 2026-10-01). Nothing new binds it:
  `AgentAccess.isBoundAgent` already reads `qits:system` (like `qits:admin`) as a wider role, so the
  project binding never applies to it — **including a caller holding both `qits:system` and
  `qits:agent`**, which was the helper's rule before this grant and is kept. An epic's status move
  stays `qits:admin` alone on the status door, for a machine as for an agent. The reporter of a
  ticket and the author of a comment are the caller's principal name, as for every caller — for a
  qits-idp client token that is its `sub`, the bare client id (e.g. `dev-qits-maintenance`), never
  blank. `AgentReadAccessTest` pins the five routes' role lists; `EntityAgentBoundsTest` drives a
  `qits:system` caller through all five in a project it has no tie to.
- **The person doors** require `security/PersonCheck` (the release-request approve and decline require
  `security/ApproverCheck`, which counts PersonCheck's proof as `person`) — the
  one definition of a person (qits-891): a `qits-session` cookie this service introspects at idp
  itself, or a person's `qits` CLI bearer (`credential_type=cli`, no `context_kind`, no `clients/…`
  group), holding `qits:admin`. Asserted `X-Qits-*` headers alone are a 403, and the recorded name
  is the proof's. qits-887 and qits-897 reuse it.
- **Another write takes it: `ProjectController.createRepository`** — `POST
  /projects/{projectId}/repositories`, the route that adds a component to a project. It is granted
  because it is additive: it mints a blank on the git host (or attaches a url) and declares it in
  the wrapper, writing no existing row and destroying nothing. `RepositoryController.delete` is the
  opposite and stays `qits:admin` alone — an agent may add to a project and may not take anything
  out of it. `qits:system` is deliberately not on the list: the machine door here is
  `…/repositories/adopt`. `api/ProjectRepositoryCreateDoorTest` drives four callers at the route
  with the dev user blanked, and `AgentReadAccessTest.CATALOGUE_AGENT_WRITES` is where the grant is
  declared. `POST /projects/{projectId}/agent-config-repository` (qits-1382) takes the same three
  roles on the same argument: it creates the project's one `qits-agent-config` or reads it back
  (`api/AgentConfigRepositoryDoorTest`).
- **The control socket does not take it** (qits-3454, as qits-projects-goservice): only the token
  the project's desk holds (its `tok-` subject is the desk's `token_subject`) or a `qits:system`
  caller that is no `tok-` subject opens `/projects/daemon/{projectId}`; any other agent, its own
  project's included, is a 403 at the upgrade (`AgentControlSocketAccess`). A socket of another
  identity does not replace a live, still-admitted one: 409 at the upgrade, and
  `AgentDaemonRegistry.register` judges it again on open (a lost race is closed 1008). The same
  subject reconnecting, or a holder no longer admitted (a swapped desk token), is replaced. (The
  refinement containers' socket went with them, qits-1316.)
- **A caller that also holds `qits:system` or `qits:admin` is judged as before.** The checks read
  the token's claims directly (`security/AgentAccess`), not `MachineAuth`: `MachineAuth` passes
  every caller while `qits.auth.machine.required` is off, and an agent role that came from a
  forwarded header carries no token, so it is refused every write.

**The delivery desk holds the coordinator's writes** (qits-1596). A `desk-delivery` token
(`qits:agent` + `qits:desk`, a `project` claim) reaches every write `qits:admin-agent` reaches,
bound to its project, except a commit or a push and a change to its own rights:

- **Admitted**, by `qits:desk` on the door or through its `qits:agent`: the entity writes, an
  epic's SUPERSEDED and an epic's or a ticket's delete (`WorkEntityDoors`), a comment's delete, the
  dispatch press, the refinement open and the room's writes (`RefinementAccess.reachWrite`), a
  project's name/description and both reconciles, a repository's rename and main branch, the
  release-request withdraw/priority/reruns (as a bound agent), and the person doors below. The
  binding is `AgentAccess.isDesk`/`requireDeskProject` and `EntitiesAgentAccess.requireProject`
  (which binds a desk as it binds an agent); `qits:desk` is never one of `isBoundAgent`'s wider
  roles. The resource is read first, so an unknown id is still a 404.
- **Person doors**: `PersonCheck.requireAdminOrDesk(projectId)` answers a verified person's name,
  else the desk's token subject under `ApproverCheck.desk`'s proof, else 403 — the automations
  waiver and the upstream override record the desk as actor.
- **Kept as the owner's**: scheduling (REFINED → READY_FOR_DEV) and which approvals the desk
  gives. `PERSON_APPROVAL` passes a desk `Mover` only under the dispatch path's `start_refined`
  stamp, for its own project's row, and the desk's approver holds `desk` alone, never `agent`, so
  it approves only what `front_desk.delivery.approves` hands it. Both settings are the owner's in
  `.config/qits/project.yml`; qits-1596 deliberately did not widen them.
- **Refused**: release-request create and join (`refuseDesk`, in the body — the routes admit
  `qits:agent`; the move, qits-1665, is not refused: `qits:desk-admin` is admitted for any source of
  its own project before the bound-agent check, because a move takes nothing new to main); the doors over its own rights (`AgentSurfaceConfigurationController`,
  `AgentContainerController`, `ProjectFrontDeskController`, the
  MCP catalogue and the capability report); everything that writes or deletes a ref (branch and
  repository delete, pull, push, sync, both backup pushes, tag GC, the remote-login push, a new
  project) and a project's delete. `AgentReadAccessTest.DESK_REFUSED_WRITES` pins the list.

**Since epic qits-1621 the desk also holds `qits:desk-admin`: the coordinator's platform rights
across the estate.** The `desk-delivery` token carries `qits:agent` + `qits:desk` + `qits:desk-admin`,
and every door that admits `qits:admin-agent` admits `qits:desk-admin` beside it — as a literal in
`@RolesAllowed`, `AgentAccess.DESK_ADMIN_ROLE` in the programmatic checks (`WorkEntityDoors`'
epic move and delete, `PersonCheck`'s dev-mode arm). Across the platform that is logs and telemetry, waits, workspaces, targets and their sign-ins,
CI cancels, leases and Docker on targets; here it opens most of the list above too — the desk's
container, the front desk, the capability report — because those are platform operations rather
than its own rights. (qits-1621 also opened the front-desk runners' reads, greenlight, health check
and login check to it; qits-1551 deleted those doors with the runners, and this service has no
lease-side door in their place. A desk's DESK lease and its target are operated through
qits-system's own doors — the targets, their sign-ins and leases named above.)

- **Still bound to its project.** `qits:desk-admin` is not a wider role: the token still holds
  `qits:desk`, so `AgentAccess.isDesk`/`requireDeskProject` and `EntitiesAgentAccess.requireProject`
  bind it exactly as before, it is never one of `isBoundAgent`'s wider roles, and `EntityMovers`
  still records it as a desk `Mover` (with the desk's refusals), not as a machine or a person.
- **Still refused** (`DeskAdminParityTest.REFUSED`, `AgentReadAccessTest.DESK_ADMIN_REFUSED_WRITES`):
  the MCP catalogue's save and delete; tag GC; a project's create, delete and backup; a repository's branch delete, delete, pull,
  push, sync and backup; the remote-login socket, whose session is a git push. Each route carries
  a method-level `@RolesAllowed({"qits:admin", "qits:admin-agent"})` where it used to inherit the
  class's (the socket keeps it on its class). Release-request create and join stay refused in
  their bodies.
- **Its brief.** `AgentSurfaceConfigurationController.update` admits the role on the class and
  answers 403 in the body when a `qits:desk-admin` caller names `project.delivery`; every other
  surface stays as open to it as to the coordinator (`DeskAdminRightsDoorTest`).

**Four routes take both roles**, because a sibling service and a browser read each of them:
`GET /projects` (the bootstrap turning the project's name into its id, and the projects overview),
`GET /projects/{projectId}/repositories` (qits-workspaces creating an aggregate branch, and the
projects overview), `GET /repositories` (qits-ci's trigger catalogue) and `GET /repositories/{repoId}`
(qits-workspaces' `RepositoryLookup`, and the workspaces detail screen, which has only the
repository id to go on).

**`POST /projects/{projectId}/repositories/adopt` is `qits:system` alone**, like the by-name
resolution and for the same reason: its caller supplies a git-host STORAGE id, which only the
machine that created the bare holds. That caller is qits-bootstrap-cli, which creates every platform
repository on the git host before this service exists to be asked. A person has no storage id to
supply and `POST /projects/{projectId}/repositories` is their route. Its `url` is the backup twin,
so it is judged like a wrapper entry's (below, qits-3432): one `BackupTargets` refuses, or one that
implies no target, is a 400 and writes nothing; a blank url is stored as none.

**A method-level `@RolesAllowed` REPLACES the class-level one; it does not add to it.** That is the
defect class to watch for here, and both of the routes above were live 403s found that way: the
controllers are class-level `qits:admin`, so annotating one method `qits:system` to let a machine in
locks every browser out of exactly that route and nothing else. A route with two kinds of caller
spells both roles.

**Two doors, and which one shuts says what is missing.** No user header at all is anonymous and
answers **401** at the mechanism's challenge; a named caller without the role authenticates and
answers **403**. `EntitiesAuditIdentityTest` pins both.

**No test uses forward-auth (epic qits-543, qits-1369).** `X-Qits-User` / `X-Qits-Roles` and the
`%test` dev user leave qits-auth-core with qits-1338, and the suite already runs without them: the
test config blanks the dev user and renames the forward headers (`%test.qits.auth.forward.*` in
`service/src/test/resources/application.properties`, which go with qits-1338), so a request with no
credential is anonymous and a stray pair authenticates nothing (`security/ForwardAuthTest` is the
one test that still sends it, to prove that). A class whose requests have one caller names it with
`@TestSecurity(user = "dev", roles = ...)` and the roles it means; a request naming a particular
caller sends `Authorization: <ContractBearers.caller(subject, roles...)>`, which
`contracts/SuiteCallerMechanism` turns into that caller — a plain name and its roles, no token, the
identity the header pair used to establish — and which wins over a class's `@TestSecurity` (that
identity stands in only for a request that is otherwise anonymous). A provider state's granted
`Bearer` is answered by the same mechanism, as a token. Contract recordings without a credential of
their own run as `ContractBearers.consumerCaller()`. The packaged ITs send `MockIdp` bearers, for a
person (`StoryIdentities.person`) as for a machine.

The identity exists to name `changed_by`; `EntitiesAuditIdentityTest` is what pins that, and it
names its caller on the request rather than with `@TestSecurity` on purpose: the credential then
goes through a mechanism, the way every deployed caller does, and an annotation that fabricates an
identity would have gone on passing while this repo shipped `SecurityIdentity` with no mechanism
behind it and `changed_by` was null on every row.

**Dev mode needs a bearer.** The `%dev` dev user goes with qits-1338, and `%dev` keeps the OIDC
tenant off (`%dev.qits.auth.machine.required=false`), so `quarkus:dev` answers 401 on every guarded
route until the tenant is pointed at an idp (`-Dqits.auth.machine.required=true
-Dquarkus.oidc.auth-server-url=...`); then call it with a person's token, for example
`curl -H "Authorization: Bearer $(qits-token qits-platform)" ...`, or through the `qits` CLI.

Do not lift `projects/security` into a shared qits-auth javalib. Every repo builds from a clone of
itself alone, so ~115 lines duplicated per service is cheaper than a jar that has to travel to all of
them; the duplication is the decision, not an oversight.

## The wrapper is the project

A project's wrapper repository (`PROJECT` archetype, named `<slug>-<slug>`) carries the project's
configuration in its `.gitmodules`: one submodule per component, under the directory its archetype
names, with a relative url. Three rules follow, and every one of them is enforced in code:

- **The path says what the entry is, and there are two grammars.** `WrapperPath` is the single
  reading of one, and the reconcile applies it:
  - `<directory>/<name>` — the directory **is** the archetype (`RepositoryArchetype.fromDirectory`),
    and moving a submodule between directories is how a component changes kind. The row's
    `component` stays null.
  - `components/<component>/<name>` — the second segment is the row's `component` (V6, an **open
    set**: no enum, no check constraint). Neither the path nor the name says the kind (owner ruling
    2026-11-03, qits-1834): the repository states it in its own committed
    `.config/qits/repository.yml` (`repository.archetype`), read from its mirror at its main
    branch (`WrapperReconcileService.committedArchetype`). A row the reconcile mints takes that
    value, or **null** when none can be read; an existing
    row is brought in line with a committed value that differs on every pass (said in the line's
    `warning`), and keeps what it has when nothing is committed — a reconcile never nulls a stated
    kind, never applies `PROJECT` and never touches the wrapper row. Null is deliberate and is the
    least destructive answer: a null-archetype row is never reported `UNDECLARED`, so it is never
    put in front of the delete that destroys the repository.

  A **mixed** wrapper is the ordinary state on the way, not an edge case, and both grammars are read
  in one pass. A relative url stays `../<name>.git` however deep the path is — git folds it against
  the superproject's *remote*, never the gitlink's directory — so the backup twin a three-segment
  entry derives is the same one a two-segment entry did.

  Creation follows the wrapper rather than a preference (`WrapperSubmoduleWriter.addToWrapper`): a
  stated component places under `components/<component>/<name>`, a wrapper that already mounts
  anything under `components/` places a componentless create at `components/<name>/<name>`, and
  everything else lands under the archetype's directory as before.

  **The template seeds `components/` and nothing else now.** `project-template/` used to carry the
  six archetype directories, each with a README teaching its role; it carries one
  `components/README.md` teaching the component grammar instead. `fromDirectory` and
  `placeableDirectories` (which was called `skeletonDirectories` while that claim was true) are
  **kept in full** — legacy wrappers still mount entries under the six and the reconcile still has
  to read them. `RepositoryArchetypeTemplateSyncTest` holds both halves: the template seeds exactly
  `components/`, and that README keeps the role-suffix grammar as guidance for a reader while
  saying the name decides nothing — the kind is stated in `.config/qits/repository.yml`.
- **A repository the wrapper does not name is not part of the project.** Write paths refuse it
  (`requireWrapperMembership`), the reconcile reports it `UNDECLARED`, and both listings — the
  project's `GET /projects/{projectId}/repositories` and the global catalogue `GET /repositories`
  (qits-1695, what qits-maintenance stops bumping on) — mark it `declared: false`, from the one rule
  `WrapperReconcileService.declares`. **The reconcile deletes nothing** (2026-08-26): a delete now destroys the
  repository on the git host, and an edit to one file is not consent to that, so a person decides in
  the UI.
- **An empty `.gitmodules` is not a manifest.** A wrapper declaring no submodules enforces nothing
  and reports nothing undeclared. Without that, shipping either rule would have bricked every
  project that had not adopted the model yet.

**A project's `qits-agent-config` is the one repository a project has on purpose outside its
wrapper (qits-1382).** It holds what the project's Claude Code agents inherit — memories, skills,
enabled plugins — one branch per agent named after its wrapper branch, merged into `main` by an
approval-gated release request when the work item reaches VERIFIED (`PhaseAdvance` asks for it like
any repository of the project, before the wrapper). Its archetype, `AGENT_CONFIG` (V46), is not a
component of its project and derives from no name, so every membership rule above skips it; it has
no backup twin (`url` null), no CI recipe and no main workspace. Only `POST
/projects/{projectId}/agent-config-repository` mints one — idempotent on the name, 201 or 200 with
the `RepositoryDto` — seeded from `agent-config-template/` as one commit on `main`; `POST
…/repositories` refuses the archetype like `FORK`. The listing marks it `declared: true`, as it does
every row that is not a component.

**A wrapper entry's url decides where a repository's whole history is pushed, so one rule judges it
(qits-3432).** `control/BackupTargets` ports qits-githost's `wrapper.BackupTarget`: the wrapper's own
backup url must be a plain `https` url on a forge that is not qits' git host; an absolute entry is
admitted only on that forge (same scheme and host), a relative one only folded inside the wrapper's
organisation (its parent directory); every candidate is plain — letters, digits and `. _ ~ / : -`,
no `.`/`..`/empty segment — so credentials, query, fragment, percent-encoding, `file:`, local paths
and scp `host:path` never pass. No wrapper url: an absolute entry is refused, a relative one implies
nothing. **One deviation:** a wrapper url that is a local path or `file:` url (the hermetic suite's
fixtures) is a `file` origin whose organisation is its directory, and every candidate must lie in
it. The reconcile reports a refused entry `SKIPPED` ("The entry's backup url was refused, so the
entry was not read: …"): no row is matched by that url, retargeted to it or cloned from it, and a
row the entry names by alias is not reported `UNDECLARED`. **The reconcile never adopts** a bare
the git host serves under an entry's name — a storage id is opaque, and the row carrying it may be
another project's; the bootstrap's adopt door is how such a repository gets its row.
`Outcome.ADOPTED` stays in the enum only because the OpenAPI document names it.

`WrapperSubmoduleWriter` is the only writer of that file and `WrapperGitmodules` the only editor —
textual, one section at a time, every other byte where it was, because this is a file people review.

## Renaming a repository

`PATCH /projects/api/repositories/{repoId}` with `{"name": "<new>"}` — the platform's only operation
that changes a repository's public identity, and phase 2 of the wrapper reorganisation is ordered
after it. `RepositoryService.rename` is the whole of it. Five things about it:

- **The bare does not move; only the git host's name index does.** A bare is keyed by the row's
  opaque id (the 2026-08-21 identity ruling), so there is no rename to make in storage:
  `/git/<project>/<newName>` serves the same bare the moment the row commits. What the git host is
  told is the new name set — the after-commit name push below — so its own index follows at once,
  and `GET …/repositories/by-name/{repoName}` answers from the alias table for anything still
  reading it.
- **The repository answers to exactly the new name afterwards, and every old alias goes.** Keeping
  the old one is the tempting alternative and it is wrong in three ways at once: it would keep
  `/git/<project>/<oldName>` resolving, which is what a rename must stop; it would keep the old name
  taken against every other repository in the project; and `nameFor` — which *is* the DTO's `name` —
  would be free to answer either one.
- **The archetype is never touched** (qits-1834): a name says nothing about the kind, so a rename
  neither restamps nor clears it, stated or null.
- **Refused:** the wrapper (its name is `<slug>-<slug>` and the slug is immutable), an illegal
  name, and a name another repository in the project answers to. Renaming to the name it already has
  is a 200 that writes nothing and announces nothing (`changed: false`).
- **The wrapper is NOT rewritten, and the backup twin is not either.** That is step 3 of the per-repo
  runbook — update the `.gitmodules` entry and push — and until it happens the row reads
  `declared: false` and the reconcile reports it `UNDECLARED`. `Repository.url` genuinely self-heals:
  the twin is derived, never stored as a decision, so the first reconcile after the entry is renamed
  folds `../<newName>.git` against the wrapper's forge url and reports `SYNC_TARGET_UPDATED`.
  `RepositoryRenameTest` asserts the lag rather than leaving it documented, so a future change that
  quietly started writing the wrapper shows up there.

**The git host keeps its own name index, and this service is its only writer (qits-1215).**
`repository.names_revision` (V45) counts changes to a repository's name set; every write in
`RepositoryNameRepository` that really adds or drops a row (`ensureAlias` when it inserts,
`forgetNames` when it deletes anything, `registerSelfName` through `ensureAlias`) bumps it with a JPQL
increment in the caller's transaction and fires the CDI event `persistence/RepositoryNamesChanged`.
`control/GitHostNameSync` observes it `AFTER_SUCCESS` — a rolled-back write pushes nothing — re-reads
id, project, slug, revision and names in a fresh transaction and sends `PUT /git/<repoId>/names`
through `GitHostRepositories.putNames`. Four rules: the push runs **synchronously on the committing
thread** (a rename moves at once; the port's network timeout bounds the wait); it **never throws**
(a WARN naming the reconciler, so a failing git host never fails a rename); a name the git host would
refuse (`/`, whitespace, `.git` suffix, over 255) is left out with a WARN rather than sinking the set;
and `Repository.namesRevision` is mapped **read-only**, because a writable mapping would let the dirty
flush of a row loaded before the bump write the old value back. `wiring/GitHostNameReconcile`
re-pushes every repository every `qits.projects.githost-names.reconcile-every` (5m, `off` in dev and
test) and logs `githost name sync: N pushed, M applied, K not stored, F failed`; its first pass after
deploy is the one-time backfill of the git host's index. The revision is what makes all of this safe
to repeat: the git host ignores an equal or older one. Delete is unchanged — `DELETE /git/<id>`
drops the names on the git host too.

**Archetype is optional at creation, and nothing fills it in** (qits-1834): `POST …/repositories`
with no archetype creates the repository with a null one — never refused, never read off the name or
the url's basename. The repository states its kind later in its own `.config/qits/repository.yml`,
which the wrapper reconcile applies. An explicit archetype is obeyed unchanged (still refused when it
is `PROJECT` or not a component of its project), which is what keeps the SPA's create form working.
Clone and adopt likewise store the given archetype or null, never a `SERVICE` default.

## Archiving a repository (qits-1784)

`POST /projects/api/repositories/{repoId}/archive` and `…/unarchive` (`archiveRepository`,
`unarchiveRepository`; `qits:admin`, `qits:admin-agent`, `qits:desk-admin`, and `qits:desk` bound
to its project by `requireDeskProject`; `qits:agent` 403). The archived state is
`repository.archived: true` in the repository's own `.config/qits/repository.yml`, which
qits-maintenance reads (no dependency bumps unless `maintenance.yml` sets `dependency-bumps: true`).
**The action never pushes to main**: `control/RepositoryArchive` reads the file at main
(`ReleaseGitHost.tree` + `file`), answers **200** `{"outcome":"unchanged"}` and opens nothing when
main already says it, otherwise edits the text (`control/RepositoryArchivedEdit`: one line replaced,
inserted or removed, comments kept, re-parsed with SnakeYAML and refused **422**
`ARCHIVE_EDIT_REFUSED` when anything but `repository.archived` would change or the shape — a
flow-style `repository: {…}` — cannot be edited safely), creates `archive/<name>` (`unarchive/<name>`)
at main through the merge door (`BackingBranchMerger`, the fast-forward that creates an absent
target) or brings an existing one up to date, commits `chore(platform): archive <name>` onto its tip
(`ReleaseGitHost.commit`, `expectedOld` the tip; nothing when the branch already carries the edit),
and asks for the branch through `ReleaseRequests.ask` — the create door's call, so it creates or
joins the open request. **202** `RepositoryArchiveDto` `{outcome: requested, archived, branch,
commit, releaseRequestId, qualifiedId, detail}`. A conflicting branch or a moved ref is a 409, a
repository with no name a 409, the git host 502 (503 with no address or bearer). No new githost
interaction: every call is one the consumer pact already records. `RepositoryArchivedEditTest`,
`RepositoryArchiveTest`.

## Resetting a backup twin (qits-1885)

`POST /projects/api/repositories/{repoId}/backup-reset` (`backupResetRepository`), body
`{"reason": "..."}`, for a twin whose main holds history unrelated to ours (a forge's README seed),
which the backup — never forced — refuses as non-fast-forward for ever. `BackupPushService.resetTwin`
runs `RepositoryService.resetBackupTwin` under the repository's backup lock: refresh the mirror,
`ls-remote` the twin's `refs/heads/<main>`, fetch it into `refs/qits-backup-probe/<main>` (deleted in
a `finally`; the mirror's `--prune` would drop it anyway) and classify with `merge-base`:

- absent, equal or an ancestor of ours → `FAST_FORWARD`, the backup's own refspecs, no force;
- no merge base → `UNRELATED_RESET`, `push --atomic --force-with-lease=refs/heads/<main>:<probed sha>`
  with main and `refs/tags/*:refs/tags/*` (no `+`): only main is ever forced, never `--force` or
  `--mirror`;
- ours an ancestor of the twin's (ahead), or diverged with a base → 409 naming both shas, nothing
  pushed or recorded.

A push refused as `stale info`/non-fast-forward (the twin moved after the probe) is a 409 too; `--atomic`
keeps a refused push from half-resetting the twin. On success: `recordBackupOutcome(SUCCEEDED)`, one
`repository_backup_reset` row (V75, `CausedRow`, no FK — it outlives the repository row), an INFO
line, and 200 `RepositoryBackupResetDto {repositoryId, kind, twinShaBefore, pushedSha, decidedBy,
decidedAt, reason}`. `GET …/backup-resets` (`listRepositoryBackupResets`, every repository reader,
`qits:agent` included) lists them newest first. Refusals in order: 404, 403, 400 blank reason, 409
no twin. **Who**: `PersonCheck.requireAdminOrDesk` — a verified person or the repository's own
project's delivery desk, the upstream override's roles (`qits:desk`, not `qits:agent`); a plain
agent, CI, a service client and another project's desk are 403. It is the one ref-writing door the
desk reaches, by the ticket's decision: it forces nothing but a forge copy's unrelated main, under a
lease. Provider state `a repository whose backup twin holds unrelated history` (person-CLI bearer as
`authorization`) records it for the `qits` CLI. `BackupTwinResetTest` (real bares, the lease refused
via a `reference-transaction` hook in the mirror), `BackupResetDoorTest`.

## Project slugs

`Project.slug` is **unique** (V6) and immutable (`@Column(updatable = false)`). Each project has its
own upstream backup organisation and the slug names it; it also names the project's wrapper
repository (`<slug>-<slug>`).

It was deliberately non-unique until 2026-08-08. The correction had to be its own migration then —
V1's column comment said the opposite and an applied file is checksummed — but the move to postgres
restarted both lineages, so the constraint now sits in `V1__init.sql` beside a comment that agrees
with it.

**A set of slugs is RESERVED, and it has two families with two different reasons.**
`ReservedSlugs` is the union and the only thing anything asks; each family keeps its own refusal
message, because "reserved" without the reason leaves a caller guessing which of two unrelated
mechanisms they walked into. A supplied reserved slug is a **400** naming the word and the reason; a
derived one suffixes like any other collision, so "Docs" still creates, as `docs-2`, and so does
"Dev".

- **Routing segments** — `ProjectService.RESERVED_SLUGS`, static: the six repository categories,
  `components`, `api`, `q`, `main-navigation`, and every application segment the platform routes.
  The reason was the retired edge: it path-routed every application's segment on a shared host,
  where a slug was also the first path segment, so a project called `projects` would have been
  shadowed by this service's own API. Since 2026-12-10 nothing path-routes: each service serves its
  own host, `<app>.qits.<domain>`, and the landing app addresses a project as `/projects/<slug>`.
  The list still refuses the same words, but no collision it guards against can happen now.
- **Platform environment names** — `qits.projects.reserved-slugs` (comma-separated, unset shipped,
  arriving as `QITS_PROJECTS_RESERVED_SLUGS`), seeded by the bootstrap. Configured rather than
  compiled in, because environments are created and removed on a running platform. The reason is a
  **host** reading and not a path one: the retired edge served the web editor at
  `editor.<project>.<domain>` and every application at `<app>.<environment>.<domain>`, and told the
  two apart by the first two host labels, so a project slugged `dev` made `editor.dev.<domain>`
  parse as the application `editor` in the environment `dev`. No edge reads host labels now: every
  service is `<app>.qits.<domain>`. The configured list still refuses the names.

The configured list can grow past a project that already exists, and a slug is immutable, so
`startup/ReservedSlugAudit` reports at boot — one `ERROR` per colliding project, never failing or
blocking boot (a virtual thread, the way `StartupSelfSeed` runs). It carries no launch-mode gate,
unlike its two neighbours in that package: it reads one table and reaches no network, and a gate
would mean the check runs nowhere but production. Today it finds nothing — the sole project is
`qits-qits`, slugged `qits`.

**There is no rename path to guard.** `Project.slug` is `@Column(updatable = false)`, `update` takes
only a name and a description, and `resolveSlug` — reached from `create` alone — is the only writer
of the column. The create path is the whole enforcement.

Uniqueness is reached two ways, and the difference is what the caller said:

- **no slug given** — derived from the name, then the next free `-2`, `-3`, …, exactly like an epic
  slug within its project. The caller stated nothing about the value and two projects called
  "Checkout" must both be creatable.
- **a slug given** — a collision is a **409**. It is a statement, not a default: it names the
  upstream the wrapper is backed up to, so a silent rename would create a project whose wrapper does
  not match the upstream the caller meant, and nothing would say so until a push failed.

There is no dedupe backfill in V6, and not only because the live platform holds one project: a slug
is immutable because things are named after it, so rewriting one in SQL would leave that project's
wrapper addressable under a name the project no longer derives. A duplicate is a person's decision.

## Branch naming

Since qits-1152 a ticket's or an epic's agent works on the wrapper branch named after the work item's
**qualified id** (`entities/control/WorkBranches`):

    ticket/<qualified id>     e.g. ticket/qits-1002
    epic/<qualified id>       e.g. epic/qits-1001

In each submodule it changes, the agent names its own branch `<wrapper branch>-<its choice>`
(`ticket/qits-1002-fix-totals`). So every branch says which work item it came from. Across projects
`ticket/a-1-*` would cover `ticket/a-1-5` (project `a-1`'s ticket 5); that is accepted (D28),
because an agent's token is bound to its own project's repositories and a repository belongs to one
project. There are no
`feature/*` or `task/*` branches any more: the epic's agent works on its features and tasks. The
qualified id is rendered by the caller (`api/EntityWorkspaces`), because the project's slug is not
on the row.

Slugs still exist and still never change, but no branch is named after one now:

The segments are the `slug` columns on `Epic`, `Feature` and `Task` (V2). A slug is minted from the
title at **create** and never changes — `@Column(updatable = false)`, and no `update` path touches
it — because a rename must not orphan the branches already cut. `Slugs.slugify` is the derivation, a
deliberate copy of domain's `ProjectService.slugify` (entities depends on `domain` nowhere, and stays
that way); `Slugs.unique` then adds `-2`, `-3`, … within the scope. The scope is the parent: an
epic's slug is unique per project, a feature's per epic, a task's per feature — two siblings sharing
one would name the same branch. `Project.slug` is unique too (V6), with the whole service as its
scope, so the same suffixing runs there; the difference is what a *supplied* slug means, and it is
in **Project slugs** below.

**Open, in another repo:** qits-workspaces-service's `CaptureService` mints capture branches named
`feature/<timestamp>`. Directory-wise that collides with `feature/<epic>/<feature>` — a capture
branch is a *file* at `refs/heads/feature/<timestamp>` while a feature branch needs
`refs/heads/feature/<epic>/` to be a directory, so the first of the two to be created blocks the
other. Renaming the capture prefix is a qits-workspaces-service workstream; do not change it from here.

## Git refs an agent may push

qits-workspaces derives an agent's refs from the wrapper branch the dispatch names (qits-1152):
`refs/heads/<wrapper branch>` and `refs/heads/<wrapper branch>-*` (`WorkBranches.agentRefs`). This service sends no `gitRefs`
any more. `security/AgentAccess.coversBranch`, which binds an agent's release request to its own
branches, reads the glob: a trailing `*` means "starts with what precedes it, and is longer",
wherever it follows; `/*` is the case it always was; any other `*` makes the entry cover nothing.

The idp commissions of this service's own containers state refs too (contract C2):

- **A front desk's token states `"gitRefs": []`**: it may push nothing. qits-projects-daemon only
  clones, and qits-coding-agents runs no git.
- **A refinement room's token states `"gitRefs": []`** too (qits-1482). The refinement
  containers' commissions, which stated `refs/heads/refining/<slug>`, are retired (qits-1316).
- **A refused list fails closed, never open.** An idp without the member ignores it and answers 201.
  So a 400 to a commission that states `gitRefs` comes from an idp that read the list and refused it
  (for example, more than 500 entries). A commission without `gitRefs` could push anything, so it is
  never sent. This replaces contract C5's "commission without it" fallback for this service.
  - A desk token's list is already `[]`, so the same request is not sent twice: the mint fails and
    the desk reads `FAILED` `TOKEN_UNAVAILABLE` until the sweep mints it.

Roles do not change: a commission still carries its owner's roles until phase 4 of the plan.

## Release request ids (qits-1158)

A release request has two ids. `id` is the uuid: the primary key, and the key every consumer and
every outbound call (qits-ci, qits-maintenance) keeps using. `qualifiedId` is the id people read:
`<repository name>-rr-<n>`, e.g. `qits-ci-service-rr-12`.

- **Stored, frozen at creation** (V41). `number` comes from `control/ReleaseRequestNumbers`, a
  counter row per repository id in `release_request_number_sequence`, bumped in its own transaction
  (the `EntityNumbers` pattern: no collisions, gaps allowed). The name is the one the request was
  made under; a rename does not rewrite old ids, and new requests continue the same counter under
  the new name. A repository with no name gets its uuid as its qualified id.
- **Unique per repository, not across the estate.** Two projects may have repositories with one
  name. The doors look a qualified id up within the repository in the path.
- **The backing branch is stored** (`backing_branch`): `release/<qualifiedId>` for a new request,
  `release/<uuid>` for every request made before V41. Nothing may derive it from the id any more;
  `ReleasePipelineRuns` matches a QA run's branch against the stored column.
- **Every door taking `{requestId}` accepts either id**, the qualified one in any case.
  `ReleaseRequests.resolveId` is the one place it is read; each route calls it first.
- **DTO and events.** `ReleaseRequestDto` carries `qualifiedId` and `supersededByQualifiedId`.
  `ReleaseRequestChanged`, `ReleaseRequestStateChanged` and `SCMRelease` carry
  `releaseRequestQualifiedId` beside `releaseRequestId`; `ReleaseRequestStateChanged` also carries
  `backingBranch`. The automations trigger to qits-maintenance sends `backingBranch` and
  `qualifiedId` in its body; the uuid stays in the path.
- **Texts use the qualified id**: the fold commit subject (`Release request <qualifiedId>: …`), the
  tag fallback, supersession, refusal sentences, ticket threads and the MAINTENANCE ticket body.

## Moving one source to the next request (qits-1665)

`POST /projects/api/repositories/{repoId}/release-requests/{requestId}/sources/move`
(`moveReleaseRequestSource`), body `{branch, reason}`, answers `{from, to}`, both
`ReleaseRequestDto`. For a source that alone holds a shared request back — a conflict, a red check,
a branch not ready — instead of force-pushing it back to main (forbidden by the flow), withdrawing
every other source with it, or holding them all and the queue behind them.

- **`ReleaseRequests.moveSource`, one transaction under the Repository row lock** `ask`/`join`
  take: the source row leaves the request; a row of the same branch keeping its `priority`,
  `added_by`, `added_at`, `feature`, `label` and `causation_id` (`explicit_join` false — an
  ordinary member, counted by `featureCountOf`) goes onto the request queued behind it, minted with
  `mint(..., queuedBehind)` when there is none (main alone, then the branch; its participant is the
  branch's author, never the mover); `BranchDeliveries.moved` writes MOVED, so `qits wait branch`
  follows the branch and `BranchDeliveryNotices` tells its owner `fyi: your <branch> moved from …
  to …`; the move is recorded in `release_request_source_move` (V71). After the commit: the event,
  then `remerge(from, "<branch> moved to <qid> by <actor>: <reason>")`, which re-arms it to
  PENDING like any refold (approvals and waivers are keyed by the fold). The queued request folds
  once `activateQueuedBehind` or the sweep activates it.
- **Refusals**: blank reason 400; unknown request or a branch it does not name 404; 409 when the
  request is not `UNRELEASED` (`requireOpenForChange`), is itself queued, the branch is the default
  branch or a released tag (implicit or stored `RELEASED_TAG`), or it is the only branch besides
  the default one (the message points at withdraw).
- **Who**: `qits:admin`, `qits:admin-agent`, `qits:system` any source; `qits:desk-admin` any
  source of its own project (`requireDeskProject`), checked by role before the bound-agent check
  and never `refuseDesk`'d; any other `qits:agent` bound (`requireAgentRequest`) and only a branch
  its `git_refs` cover, else 403.
- **Wire**: `ReleaseRequestDto.sourceMoves` (additive, never null) lists the moves into or out of
  the request, oldest first — `{branch, fromQualifiedId, toQualifiedId, movedBy, reason, movedAt}`
  — read with one query per page plus one for the qualified ids.

## Holding a request's deploy (qits-2268)

`PUT /projects/api/repositories/{repoId}/release-requests/{requestId}/deploy-hold`
(`setReleaseRequestDeployHold`), body `{"hold": true|false}`, answers `{request}`
(`ReleaseRequestDto`). With the hold on, the release tags and publishes as ever and the deployment
request qits-deployments opens for it waits until somebody approves it there (`qits deployments
requests approve --request <id>`).

- **Columns** (V78): `release_request.deploy_hold` (false), `deploy_hold_by`, `deploy_hold_at` —
  who last switched it and when, **off as well as on**. On the DTO: `deployHold`, `deployHoldBy`,
  `deployHoldAt`. Only `mint` creates a row, so a successor, a queued request and a moved source's
  next request start off; a refold is the same row and keeps it.
- **Door** (`ReleaseRequests.setDeployHold`): PENDING, READY, REJECTED, CONFLICTED, else 409
  ("… a deploy hold must be set before the request releases."); a missing `hold` 400; idempotent
  (the same value changes nothing, by/at included); no refold, no state move, no event. Roles
  `qits:admin`, `qits:admin-agent`, `qits:desk-admin`, `qits:desk`, `qits:agent`, **unbound**
  (owner ruling: every agent and every person); `qits:system` 403. Actor: the caller's principal.
- **Wire**: `SCMRelease.deployHold` (the tenth payload field) is `true` when the row is held at
  release time and absent otherwise; qits-ci forwards it on `SoftwareRelease`. A DEPLOY rerun
  re-posts `releaseRequestQualifiedId` always and `deployHold: true` only when held.
- **Reads**: `DeploymentRollbackGate` reads a held newest deployment request (`deployHold` true, or
  absent with `gateDetail` starting `held for manual approval`, while `qualityGate` is UNMET and
  `gateSettledAt` null — `DeploymentRequestView.held`) as PENDING, `Deploy of <version> held for
  approval: qits deployments requests approve --request <id>`, until it goes live.
  `RequestStalledSource` raises no RELEASED stall for a held request published and not live.
- **Reason** (qits-2806, V83): the body may carry `reason`, one line of at most 120 characters
  (`ReleaseRequests.deployHoldReason`: stripped, blank is none, a line break or control character or
  a longer one is a 400). It is written into `deploy_hold_reason` with by/at on every switch, off
  included, so it is always the last switch's (null when that gave none); `deployHoldReason` on the
  DTO. The same hold with no reason is still the no-op; the same hold with a different reason records
  it, with by/at. It does not ride `SCMRelease`: its one reader is qits-deployments' hold issue
  (qits-2803), which reads the request when it files the issue and quotes the reason there.
- **Contracts**: state `a release request whose deploy is held` records `getReleaseRequest` and the
  PUT with `{"hold":false}`; `a release request awaiting approval` records it with `{"hold":true}`
  and a reason. `a release request whose deploy is held` and `a released request whose deploy is
  held for a ticket` both carry a reason.

## Declining a held deploy (qits-2271)

A held deployment request can be declined at qits-deployments (`qits deployments requests decline
--request <id> [--note …]`). The RELEASED request it belongs to then ends **WITHDRAWN**, and its tag
never ships — not on its own and not inside a successor that folded it in.

- **One method, two callers**: `ReleaseFinalization.onDeployDeclined(releaseRequest, version,
  declinedBy, note, deploymentRequestId)` → `ReleaseRequests.endDeclined`. Called by
  `bus/DeploymentRequestDeclinedListener` (signature `DeploymentRequestDeclined`, local payload
  record, consumer `projects-deployment-request-declined`, head of log; poison WARNs and settles)
  and by `reconcileDeployments` when the newest deployment request of a waiting release reads
  `declinedAt` (the note read off `gateDetail`, `declined by <who>: <note>`). Idempotent: it acts only
  on a RELEASED request whose tag has not merged and whose version matches; anything else logs.
- **The end**, one transaction under the repository row lock: RELEASED → WITHDRAWN,
  `retryable=false`, detail `Deploy of <v> declined by <who> (deployment request <id>): <note>`;
  `released_tag_pending_merge.declined_at` (V79) stamped and **never `merged_at`**, so the git tag
  stays on the host (`TagCollector` keeps every unmerged tag) as the only copy of the work; the
  branches the tag released or failed WITHDRAWN (`BranchDeliveries.withdrawnAfterTag`, a ledger walk
  like `live`). After the commit, `withdraw`'s bookkeeping: automations note forgotten, QA runs
  cancelled, gate ticket closed `Ending.WITHDRAWN`, `activateQueuedBehind`, and every unreleased
  request of the repository re-folded (`remergeOpenOf`, `settleTagsOnMain`'s path), because the
  active one folded the declined tag in.
- **A declined tag leaves every fold and every owed read**: `listPending` (the implicit sources),
  `listOwedMerges`, `listUngated`, `listAwaitingDeployment`, and `ReleaseFinalization`'s own
  in-flight filters and `correlate`. `releasedSiblingsOf` skips a declined sibling (stamped, or read
  declined at qits-deployments) as neither in flight nor red, so it never holds a successor and is
  never made OBSOLETE.
- **Reads**: `DeploymentRollbackGate` is FAILED, `Deploy of <v> declined by <who>` on a single read
  whose newest request is declined, `Deploy of <v> declined` on a list read of a stamped row.
  `HttpDeploymentRequests` maps `declinedBy`/`declinedAt` (`DeploymentRequestView.declined`).
- **`withdraw` still refuses RELEASED**; a DEPLOY rerun of a request that is not RELEASED is a 409
  (`rerunDeployPhase`), so a declined version is never re-announced. Reshipping is a new push of a
  branch made from the declined tag.

## Release request gates

A release request releases only once every gate its repository configures has passed.
`ReleaseGates.resolve` reads the gate set from the repository's `main` — never from the fold under
review, so a change cannot loosen the rules it is judged by — and holds the request open, not
released, while any configured gate is unmet. One file at `main` turns on each gate:

| file at `main` | gate |
| --- | --- |
| `.config/qits/release.yml` declaring a QA pipeline — an `archetype:`, **or** a non-empty `release-request:` slot of the repository's own | CI — a `BuildSuccessful` for the fold. qits-ci composes the QA pipeline from the wrapper's `release-archetypes/*.yml`, or from the repository's own slot when it declares one, and its verdict gates the same way a hand-written recipe's used to (fixed 2026-09-13: this repository used to read only the recipe, so a migrated repository released before its QA run even started; the recipe reading itself went on 2026-09-18 when the last of those files left the estate; **2026-09-22**: only the `archetype:` key was read, so a repository that inlines its slots got no gate at all — see below) |
| `.config/qits/deployments.yml` | deployment — the release is not finished until the deployment is live |
| `.config/qits/release-requests.yml` with `manual-review: true` | approval — a person's yes |

**Two content rules require approval whatever `main` configures**, both `ApprovalPolicy`'s and
both re-derived at the request's current fold on every ask (a refold that drops the cause drops the
requirement; a decision counts only at the sha it judged): the fold **changes `.config/qits/`**
(detail `changes .config/qits/: <paths>`, diffed against the newest release tag not containing the
fold), and the fold **adds nothing to `main`** (qits-760, detail `no changes against main: the fold
adds nothing to main`, read as `git diff main...<mergedSha>` being empty). The second exists because
a request whose branches carry nothing fast-forwards onto `main`'s head — a commit the last release
already tagged and built — so the CI gate was vouched at once by that old run and the request could
release before its own QA run existed (qits-edge-service, request 44385ca2). A `maintenance/*` bump is
never held by it: qits-maintenance opens a request only for a branch ahead of `main`. An unreadable
read of either fails closed into approval.

**The estate wrapper's empty fold never reaches QA** (qits-1273). On the wrapper alone,
`ReleaseRequests.evaluate` asks `ApprovalPolicy.knownToAddNothingToMain` once the automations pass
and before QA is stamped: a fold that adds nothing is `main`'s head, and QA plus an approval used to
build and tag it a second time (qits-qits-rr-146, rr-148). While another repository of the project
has a request in `OPEN`, or one finalized within `MEMBER_FINALIZED_GRACE` (10 min, the window before
qits-maintenance's estate-pins re-plan lands), the request is held PENDING as the vessel for those
pins ("The fold adds nothing to main; waiting for member releases …"). With none it is WITHDRAWN
(`EMPTY_WRAPPER_WITHDRAWN`) with `withdraw`'s side effects, and its named sources are handed to
cleanup through `ReleasedBranchWorkspaces` with `withdrawn` for a version. A read that fails goes on
as before. `PhaseAdvance` still asks for the wrapper on every VERIFIED move (qits-1224): only
estate-pins' verdict at the request knows whether a just-finalized member's pin is still owed, and
a request that turns out empty is withdrawn here before any build. Ordinary repositories keep
qits-760.

**A repository configuring none of these releases at once**, which is not the same as unreviewed:
pressing release is still a person's act. **A configuration this service could not read is never
treated as "none"** — every failed read holds the request rather than releasing it ungated. See
`ReleaseGates`' javadoc for the full rule, including why an unparseable `release.yml` (or one naming
an archetype whose composed pipeline this service does not itself verify) holds the CI gate rather
than dropping it.

**Displays and decisions read the gate set differently** (qits-1203). `ReleaseGates.resolve` — fresh
within `qits.projects.release-requests.gate-freshness-ms` (30 s), else a synchronous tree read at
qits-githost — is the only read anything that *decides* may use: the executor, gating, finalization,
the approval question asked for a release. The release-request list and single reads use
`ReleaseGates.forDisplay` instead. Both reads load every row inside one short transaction
(`ReleaseRequests.loadPage`/`loadOne`) and render after it has closed (`render`) — a page used to hold
a connection through every gate read and fold diff and took 4.5–5.5 s.

**And since qits-1201 the list reads the database only — no git process, no mirror fetch, no
git-host call, not even on a cold process or right after `main` moved.** qits-1203 had remembered
both answers in memory, but a miss was still read on the page's own thread, every restart and every
`onMainMoved` emptied the memory, and N pages arriving together each redid the same folds (queued on
`RepoMirror`'s fetch lock). Now both answers are **stored** (V44) and written by background work:

- **The gate set, per repository**, in `release_gate_set` (`entity/StoredGateSet`; JSON built as a
  Jackson tree, so nothing needs registering for the native image). Every known read is stored —
  `resolve`'s miss and the background refresh, off the caller's thread. `loadPage` loads the page's
  sets in one query; `forDisplay` answers from memory or the store, and a repository whose set is
  missing, older than the freshness window or read before main last moved is shown from what is
  there (`GateSet.unknown("…not been read yet")` if nothing) while **one** background refresh per
  repository runs. `onMainMoved` → `ReleaseGates.mainMoved` forgets and re-reads in the background.
- **The approval question's content half, per request**, in `release_request.approval_content_reasons`
  (a JSON array) for the fold named by `approval_content_fold`. `control/ApprovalContentRecorder`
  (which replaced `DisplayApprovals`) runs `ApprovalPolicy.readContent` on its own pool, **single
  flight per `(repoId, mergedSha)`**, and writes in its own transaction only onto rows still at that
  sha, and only a complete reading. Triggers: a fold landing (`remerge`, after its transaction), a
  main move (every fold still before its tag is re-read; the stored reasons show until rewritten),
  and a list meeting a row whose stored fold is not its current one — shown as "the changes of this
  fold have not been read yet", i.e. approval required, failing closed until the reading lands. The
  entity maps both columns read-only so no other flush writes an older value back.

Decisions keep `ApprovalPolicy.requirementsFor` and `resolve`, reading afresh; nothing that decides
reads either stored value. **The suite renders synchronously** —
`qits.projects.release-requests.display-reads-synchronously=true` in the test properties, beside a
freshness of `0` — because its tests rewrite main or rescript `RecordingFoldChanges` for the same sha
and list right after: there every open fold and every repository without a fresh set is read on the
page's thread, and nothing is read in the background. A deployment never sets it.
`ReleaseRequestListGateReadsTest` flips it off on the two beans to test the deployed path.

**Naming an archetype is not the only way to be composed** (2026-09-22). The CI gate's predicate
asked for `archetype:` alone, on the reasoning that a `release.yml` declaring only `artifacts:` or
`userflows:` composes nothing at qits-ci. A repository may instead **inline** its slots, and qits-ci
honours that ahead of any archetype — `CiReleaseComposer.choose` takes the repository's own slot list
outright when it is present, archetype or not. So such a repository is composed a QA run and had no
gate for it: measured three times on `qits-landing-app` (the one repository of 49 on the estate with
slots and no archetype), each request went `READY` within a second of creation, the tag was cut and
the backing `release/…` branch deleted, and the composed run then died with `CLONE_FAILED` on the
branch the release had just removed — its QA steps never ran once.
`ReleaseArchetypeParser.declaresQaPipeline` is the predicate now: an `archetype:` **or** a non-empty
`release-request:`. It is still **presence only** — a `release-request:` that is blank, `[]` or `{}`
declares nothing and is no gate — because this service must not become a second reader of qits-ci's
slot schema.

**Every fold is rebuilt from the sources, never made onto the previous fold** (user decision
2026-10-09). `ReleaseRequests.fold` asks qits-githost's merge door with `rebuild: true`: the
backing branch's old tip is no head, the fold is built from the request's sources alone and
the stored backing branch is moved onto it with a lease (a concurrent move is `ref-moved`, which the sweep
folds again). Before, each moved source added one two-parent merge onto the previous fold —
request dd113f4c (qits-workspaces-service) carried 23 of them and 51 commits on
`main..<backing branch>` — and a force-pushed source kept its old commits in the fold. The guarantees
a consumer may rely on:

- `main..<backing branch>` is the sources' own commits plus at most one merge commit.
- **That merge's parents are the effective sources in source order**: `main`, the named branches in
  the order they were added (`addedAt`, then name), then the released tags still pending, oldest
  first. A source another source contains is left out (the git host's `skipped`); with one source
  left there is no merge commit and the branch points at that source's tip.
- Same parents in the same order is `unchanged`: no new commit, no re-arm, no cancelled run.
- **A refold need not descend from the fold before it.** Nothing here assumes it: the gates,
  approvals and waivers are keyed on `mergedSha`, `FoldChanges.pathsBetween` is a tree diff, the
  diff base is the newest release tag, and a moved fold cancels the request's runs as before.
- **A fold naming a source the git host does not have REJECTS** (qits-1221). The merge door's
  `404 {"error":"no-such-source","detail":<ref>}` is `BackingBranchMerger.Result.MISSING_SOURCE`;
  the request moves to `REJECTED` with `rejecting_gate = fold` (`gate/FoldFailure.KIND`),
  `retryable` false, no unattended-gate ticket and `detail` "The sources could not be folded: <ref>
  does not exist on the git host"; every applying gate that has not itself FAILED reads FAILED with
  that sentence, in `qualityGates[]`, `gates[]` and the pipeline alike. The sweep neither re-folds
  nor re-reads it; a push of the missing branch re-folds it, and the fold that lands lifts it (a
  reopen at the same sha, a re-arm at a new one). **Not while the source is fresh** (qits-1751): a
  source whose `addedAt` is inside `qits.projects.release-requests.missing-source-grace` (PT2M; PT0S
  in the suite's properties) is a push on its way — no move, no FOLD step, `detail` "The sources
  could not be folded yet: <ref> is not on the git host; waiting for its push", and a re-fold owed
  under the reason prefix `ReleaseRequests.AWAITING_PUSH`, which the sweep pays even over a fold in
  flight; past the grace the knock rejects as above. Every other failure to fold — a timeout, a 5xx,
  any other 404, `ref-moved`, no address — is still `UNREACHABLE`: the state stays where it was and
  the sweep folds again.

**Release and withdrawal both ask qits-ci to cancel the request's queued or running runs**, best
effort and never able to fail the release or the withdrawal itself (`ReleaseRequests.cancel`) — so a
run still building a branch the release just deleted, or a branch a withdrawal just dropped, cannot
land a stray verdict later.

**A release request stays open until the release is FINALIZED** (ticket b27384a3, done). RELEASED is
an *open* state: the tag is cut and what it released has still to publish, to deploy and to reach
`main`. The path past the tag is two more gates, and both are read from the **released tag's own
tree** rather than from `main` — the pipeline that must go green is the one the released commit
declared, which is `ReleaseFinalization.deployability`'s reasoning applied twice:

| file at the released tag | gate |
| --- | --- |
| a `release.yml` **qits-ci says it runs a release for** | publish — the tag's own release run must be green |
| `.config/qits/deployments.yml` | deployment — a `DeploymentActive` for the released version |

**The publish gate's membership is qits-ci's answer and not this service's** (2026-09-16). It used
to be "the `release.yml` names an `archetype:`", the same presence rule `ReleaseGates` applies for
the CI gate — and that is wrong here, because the CI gate's slot is `release-request:` (every
archetype declares one) while the publish gate's is `release:`, which `spa-frontend` and `cli`
deliberately declare *not*: an SPA publishes nothing, the consuming service carries it as a submodule
and builds the bundle into its own image. So every such release stamped a PENDING publish gate no run
would ever answer and its `main` stopped moving (qits-observability-frontend, found stuck in
RELEASED). The answer is unreachable from here — the archetype is at the **wrapper's** `main` and a
repository's own file may override the slot wholesale — so `control/PublishRuns` asks the composer:
`GET /ci/api/repositories/{repoId}/release-phase?rev=refs/tags/<version>`. Three rules ride with it:
**"could not ask" is never `false`** (unset `ci-url`, unreachable, 503, unreadable body all leave the
tag UNGATED for the next sweep, because a wrong `main` cannot be taken back); **a stale
`publish_state` is cleared** when the answer is "no run", which is what heals the stuck rows without
database surgery, since `gateReport` reads the gate's very existence off that column; and **no
timeout ever passes the gate** — a publish that never reports holds `main` for ever and is made
*audible* instead, one ERROR and a sentence on `publish_detail` per
`qits.projects.release-requests.publish-gate-patience` (1h) window — an ERROR since qits-3655, so
qits-observability opens an issue, and the logged line names the request's qualified id and what
the sweep did about a missing publish run.

**A publish run that was never started is asked for** (qits-3655). qits-deployments-service-rr-311
released while qits-ci missed its `SCMRelease`, so no publish run existed and the gate sat PENDING
for 90 minutes until a person ran `qits release-request rerun --phase PUBLISH`. Now the finalization
sweep — the sweep only, outside every transaction — asks that door itself where the gate is PENDING,
the release is publish-gated (the same `PublishRuns` answer that stamped the gate), the run mirror
holds **no** `RELEASE` run of the request in any status, and `released_at` is older than
`qits.projects.release-requests.publish-run-grace` (PT5M; non-positive turns it off). The ask is
`PipelinePhaseReruns.askMissingPublish` — the rerun body plus `"onlyIfMissing": true`, on which
qits-ci replays the recorded release (idempotent) and answers 409 wherever any publish run exists,
so an automatic caller can never retry a red run. `MissingPublishRun` is the pure decision; the
window last asked (elapsed quantized by the grace) and the last answer are in memory per row, so a
restart may ask once more. It never throws out of the sweep and changes no row or gate; one INFO
per ask names the request, the tag and qits-ci's answer, and the overdue ERROR quotes it.

`ReleaseFinalization.advance` is the whole state machine and the only writer of `merge_requested_at`:
one tree listing, both gates, and the merge to `main` when every configured one has passed.
`ReleaseRequests.onMainMoved` — main found to contain the tag — is what moves the request to
`FINALIZED` and cancels whatever is still queued for it. Three consequences worth stating:

- **A red publish verdict never moves the request out of RELEASED.** The tag cannot be un-cut, so it
  is a failed gate on an open request — the run id is on `released_tag_pending_merge` and the fix is
  `qits ci retry`, whose green verdict finalizes.
- **`onReleased` finalizes only what nothing else will ever finalize** — a released tree declaring
  *neither* gate. It used to finalize every non-deployable at the tag, which shipped SPAs whose
  publish run had not started.
- **A new request WAITS behind a release in flight and OBSOLETES only a red one (qits-1471).**
  Finalization is the green light, not the tag. The successor folds the earlier tag in either way;
  while the earlier request is RELEASED and not red it is left alone, and the successor runs every
  gate and then stays PENDING with `detail` "Waiting for `<qualifiedId>` (`<version>`) to finalize"
  until the earlier tag reaches `main` (`settleTagsOnMain` re-folds and re-evaluates it; the sweep
  re-asks too). **Red** is `publish_state = FAILED`, a recorded `deployment_failed_at`, or the
  newest `DeploymentRequests.forRelease` status being `ROLLED_BACK` or folding to FAILED
  (`ReleasePipelineAssembler.deploymentStateOf`, whose ROLLED_BACK → CANCELLED fold stays for the
  pipeline panel) with no `deployment_active_at` — unreadable, unported or no DEPLOYMENT gate at
  `main` all count as in flight. A red one is made `OBSOLETE` by `ReleaseRequests.obsolete` — at create, or by
  `supersedeRedSiblings` when the successor releases — with `superseded_by`, its QA runs cancelled
  and its owed merge abandoned. `ReleaseRequests.releasedSiblingsOf` is the one predicate. It
  cannot fight convergence: every convergence read is over `ReleaseRequestRepository.UNRELEASED`
  and this is over `RELEASED`, two disjoint sets.

`OPEN` (what a listing answers) and `UNRELEASED` (what may still be folded, added to or approved) are
two different constants now, and mixing them up is the defect to watch for.

### Approval requirements and roles (epic qits-1038)

**A request has a list of approval requirements, not one yes/no.** `ApprovalPolicy` gathers every
`control/approval/ApprovalRequirementSource` bean (`Instance<…>`, by `order()`) and answers
`List<ApprovalRequirement>` — `{id, reason, admits, excludesAuthors, detail}`. A new kind is one
bean; the gate, the doors, the DTO and the event read the list. Sources today: `manual-review`
(configuration, `person`), `config-directory` (the fold changes `.config/qits/`, `person`, and the
delivery desk where the project lists it, qits-1560; also what an unreadable fold fails closed
into, which stays a person's), `artifact-declarations` (the fold's only `.config/qits/`
change is `release.yml` declaring `artifacts:` entries of type maven/npm/oci/docker/docs or the
`contracts:` block — `person` or `agent`; `ReleaseDeclarations` is the rule), `no-changes`
(qits-760, `person`, and the delivery desk where the project lists it, qits-1568),
`automation:<kind>` (qits-1046, below) and `contract:<slug>` (qits-1291, below). A content
source reads the fold through `ApprovalSubject`, lazily and once; a
failed read throws `FoldUnreadable` and becomes a person-only requirement. Settled requests read no
git: `manual-review` from configuration, else one satisfied `recorded` requirement with the recorded
approval's roles. The display path stores the content requirements as JSON objects in
`approval_content_reasons` (`StoredRequirements`); the older string array reads as "not read yet".

- **Roles** (`ApprovalRole`): `person`, `agent` (the request's own project), `agent@<slug>`. An
  approval row records the roles held in `approver_roles` (V47, backfilled `person`), relative to
  the request. `ApprovalStanding` is the one matcher: each approver's newest row at the fold counts;
  satisfied = an APPROVED row holding an admitted role (and not an excluded author — authors are
  `ReleaseRequestSource.addedBy`); declined = a DECLINED row by an approver who qualified for a
  requirement, lifted by a re-fold or the same approver approving.
- **Doors**: approve/decline admit `qits:agent` at the filter; `security/ApproverCheck` proves the
  roles (PersonCheck's proof = `person`; a validated idp JWT with `qits:agent`, `context_kind`
  `workspace`/`workspace-admin`, no `clients/…` group but its own `clients/<sub>` — qits-idp mints
  that self-role into every client token — and a `project` claim = `agent` of that project, named
  by its principal as `addedBy` records it, with `sub` as an alias for the author check; headers
  prove nothing). The domain decides eligibility: approve 409 when
  nothing is open, 403 when the caller qualifies for no open requirement; decline 409 when the fold
  has none, 403 when the caller qualifies for none; the 403 names each requirement and its roles.
  `GET …/{requestId}/approval-eligibility` answers `{viewer, heldRoles, eligibleRequirementIds}`.
- **The delivery desk** (epic qits-1440, qits-1498): role `desk` / `desk@<slug>`
  (`ApprovalRole.Kind.DESK`, project-scoped like `agent`). `ApproverCheck` gives a validated idp JWT
  with `qits:agent` **and** `qits:desk`, `context_kind` `desk-delivery`, no `clients/…` group but its
  own and a `project` claim `desk` of that project and nothing else (not `agent`, never `person`;
  qits-1596 kept it so — `approves` is the owner's control), named by its `sub`. It decides only
  its own project's requests: another project's desk is a 403 on approve and decline before
  anything is read, and its approval-eligibility lists nothing
  (`ReleaseRequests.requireOwnProjectOfDesk`).
  No source admits it: `ApprovalPolicy.admitDesk`, once after the sources answer, adds `desk` to a
  requirement the project's `front_desk.delivery.approves` admits (`ApprovalPolicy.deskAdmissible`),
  intersected with `DeliverySettings.APPROVABLE` (`manual-review`, `artifact-declarations`,
  `config-directory`, `no-changes`, `automation`, `contract`). `manual-review`,
  `artifact-declarations` and (qits-1568) `no-changes` name the requirement of that id;
  since qits-1560 `config-directory` names the requirement of that id **only where its reason is
  `ConfigDirectorySource.REASON`** (`changes .config/qits/`) — the fail-closed readings that reuse
  the id (an unreadable fold, `FoldUnreadable`; a fold not read yet,
  `ApprovalContentRecorder.notYetRead()`) stay a person's whatever the list holds; since qits-1517
  `automation` admits it to every `automation:<kind>` requirement that admits more than a person (the
  fail-closed `automation:catalogue` and unreadable-kind readings stay a person's), and `contract` to
  every `contract:<slug>` whose consumer project is the request's own (which `ContractChangeSource`
  never opens today: a same-project consumer adds nothing). `recorded` never admits it. When a
  desk approves a requirement through `desk`, `control/DeskApprovalPolicy` holds it to the owner's
  rule, each refusal a 403 naming
  the rule (`manual-review-verified` — for `manual-review`, then for a desk-admitted `no-changes` —
  `artifact-declarations` or `member-ci-green`, picked in that order, so `no-changes` never falls to
  the looser `member-ci-green`): its own project only; every gate the
  request's read reports before `approval` (order 300) PASSED; for `manual-review` every branch
  source but main is `maintenance/*` or a `ticket/`, `epic/`, `task/<qid>` branch of the project
  (`control/approval/BranchWorkItems` → `entitieshost/EntityBranchWorkItems`) whose item is
  VERIFYING, VERIFIED or DONE (VERIFYING since qits-1560, so a verify probe ships; the rule keeps
  its id) — on the wrapper IMPLEMENTING or later (qits-1661: an agent files wrapper requests as
  steps of its work and waits for them, so waiting for VERIFIED deadlocks); off the wrapper an
  IMPLEMENTING or IMPLEMENTED item is admitted too once its branch is LIVE everywhere else (qits-1969:
  every row `BranchDeliveryRepository.stepsOf` counts but the request's own repository's is LIVE, or
  none is — `standingsExcept`, ranked by `BranchDeliveries.everywhere`; an agent shipping a skill to
  `qits-agent-config` waits for it to go LIVE, so waiting for VERIFYING deadlocked), the refusal
  naming the first repository and step that holds it back; for a desk-admitted `no-changes` (qits-1568) at least one such branch names a work item
  too — a main-only or maintenance/*-only request that adds nothing has no work to resolve and stays
  the owner's (qits-maintenance's `BumpDispatcher.openMainOnly` holds `no-changes` transiently until
  its pre-run commits the branch); and for an admitted `automation:*`/`contract:*`
  (`member-ci-green`, qits-1517) or
  `config-directory` (qits-1560; on the wrapper `manual-review` is always present and wins) the
  repository is not the wrapper (`PROJECT` archetype) and every such branch's item is IMPLEMENTING,
  IMPLEMENTED, VERIFYING, VERIFIED or DONE — read, since qits-2827, with
  `BranchWorkItems.releaseItemOf` rather than `workItemOf`, so an `external/<qualified id>` branch
  (an outside contributor's push) may name the item under `member-ci-green` too; `manual-review`
  keeps reading `workItemOf` alone and still refuses one. The note is recorded as `delivery desk, rule <rule>: <note or ->`. A desk's decline is a
  403 "The delivery desk does not decline; it files an issue for the owner." Holding no
  `agent` role, the desk cannot approve or decline an unlisted `artifact-declarations` as an agent.
- **Wire**: `ReleaseRequestDto.approvalRequirements` (`{id, reason, admits, excludesAuthors,
  detail, satisfied, satisfiedBy}`), the old approval fields derived from it; `GET …/approvals` rows
  carry `roles`.
- **Event** `ApprovalRequirementChanged` (`OPEN`/`SATISFIED`/`DECLINED`/`VOID`), via
  `control/ApprovalNotices` → `ApprovalRequirementAnnouncer` → `bus/ApprovalRequirementChangedAnnouncer`,
  after the commit, once per (request, fold, requirement, state) by `release_request_approval_notice`.
  OPEN is recorded when `evaluate` reaches the approval gate; a door's decision moves only what is
  already announced; every evaluation voids what an older fold announced. An OPEN also comments on
  the work item a `ticket/<qid>`/`epic/<qid>` source names (`entitieshost/WorkItemApprovalComments`).
- **Contract changes** (`ContractChangeSource`, qits-1291): the fold changes a path under
  `golden-masters/` (against the newest release tag, like every content source). The fold's own
  `.config/qits/release.yml` `contracts.application` names the packages
  (`eu.wohlben.qits:<app>-golden-masters`, `@qits/<app without qits->-golden-masters`; no
  application, no contract). qits-maintenance is asked through `control/DownstreamPins` →
  `maintenancehost/HttpDownstreamPins` — `GET /maintenance/api/repositories/{repoId}/downstream`,
  then `GET /maintenance/api/repositories/{name}` for each depth-1 entry's `pins[]`, because the
  closure also names the providers that pin this repository's consumer pacts. Same address and
  credential as `HttpDownstreamComponents`. A consumer's project is its row (the closure's
  `catalogId`, else the one project knowing the name). One `contract:<slug>` per other project,
  admitting `person` and `agent@<slug>`, excluding authors; the reason names the pinning
  repositories, the detail up to 20 paths. Same-project consumers add nothing. Every failure to
  tell (no address, unreachable, a consumer's pins unread, no project) is a WARN and no
  requirement, never fail-closed.
- **Automation content** (`AutomationContentSource`, qits-1046): qits-maintenance's kinds catalogue
  (`control/AutomationKinds` → `maintenancehost/HttpAutomationKinds`, `GET
  /maintenance/api/automations/kinds` → `{kinds: [{kind, label, committablePaths, approvalRoles}]}`,
  same address and credential as `HttpDownstreamPins`) says which paths each release-request
  automation commits and which roles a fold it wrote into needs; this service keeps no kind table.
  For each kind with roles, a changed path of the fold (gitlinks skipped, a rename by either path,
  the same base as every content source) matching one of its `committablePaths` opens
  `automation:<kind>`, reason `<label> changed`, admitting the kind's roles as `ApprovalRole` parses
  them (`screenshot-baselines` and `entity-diagram`: `agent`, `person`), not excluding authors, the
  detail up to 20 matching paths. A kind with no roles (`dependency-bump`, `estate-pins`) adds
  nothing. `approval/GitPathspec` matches the kinds' pathspecs: `:(glob)` with `**`, `*`, `?` (`*`
  and `?` never cross `/`, `**/` is zero or more directories, a trailing `/**` everything inside),
  and plain pathspecs as whole-segment prefixes; every other magic (`:(icase)`, `:(exclude)`, `:!`,
  `:/`, `:(attr…)`, unknown), a bracket expression and a wildcard without `:(glob)` are
  `Unsupported`. **It fails closed, unlike the contract source**: a kind whose pathspec or role word
  cannot be read opens `automation:<kind>` admitting `person` (where the fold changed anything), and
  a catalogue that is configured but cannot be read with nothing ever cached is one
  `automation:catalogue` admitting `person`, thrown as `FoldUnreadable` so the reading is incomplete
  and never stored. **The cache** is the source's: the last good answer is served unasked for 5
  minutes, then asked again, and served (WARN) for as long as qits-maintenance cannot answer.
  A blank `qits.projects.release-requests.maintenance-url` — which also turns the automations gate
  off, so no automation ran — adds nothing; the suite's `FakeAutomationKinds` answers "not
  configured" until a test scripts it.

### One class per gate (2026-10-09)

Each gate is a CDI bean implementing `control/gate/ReleaseGate`: a `kind` (`[a-z0-9-]+`), a
`label`, a `position` (`pre-run-qa`, `qa-publish`, `publish-deploy`, `deploy-finalized`), an `order`, an
`applicability` for a request and an `evaluate` that answers state, detail, named checks and a run
id. `ReleaseGateEvaluator` finds them through `Instance<ReleaseGate>`, orders them and puts them on
the wire. It is the shape of qits-maintenance's `ReleaseRequestAutomation` and of the `entities`
module's `TransitionGate`.

| class | kind | position |
| --- | --- | --- |
| `AutomationsGate` | `automations` | `pre-run-qa` |
| `UpstreamInFlightGate` | `upstream-in-flight` | `pre-run-qa` |
| `CiBuildGate` | `ci` | `qa-publish` |
| `ApprovalGate` | `approval` | `qa-publish` |
| `PublishRunGate` | `publish` | `publish-deploy` |
| `DeploymentRollbackGate` | `deployment-not-rolled-back` | `deploy-finalized` |

`FoldFailure` (`fold`) is no gate and is not discovered: it is the `rejecting_gate` of a request
whose sources could not be folded (qits-1221), and `ReleaseGateEvaluator` reports every applying
gate of such a request that has not itself FAILED as FAILED with the fold's sentence.

- **The tag reaching `main` is the finalize step, not a gate** (`mergedToMainAt`). The deployment's
  gate is "went live and not rolled back": live is `deploymentActiveAt`, rolled back is
  qits-deployments' `ROLLED_BACK` on the newest deployment request for the version. Only a
  single-request read asks qits-deployments (once for this gate, once for the deploy phase); a list
  read reports a live release PASSED and says it did not check. The deprecated `DEPLOYMENT` entry
  of `gates[]` keeps its old meaning, "reached main", through `LegacyGates`, which has no class.
- **A gate reads a `GateSubject`, it does not fetch.** `ReleaseRequests` batches the inputs per page;
  a gate that made a call would put one on every row of the busiest read.
- **The answer is generic.** `qualityGates[]` on the request carries `kind`, `label`, `position`,
  `state`, `detail`, `checks[]` (`name`, `state`, `detail`, `runId`), `runId` and `link`, so a page
  needs no code per kind. The project list carries it too, with `automations[]`, so a menu can show
  "Automations 2/3" and one pip per gate. `gates[]` and `pipeline.gates[]` (with `between`) are
  unchanged and deprecated; they carry only the five kinds `ReleaseGates.Kind` names.
  `ReleaseGateEvaluatorTest` compares every combination of inputs against the pre-refactor report.
- **The classes report; they do not move a request.** `ReleaseRequests.evaluate` and
  `ReleaseFinalization` still decide the built-ins in their own fixed order, because their interplay — no QA is asked
  for until the automations pass, so a CI verdict is read only after them — belongs to no single gate. A new gate class shows
  on the answer; making it hold a release is a change to that sweep.
- **`ReleaseGateRegistryTest` checks every discovered gate**: unique well-formed kinds, labels,
  positions, unique orders, and one class per legacy kind but `DEPLOYMENT`, in `ReleaseGates.Kind`'s
  order — which puts `AUTOMATIONS` first since qits-1133 (the count of `gates[]` entries never
  changed, only their order: the landing app's pact pins the length).

### The pre-run before QA (qits-1133)

**The release-request automations run before QA, and QA is asked for once per fold.** Before this,
`remerge` announced the fold (which starts QA in qits-ci) one line before it asked the automations,
so every automation commit re-folded the request and cancelled a running build — request fd25eb6e
started four release builds for one change. Now:

- **`remerge` refreshes the automations first**, then announces `ReleaseRequestChanged` with
  `preRun: "PENDING"` if they still have work to do at the fold. qits-ci builds nothing for PENDING
  (an absent field reads as DONE, for rollout). A fold whose pre-run is settled when it lands — no
  automation applies, or the far side answered FRESH on the spot — is not announced there at all.
- **`evaluate` asks the automations gate FIRST**, before the gate set and CI. Where it passes (every
  applicable kind FRESH, or a waiver of this fold, or none applies) and `release_request.qa_announced_sha`
  (V40) is behind `mergedSha`, the same row-locked transaction stamps it and the event goes out with
  `preRun: "DONE"` after the commit — **at most once per sha**, across sweeps, verdicts, waivers and
  restarts (the ledger is memory; the column is not). V40 backfilled the column with `merged_sha`,
  because every fold before it was already announced once. **A publish that throws gives the stamp
  back** by compare-and-set in a new transaction (`qa_announced_sha = :sha` → its previous value,
  WARN logged), so the next 30s sweep announces it again. `QitsEventBus.publish` itself never throws
  — an undelivered event goes to its durable outbox, and only an unserializable event or an outbox
  write that failed is logged and dropped — so the remaining window is a crash between the stamp's
  commit and the publish, or that silent drop: either loses one DONE (never duplicates it) until
  the sweep re-announces it (below).
- **A DONE that nothing built is announced again** (qits-3184). `release_request.qa_announced_at`
  (V85) is written with the stamp. Where the CI gate holds a fold with no verdict of its own,
  `evaluate` (`reannouncement`) announces `preRun: "DONE"` again at the same sha once
  `qits.projects.release-requests.qa-reannounce-after` (PT10M) has passed since it, and only when
  `ActiveBuilds` answers 0 for the commit — a run queued or running, or a qits-ci that cannot be
  asked, re-announces nothing. Each re-announcement restarts the interval under the row lock and is
  logged at INFO. It covers the lost-publish window above and the case that filed it: on 2026-12-04
  qits-githost-goservice-rr-2's DONE at c5ca09e was taken by a qits-ci that could not read its
  `release.yml` and settled without a run, and the qits-ci that could read it deployed 25 minutes
  later. A row stamped before V85 (null) is stamped by the first sweep that sees it waiting, not
  re-announced at once. qits-ci answers a repeated fold with its gating run (qits-1250), so a
  re-announcement starts a run only where the fold has none, or only a cancelled one.
- **A FRESH note is confirmed before QA is announced at its fold** (qits-1249). The pre-run is
  decided over two sweeps — the holding one's tail re-reads the note FRESH, the next passes on it —
  and in between qits-maintenance can open a new run at the same fold (an upstream re-plan), which
  used to get QA announced and then cancelled when its commit joined. So `evaluate`, outside the row
  lock, makes ONE status read (`AutomationRefresh.confirm`, never the trigger) where the request is
  PENDING, its note FRESH at `mergedSha`, no waiver of that fold exists and `qa_announced_sha` is
  behind it, and merges it into the note (a kind the read omits keeps its entry: fresh by plan has no
  row there). Not FRESH any more → recorded, and the request holds or rejects. An unreadable read,
  or one about another fold, leaves it FRESH. The re-run door confirms the same way.
- **A failed automation REJECTS** (qits-1199) — no DONE, `rejecting_gate = automations` (V43),
  the ledger note kept so the gate and `automations[]` still show the failure, and an unattended
  request gets its MAINTENANCE gate ticket as a red build does (qits-1561) — once no kind at the fold is still REQUESTED, RUNNING or COMMITTED (a failure beside one
  still moving holds PENDING, as UNKNOWN and no note do). A push re-arms it; a re-run that comes back
  fresh or is running again reopens it at the same fold (the sweep's REJECTED arm re-reads, and so
  does the re-run door at once); a person's waiver of the fold reopens it. None of the three reopens
  a red build or a decline. A CI verdict at a sha whose pre-run is not done answers no QA this
  request asked for and is not read; the qits-760 "red beside failed automations rejects" arm is
  gone with that.
- **Moves:** a source moving during the pre-run re-folds and restarts it (PENDING at the new sha);
  one moving during QA cancels QA (`cancel`) and restarts the pre-run rather than going straight to
  QA.
- **Except an automation's own branch, whose move under a fold in flight is OWED** (qits-1570).
  qits-maintenance commits onto `maintenance/automations/<kind>/<request>` once per member release,
  and in a release wave each commit re-folded the request, cancelled its QA and lapsed its approval
  (qits-qits-rr-190 went green five times and never released). `onBranchMoved` for a branch under
  `AutomationRefresh.AUTOMATION_BRANCHES`, while the fold is in flight (`foldInFlight`: PENDING,
  `qa_announced_sha = merged_sha`, the pre-run passed there, and no own verdict yet or a green one),
  only stamps `release_request.refold_owed_at`/`refold_owed_reason` (V53); several moves coalesce.
  It is paid (`payOwedRefold`, a remerge "an owed re-fold: …") by the evaluation that ends the
  flight — a red verdict, a decline, gate 3's interrupt — and by the sweep as the backstop; every
  fold that is made (anything but UNREACHABLE) clears it, so any other move, a join or any other
  re-fold cause pays it for free and still cancels at once. READY drops it: the release ships the
  gated fold. **Not a re-fold owed because it could not be made** (qits-1852): one the git host
  answered UNREACHABLE (`FOLD_UNREACHABLE`, qits-1850) or one waiting for a fresh source's push
  (`AWAITING_PUSH`, qits-1751) means the gated fold lacks a source the request names, so `evaluate`
  holds the request PENDING in front of READY (after every other gate, keeping the fold's sentence
  as `detail`), and `apply` moves a READY request whose re-fold fails either way back to PENDING
  owing it; the re-fold that lands re-arms it. The pre-run's note is not touched meanwhile (a FRESH
  note is never re-read once QA is announced), and a note that stops reading passed ends the
  flight, so the sweep re-folds.
- **Automation branches leave with the work they carry** (`dropAutomationSources`). An automation
  commit is parented on the fold it was made on, so its branch holds every source tip of that fold
  and folding it again would bring back work the request no longer names. They are dropped as
  sources (qits-maintenance's recut/sweep then handles the branch, and the pre-run regenerates
  from the new fold) when a person's source moves out (`moveSource`) or is deleted
  (`onBranchDeleted`) — all of them (qits-1764) — and when a push **rewrote** a person's source
  (qits-1971): `ReleaseRequestHeadListener` passes `SCMPublishCommit.oldSha` to `onBranchMoved`,
  which asks the git host whether the new head contains it (unknown, all-zero or unchanged
  `oldSha`, and a failed read, are a fast-forward); on a rewrite only the automation branches whose
  heads contain `oldSha` drop, outside any long transaction for the reads. The refold's reason
  (`a push rewrote <branch> to <sha>; dropped [...]`) shows only briefly in `detail`, which the next
  evaluation overwrites; the INFO line `a push rewrote <branch> away from <old>` is the lasting trace.
  To see it live: the request's `sources` no longer name the `maintenance/automations/*/<rr>`
  branch right after the rewriting push, the automation lands again on a new branch head whose
  parent is the new fold, and that fold does not contain the old tip.
- **The trigger to qits-maintenance carries `"accepts": ["WAITING","NOT_APPLICABLE"]`**, so the far
  side may answer a DERIVED kind `WAITING` for the SOURCE kinds (read as moving: PENDING) and a kind
  that does not apply `NOT_APPLICABLE` with its reason (holds nothing). Any other unheard-of word is a
  string the ledger reads as UNKNOWN — a hold, never a parse failure. An **attended** request also
  accepts `DEFERRED` (qits-1178): a kind QA checks instead, which a person regenerates after QA says
  stale. An **unattended** one (`isUnattended`, every participant a machine) does not (qits-1919):
  nobody would press `regenerate`, so the far side pre-runs the kind instead. It is read at each
  trigger, so a person or agent joining makes the next fold accept `DEFERRED` again.
- **On the wire** (additive): `ReleaseRequestDto.preRun = {state}` — `PENDING`, `RUNNING` (a kind
  REQUESTED, RUNNING, or COMMITTED and not yet folded), `FAILED`, `PASSED`, `WAIVED`; the automations
  list carries `WAITING` as it came; the pipeline's QA phase reads `WAITING_FOR_PRE_RUN` (no run) on a
  PENDING request (or one the automations REJECTED, qits-1199) whose pre-run is neither PASSED nor
  WAIVED, which also draws the block; the
  automations gate sits at `between = PRE_RUN_QA` / `position = pre-run-qa`, ahead of CI.
- **qits-maintenance's doors need nothing new.** A main-only request is `POST
  …/repositories/{repoId}/release-requests` with `{"branch":"main","summary":…,"priority":"LOWEST"}`
  as `qits:system` — naming the default branch makes the request's only source `main`; its pre-run
  writes the bump. Withdrawing one whose pre-run found nothing to bump is `POST
  …/release-requests/{requestId}/withdraw` with `{"reason":…}`, also `qits:system` (the class role
  list). `ReleaseRequestPreRunTest` drives both, and every behaviour above.

### Gate 3: an upstream still releasing holds QA (epic qits-897, qits-913)

**While a request upstream of this one is building, this fold does not start QA.** Upstream of R is
an open request in another repository of R's project whose downstream closure names R's repository
(`control/UpstreamRequests`); building is PENDING with a QA run QUEUED or RUNNING at its fold
(`release_pipeline_run`, `RELEASE_REQUEST`), READY, or RELEASED with `publish_state` PENDING. A
request in its pre-run, or waiting only on approval, builds nothing and holds nothing.

- **Closures are cached per repository** (`control/UpstreamClosures`,
  `qits.projects.release-requests.upstream-closure-ttl-ms`, 5 min). Every announcement's
  `downstreamOf` answer is recorded there. A deciding caller (`evaluate`) may ask
  qits-maintenance on a miss (a "could not ask" is re-asked after 30 s); a read never asks, and only
  an active candidate's closure is ever asked for.
- **`ReleaseRequests.evaluate` holds a fresh fold** after the wrapper's empty-fold check and before
  the `qa_announced_sha` stamp: `waiting(row, "Waiting for upstream releases: <qualified ids>")`.
  `preRunPending` answers true too, so the fold is announced `preRun=PENDING`; while held the
  answer's `preRun` reads PENDING and the QA phase `WAITING_FOR_PRE_RUN`. A fold with a QA verdict
  of its own (green and waiting on approval, READY) is past the gate and never touched.
- **The interrupt (qits-909): a fold already announced DONE is held too**, while it has no QA
  verdict at `mergedSha`. Under the row lock, in the same transaction, `qa_announced_sha` is set
  back to null; after the commit `cancel(..., HELD_BY_PRE_RUN_GATE)` asks qits-ci to cancel the
  request's QA runs (`QaRunCancellations.cancelQaRunsOf(repoId, requestId, reason)`, sent as
  `"reason"` in the `/ci/api/runs/cancellations` body). A cancelled run publishes no verdict, so
  the request stays PENDING, never REJECTED. With the stamp cleared it reads exactly like a fresh
  held fold (`preRun` PENDING, QA `WAITING_FOR_PRE_RUN`). When the hold clears the ordinary stamp
  arm announces `preRun=DONE` once more at the same sha. qits-ci starts a new run for it, because
  its trigger dedupes by event id and not by sha. Two evaluations racing serialise on the lock: the
  second one reads the stamp cleared and is a plain hold, so there is one cancel and later one DONE.
  An override of the upstream, the wrapper exemption and UNKNOWN apply to the interrupt as they do
  to the hold. **At most once per fold** (qits-1570): the interrupt stamps
  `release_request.qa_interrupted_sha` (V53), and an upstream building again while the re-asked QA
  runs at that same fold interrupts nothing — no cancel, the stamp left standing, and the request
  goes on to wait for its own verdict (the read never drew a hold on an announced fold anyway).
  **Held only by its interrupters** (qits-1872): the interrupt also records the ids of the upstream
  requests holding at that moment in `release_request.qa_interrupted_by` (V74, comma-separated),
  and until the fold is announced again only those hold it — the gate's detail names only them, and
  any other active upstream is a PASSED check. Held against whatever was active at each evaluation,
  a fold with many upstreams was re-announced only when all of them were idle at once, and starved
  for hours while they leapfrogged. Once none of the recorded ones holds, the stamp arm announces
  `preRun=DONE` at the same sha and the qits-1570 rule keeps that QA running. A row interrupted
  before V74 names nobody and is not held. `UpstreamInFlightGate.answer(list, request)` carries the
  rule, so the read, `preRunPending` and `evaluate` agree; a new fold is gated by every active
  upstream as before.
- **UNKNOWN never holds** (a closure that could not be read); the estate wrapper is exempt; a
  cycle in the closure holds neither side and logs one WARN per pair.
- **Re-evaluation**: the 30 s sweep is the floor. `control/DownstreamReevaluation` evaluates the
  PENDING requests of every repository in an upstream's cached closure, on a thread of its own and
  best effort, after a QA run status change (`ReleasePipelineRuns.record`), a move to READY,
  REJECTED, RELEASED or FAILED, and a `publish_state` write (`ReleaseFinalization`).
- `GateSubject.upstream` carries the facts, batched per page. `UpstreamOverride` is always null
  until qits-914 records a person's override of a pair.

### The same release read as one pipeline of three phases

**A release is one pipeline and the gates above are what stands between its phases.** Nothing in
this reading is a new fact: the same four kinds are resolved from the same files at the same revs
and answered by the same paths, and what it adds is *placement* plus the position of the runs
themselves. **A phase is a unit of work with a state and a rerun**, and exactly three things are
one — a *step* inside a run is not, and neither is any other part a run is split into, which is
part of that run and has no rerun of its own.

      |  gate      AUTOMATIONS (the pre-run)                   between = PRE_RUN_QA
    P1 . QA        a qits-ci run at <backing branch>@mergedSha
      |  gates     CI, APPROVAL                                between = QA_PUBLISH
    P2 . Publish   a qits-ci run at <version>@commitSha
      |  gate      PUBLISH                                     between = PUBLISH_DEPLOY
    P3 . Deploy    a qits-deployments deployment request
      |  gate      DEPLOYMENT                                  between = DEPLOY_FINALIZED
    -> FINALIZED

**No release-request status was added and none may be.** `RELEASED` is *mid-pipeline* and
`FINALIZED` is the end of all three, which is what the state machine already said. A phase's
position is a fact about a run and a gate's answer is a fact about a gate, so a status word
combining them would be a third answer free to disagree with both — and **a gate DELAYS rather than
fails**, so there is no "pipeline failed" for a state to name. A red phase is a failed gate on a
request that is still open.

**`SCMRelease` carries `releaseRequestId` now**, the eighth field and additive on exactly
`commitSha`'s terms: nullable, and `CanonicalJson`'s `NON_NULL` omits the key entirely when it is
absent, so a replayed event from before this change keeps its exact shape. It is **the key the
publish phase is recognised by**, and it replaces reading `release/<id>` out of `branch` —
`deleteConsumedBranches` deletes that ref in the same operation that creates the tag, so the id is
the durable half of the pair and parsing the convention off a ref that no longer resolves was never
the key. `GitHostReleaseExecutor.announce` supplies it; `EventWireReflectionTest` pins the field
list and the absent-key shape, which is the other end of qits-ci's own `ScmReleaseContractTest`.

**The two run phases are a MIRROR, in `release_pipeline_run` (V24), and they decide nothing.**
`bus/ReleasePipelineRunListener` is a **second** consumption beside `BuildStatusListener`, with its
own consumer id (`projects-release-pipeline-run`, a new watermark) — and the split is the two
events' own. That listener consumes `BuildSuccessful`/`BuildFailed`, on which qits-ci announces
**terminal runs only**, which is exactly what makes every row of the build-status ledger a genuine
verdict; this one consumes `BuildStatusChanged`, which is exhaustive over the run's own row, and
`QUEUED`/`RUNNING` are precisely the states a live pipeline view is about. So the two want opposite
halves of one run and neither event could have been widened into the other. **`BuildStatusListener`
deliberately ignores the `phase` word** rather than storing it: binding it there would put one fact
in two tables with two writers, and nothing about a verdict *about a commit* changes because of it.

Four rules ride with the mirror:

- **The correlation is derived and it is not a guess.** A `releaseRequestId` on the payload wins if
  qits-ci ever carries one; otherwise a `RELEASE_REQUEST` run is matched by the exact inverse of
  `ReleaseRequest.backingBranchOf` (the id is literally in the branch name), and a `RELEASE` run by
  `released_tag_pending_merge` on `(repoId, tagName)` — the identical join
  `ReleaseFinalization.onPublishVerdict` makes for the publish gate, reused so the phase row and the
  gate can never disagree about which request a run belongs to. **A run correlating to nothing is
  dropped quietly**: that is every ordinary build on the platform.
- **Keyed on the run, not on `(request, phase)`**, because a phase can be re-run and collapsing the
  runs in the schema would bake "the newest wins" into storage. The fold is the DTO's.
- **`updated_at` is the frame's own `occurredAt` and it is the ordering fact.** A frame that is not
  *strictly* newer than the row is a silent no-op, which is the whole of the convergence guarantee:
  a catch-up page cannot walk a terminal run back into `RUNNING`.
- **`phase` holds qits-ci's word** (`RELEASE_REQUEST`, `RELEASE`) and never the reader's (`QA`,
  `PUBLISH`). The translation is `ReleasePipelineAssembler`'s, at the read, so a word this service
  has never been taught is stored honestly and simply not drawn.

**The block is `ReleaseRequestDto.pipeline`, and it is NULL where there is nothing to draw.** There
is no backfill and none is possible — qits-ci began carrying the phase word on 2026-09-16 and
nothing here records which historical run was which half of which release — so a request open
across the cutover answers an **absent** block and its flat `gates` list renders exactly as it did.
Absent is not empty: an empty block would claim the pipeline is known and has no phases. The flat
list and the placed one come out of **one** evaluation (`ReleaseRequests.GateView`), which is why
the placement lives in `gateReport` rather than in a second reader — two readings of one gate that
shared no computation would be free to disagree, and a caller finding them disagree has found a bug.

**Phase 3 is read live and it is the one phase over the network.** `control/DeploymentRequests` →
`deploymenthost/HttpDeploymentRequests` asks qits-deployments' existing
`GET /deployments/api/deployment-requests?repoId=&version=`; **nothing was added over
there**, no table and no event. Four answers must stay apart, and collapsing any two is the defect
to watch for here:

| what happened | what is drawn |
| --- | --- |
| unset address, unreachable, refused, any non-200, an unreadable body | a deploy phase in state `UNKNOWN` — "could not be asked" |
| a 200 carrying an empty array | a deploy phase in state `PENDING` — asked, nothing owed yet |
| the repository's decided gates carry no `DEPLOYMENT` | **two phases**, the third not drawn at all |
| a list read | the phase is **absent** from the row, which is not the same claim as `UNKNOWN` |

That last row is `ReleasePipelineAssembler.DeployReach`, and it is a parameter rather than a policy
because the cost is the caller's: the far side's listing is keyed on the `(repoId, version)` **pair**
and refuses a question naming only a repository, so a page of N released requests is N HTTP calls
with nothing to batch — on the busiest read this service has. The single request a person opened
passes `ASK`; every list passes `LIST_READ` and makes no call. **Nothing functional hangs off the
read**: `DEPLOYMENT` is still closed in `ReleaseFinalization` alone — by a `DeploymentActive`, or by
the scheduled reconcile finding the newest deployment `ACTIVE` (qits-2217), never by a read — and a
phase and the gate behind it are two facts.

**A phase can be run again, and the rerun decides nothing.**
`POST /projects/api/repositories/{repoId}/release-requests/{requestId}/pipeline/{phase}/rerun`
(`qits:admin` + `qits:system` + `qits:agent` — a rerun judges nothing, unlike approve/decline, so
the sweeps, robots and agents that already drive this surface may press it, and the agent is
deliberately **not** bound to its own project here: there is no state, no gate and no row for a
binding to protect).
`QA` and `PUBLISH` go to qits-ci's `POST /ci/api/runs/rerun` with `{repoId, releaseRequestId, phase}`
over `control/PipelinePhaseReruns` on the existing `ci-url`; `DEPLOY` re-posts qits-deployments'
release intake over `control/DeploymentRedeploys`, which is the door a redeploy has always gone
through and the only one that service has ever had (its intake names "an operator redeploys a
version" as one of the two things it exists for and is exempt from the monotonic version collapse).
No row is written, no state moves, no gate is re-decided and no event is published here — the new
run reports on the bus exactly as the first one did, and the answer is the whole request read back.

**Both rerun ports THROW, unlike every read hop in this service**, because somebody pressed a
button: 503 with no address, 502 for the exchange. And **qits-ci's 409 reaches the caller with its
message intact** — that the phase's newest run succeeded and its verdict was spent, that it has
never run, that it is running right now — because that sentence is the fact the person pressing the
button has not got, and "could not re-run that phase" would be strictly less than what was already
known. Only two refusals are decided here, both about facts only this service holds: a request that
has not released has no version to deploy, and a repository whose gate set is **known** and carries
no `DEPLOYMENT` declares no deployment phase. An **unknown** gate set refuses neither.

`qits.projects.release-requests.deployments-url` is **unset shipped** and is the whole of the third
phase's configuration. The two doors on it want two different callers and getting that wrong is a
silent 403: the listing is `qits:admin`/`qits:agent`, so `HttpDeploymentRequests` presents the
forwarded `X-Qits-*` pair as `qits:agent` and **no machine bearer** (a platform service client
carries `qits:system` and nothing else, fixed in qits-idp's `ClientRegistry`, so a bearer there is a
guaranteed 403 this port would faithfully report as a permanent `UNKNOWN`); the intake is
`qits:system` plus a machine-auth check, so `HttpDeploymentRedeploys` presents `IdpDeploymentsBearer`
and falls back to the forwarded pair only where that client is disabled. Two doors of one service
wanting two callers is why they are two classes, on top of the failure contracts being opposite.

## Epic lifecycle

**One lifecycle for every archetype that has one (qits-392).** An epic holds one of `EntityStatus`'
nine words, exactly as a ticket does — `REPORTED → REFINED → READY_FOR_DEV → IMPLEMENTING → IMPLEMENTED →
VERIFYING → VERIFIED → DONE`, plus `DROPPED` — over one explicit state machine, `entities/control/EntityStateMachine`
(adjacent moves in either direction below `DONE` — except that **IMPLEMENTING has no move back** and
there is no READY_FOR_DEV → REPORTED (qits-887) — plus the two `SKIP`s READY_FOR_DEV → IMPLEMENTED and
IMPLEMENTED → VERIFIED, `DROPPED` reachable from every status that is not `DONE` and
reopening only to `REPORTED`, and **`DONE` final, with no exits at all** — a follow-up to done work
is a new ticket or epic). The machine declares each transition once with its kind
(`FORWARD`/`SKIP`/`BACK`/`DROP`/`REOPEN`), checks its own declaration at class load, and is what
`EntityLifecycle.requireTransition`, `resolves`, the DONE rule on `POST /work/transition`, the
served registry's `transitions`/`lifecycle` members and `PhasePrompts.phaseOf` (via
`phaseStartedBy`) all read; nothing else spells a move. New epics start `REPORTED`. `EpicStatus` and `EpicLifecycle` are
deleted; epics V15 backfilled `REFINING→REPORTED`, `IMPLEMENTATION→REFINED`, `ABANDONED` and
`SUPERSEDED→DROPPED`, and narrowed `ck_entity_status` to the six. Two doors move an epic's status:
`POST /work/{qualifiedId}/status` (a person, or a dispatched agent's claim, qits-394 — an agent
bound to the epic's project, never to SUPERSEDED; it was `POST /epics/{id}/transition` until
qits-976) and the central server's `work_status`, which calls that route. Both go through
`refinementhost/EntityResolutions` and are followed by `api/PhaseAdvance`. **An epic can now be VERIFIED and DONE.**

**READY_FOR_DEV is a person's scheduling decision (qits-887, epics V25).** REFINED starts no phase any
more: it waits until a person schedules the entity (REFINED → READY_FOR_DEV), and implement runs from
READY_FOR_DEV. Unscheduling is READY_FOR_DEV → REFINED, until the work starts; once IMPLEMENTING the
way out is DROP. V25 backfilled nothing: a REFINED row stays REFINED until somebody schedules it.

**Ordering: needs (qits-1903).** Campaigns, milestones and `dependsOn` were retired by qits-1899
(qits-1908, epics V41); an item's order is what it needs. `needs: [{item, status}]` on an EPIC, a
TICKET, a FEATURE or a TASK says "this waits until that item of the same project reaches that status
on the walk" (`work_need`, epics V40, `control/NeedService`). It is written whole by the create, the
child create and the patch, at every status and outside every scope freeze — like the tags, and for
their reason it is not a registry property, so a transition never clears it. Whether a need is met is
read live (`control/NeedRule.reached`: at or past the status, DROPPED met by DROPPED alone) and never
latched; the reads carry `needs[]` and `unmetNeeds`. The dispatch press refuses an item at REFINED or
READY_FOR_DEV with an unmet need (409), and `PhaseAdvance` delivers it no turn there. A
pre-approved FLOW run its needs held at REFINED is resumed once they are all met (qits-2026):
`PhaseAdvance.resumeHeld` re-reads the row and its needs and, for an epic or a ticket still REFINED,
FLOW, pre-approved, not blocked, not reserved or a condition and with no need unmet, makes the
scheduling the refine landing would have made (the desk's under `start_refined`, or the person's)
and hands implement on; `transitionFrom` keeps concurrent triggers to one hand-off. Three triggers:
`api/NeedsMetResume` observes `NeedsMet` `AFTER_SUCCESS` (the move that meets the last need, stamped
`qits-projects`), `WorkEntityDoors.patch` after a needs write, and `startup/HeldPreApprovalSweep` once
at boot (NORMAL mode; the suite calls `sweep()`) for rows already stuck. A held row with no
pre-approval waits for a person. The move of the needed item still publishes `WorkNeedMet`. A
condition that is not work of its own is an item tagged `CONDITION`,
which no press dispatches. A body still naming `dependsOn` is answered the retirement 400
(`EntityWireProperties.DEPENDS_ON_RETIRED`), not "unknown property". The retired tables and columns
(`milestone*`, `work_milestone`, `campaign_membership_milestone`, `campaign_start`, the membership run
record, `entity.depends_on_entity_id`) are unmapped and dropped by the migration after V41, one
release later (see "Expand/contract" under "Schema changes"). `AuditEntityType.CAMPAIGN` stays, so
the history written about the 15 retired campaigns still reads.

**Acceptance criteria are an epic's and a ticket's ordered list of short statements (qits-934,
epics V26).** `EntityProperty.ACCEPTANCE_CRITERIA`, `acceptanceCriteria` on the wire, permitted on
EPIC and TICKET only and required by nobody. Stored as `WorkEntity.acceptanceCriteria`, an eager
`@ElementCollection` over `entity_acceptance_criterion (entity_id, position, text)` — loaded with the
row so every reader (DTOs, catalogue, audit snapshot, gates) has it, and written **in place**
(`clear()` + `addAll`), never by assigning a new list. The item rules are `control/AcceptanceCriteria`'s
alone — not blank, no `\n`/`\r`, at most one `.`, fewer than 20 whitespace characters — and the
served schema carries them as the item `pattern`. Written by the create, `PATCH /work/{qualifiedId}` (null
or `[]` clears), the PUT-shaped transition (absent clears, as every property there) and the central server's
`work_update` and `work_create`. **They are not scope**: an epic's stay editable at REFINED, outside
`requireReported`. **From READY_FOR_DEV on a CHANGED list is a 409** for both kinds
(`WorkEntityService.requireCriteriaEditable`, on the edit and on the PUT door), and the same list
restated — same items, same order — passes at every status, because the SPA's edit form restates the
whole row through `POST /work/transition`. The list rows of `EntitySummary` carry none, like the
description; a feature's or task's merged shape omits the key.

**Quality gates judge FORWARD, SKIP and CLOSE moves (qits-935, qits-1757).** `control/TransitionGate` — `name()`,
`appliesTo(archetype, from, to)` (pure: the served registry asks it with no row), `refusal(row,
mover)` — is a CDI bean, and `WorkEntityService` collects every one through
`Instance<TransitionGate>`, so a gate is added by writing one: neither the state machine nor any other
gate changes. `control/TransitionGates` is the one reading of "which gates does this move have",
shared by the move (`move` and `planTransition`, so `EntityResolutions` refuses before it discards a
refinement), the PUT-shaped door and the registry, which serves each legal move's `gates: [names]`
(absent when empty). A BACK, DROP or REOPEN is a correction and is never judged; every failing gate
comes back in one 409, `"<Noun> <id> cannot move to <TO>: <GATE>: <why>; …"`. A cascade is judged
once, on the row that moves. The first gate is `AcceptanceCriteriaGate` (`ACCEPTANCE_CRITERIA`):
an EPIC or a TICKET entering REFINED or READY_FOR_DEV without criteria — READY_FOR_DEV too, so a
REFINED row from before the gate cannot be scheduled until it gains them. **The PUT door states no
status a gate or a person stands in front of**: `EntityTransitionService` answers 409 for a stated
status that differs from the row's when either side is READY_FOR_DEV, when it enters started work
from before READY_FOR_DEV, or when a gate applies — after its 400s, so DONE-is-final still speaks
first. Restating the status a row holds passes, at READY_FOR_DEV too.

**Closing finished work straight to DONE (qits-1757): the CLOSE kind and `CHILDREN_CLOSED`.** An
EPIC or a FEATURE (`EntityStateMachine.closes`) has a CLOSE move `X → DONE` from every open
status it holds short of VERIFIED; VERIFIED → DONE stays the ungated FORWARD, so each target is still
reached by exactly one move (`verify()` checks it per archetype). A TASK serves no CLOSE —
the archetype-less `transitionsFrom(from)` is the declaration and does list them, so a door asks the
archetype-aware reading. A TICKET serves CLOSE too since qits-1972, judged by its own gate (below).
`control/ChildrenClosedGate` (`CHILDREN_CLOSED`) judges an EPIC's and a FEATURE's CLOSE moves
only (`EntityStateMachine.isClose`, never VERIFIED → DONE, which the PUT door would otherwise start
refusing): every direct child — an epic's or feature's STRUCTURAL children — must be DONE or
DROPPED (VERIFIED is open), at least one child must exist, and the mover must be a person or the
delivery desk of the row's own project; a machine (`qits:agent`, `qits:system`) is a 409. Nothing
derives an epic or a feature from its children: the close is asked for, and the gate only says
whether it is true; every status is asked for. The move emits the usual one `EntityTransitioned`
(`statusBefore`, DONE, `changedBy`), with no kind on the event. **A condition closes the same way
(qits-1972)**: `control/ConditionMetGate` (`CONDITION_MET`) judges a TICKET's CLOSE moves — the
ticket must be tagged `CONDITION`, and the mover a person or its project's desk
(`ChildrenClosedGate.mayClose`) — and `WorkEntityDoors.move` skips the qits-150 refusal for a
condition alone, so a person or the desk closes it on the status door and the items that need it
at DONE are met. Every other ticket keeps qits-150's 409, and `POST /work/transition` refuses a
condition's DONE as before.

**Scheduling needs a person (qits-937): `PersonApprovalGate` (`PERSON_APPROVAL`)** refuses REFINED →
READY_FOR_DEV, for every archetype, unless the `control/Mover` is a person — and the entities module
never decides that. `entities/api/EntityMovers` builds the Mover at the REST lifecycle door
(`WorkEntityDoors.move` behind `POST /work/{qualifiedId}/status`, every archetype's one status door
since qits-976 deleted the per-archetype transitions) from
`security/PersonCheck` alone (`verifiedAdmin(SecurityIdentity)`, the identity-taking twin of qits-891's check): a person
under the proof's name — which is also the move's `changedBy` — and a machine otherwise. Asserted
`X-Qits-*` headers, an agent's or a service client's bearer, and headers beside a machine bearer are
machines. The central server (through the REST doors) and every in-process caller (`PhaseAdvance`, `EntityDispatch`,
`TicketUnattendedGateTickets`) pass `Mover.machine`, and
`WorkEntityService.transition(…, String changedBy)` IS a machine, so a door that forgets to say who
moves fails closed. Unscheduling is a BACK move and anybody's. In the suite a person is the
`qits-session` cookie of `FakeSessionIntrospection` beside the request, as a browser sends it;
`ScheduleNeedsAPersonDoorTest` drives the session, the CLI bearer, the agent and service bearers and
asserted headers against a mock idp (`PersonGateIdpTenant`).

**Moving to `IMPLEMENTED` stamps every feature and task still unimplemented**, in the same
transaction — declaring the epic implemented is declaring its scope implemented. That is why the
epic implement prompt makes the move conditional on every task already being marked.

**Features and tasks hold the same lifecycle of their own (qits-763, epics V24).** Same nine words,
same `EntityStateMachine` graph and skips, same registry entry shape (STATUS permitted and minted
`REPORTED` by the writer, so `requiredOnTransition` carries it), moved through the generic `POST
/work/{qualifiedId}/status` (`work_status` on the central server) under a ticket's roles — and refused 409
while the owning epic is `REPORTED` (a draft is edited, not moved; `requireReported` stays on
structural writes only). The markers are status moves: `implementingAt` — set with `work_update` on a task — moves the task
(and its feature, the first time) to IMPLEMENTING, and moves an epic still READY_FOR_DEV to
IMPLEMENTING; `implementedAt`,
`PATCH /work/{qualifiedId}` (once also the deleted `PUT /tasks`, `PUT /features`) — moves the item to IMPLEMENTED, clearing it moves an
IMPLEMENTED item back, so marker and status never disagree; the timestamps stay as history. **Five
epic moves carry the descendants and no other does** (`WorkEntityService.carryDescendants`):
REPORTED → REFINED refines the REPORTED ones, REFINED → REPORTED returns the REFINED ones, REFINED →
READY_FOR_DEV schedules the REFINED ones and READY_FOR_DEV → REFINED returns those still
READY_FOR_DEV (qits-887 — a piece is never scheduled or unscheduled on its own, a 409 naming the
epic), and any move to IMPLEMENTED (an epic's or a feature's own) carries everything still before
IMPLEMENTED there.
VERIFYING and VERIFIED leave the tasks alone — a task is verified on its own — and nothing derives a
parent's status from its children. Each carried child joins the move's one `EntityTransitioned`. **No
phase machinery**: `Archetypes.isPlanPiece` is the question every phase door asks now that "has
status words" no longer tells the kinds apart — `PhaseAdvance` returns at once, `PhasePrompts.phaseOf`
answers empty, and dispatch, refinement rooms, blocks and agent signals refuse
or skip a feature and a task explicitly; `blocked` stays off their reads.

**The freeze is enforced in the services, per field rather than per endpoint, and it is reversible
now — below DONE; a DONE epic's scope is frozen for good.** `EntityLifecycle` holds the two guards and all three services obey them — a task's phase is
the phase of its feature's epic. Structural changes (the epic's title/description, any feature/task
create, update or delete, and every epic-owned dossier write) need `REPORTED`
(`requireReported`); the task markers (implemented, and since qits-749 implementing) need
`READY_FOR_DEV` or `IMPLEMENTING` (`requireBeingImplemented`, which was `requireRefined`; REFINED left
the pair with qits-887 — an unscheduled epic is not being implemented). Those two rules reject
every write past `IMPLEMENTING`, and a call carrying both kinds always fails. Moving an epic back
to `REPORTED` is how its scope is reopened — no new door. Deleting an *epic* stays allowed in every
status: it removes the row rather than editing a frozen scope, and the audit log outlives it.

**Superseding is an operation, not a status.** A transition asking for `SUPERSEDED`
(`WorkEntityService.SUPERSEDE`) lands the epic `DROPPED` with `superseded_by_entity_id` pointing at a
successor draft — a new `REPORTED` epic with the old title, description and feature/task tree, fresh
ids, implemented markers reset. A `REPORTED` epic cannot be superseded (edit
it or drop it). Features and tasks keep their slugs, because the new epic and its features are new
scopes; the successor *epic's* slug cannot, so it mints the next free suffix like any other create.
The agent door refuses `SUPERSEDED`: an operation on a plan is a person's, from the board.

### One dispatch path, phase-shaped, with a continue-or-stop bit (qits-394)

**Putting an agent on an epic or a ticket is one action**, `POST /projects/api/work/{qualifiedId}/dispatch`
(`projects/api/WorkDispatchController` → `DispatchDoors` → `EntityDispatch`; it was `POST
/entities/{id}/dispatch` until qits-976), `qits:admin` (and `qits:admin-agent`) — and, since epic
qits-1440, the project's delivery desk (see "The delivery desk presses" below). It starts the phase
the entity's **status** implies — REPORTED starts refine, READY_FOR_DEV and IMPLEMENTING implement (a
press on a READY_FOR_DEV entity also moves it to IMPLEMENTING, qits-749), IMPLEMENTED and VERIFYING
verify (a
press on an IMPLEMENTED entity moves it to VERIFYING);
VERIFIED, DONE and DROPPED start nothing and answer **409** naming the status, and REFINED answers a
409 of its own: it waits for a person to schedule it (READY_FOR_DEV, qits-887) — by the work item's
one agent, on the project's **wrapper**, on `ticket/<qualified id>` or `epic/<qualified id>`
(qits-1152). The body names a
mode, and the mode is the only difference between the two actions the UI offers:

    POST /projects/api/work/{qualifiedId}/dispatch   {"mode":"FLOW"}    Dispatch — run the whole flow
                                                     {"mode":"PHASE"}   Run the next phase — one, then stop
      → {"dispatch": {entityId, archetype, phase, mode, workspaceRowId, repositoryId, branch,
                      fresh, agentLaunch, assignee}}
    GET  /projects/api/work/{qualifiedId}/dispatch   (qits:admin, qits:agent)
      → {"state": {entityId, archetype, status, nextPhase, blocked, dispatchable, mode,
                   preApprovedBy}}

The GET is how the SPA learns which phase a press would start (`nextPhase`, or null) without
re-implementing the status→phase rule, which lives only in `api/PhasePrompts.phaseOf`. For every
status at once, the registry (`GET /work/archetypes`, `listWorkArchetypes`) serves `phases` per
EPIC and TICKET: `{STATUS: {next: {phase, from, enters, endsIn} | null, flow: [...]}}` — `next` is
what a PHASE press runs, `flow` what a FLOW press chains until a status starts none. Both come off
`EntityStateMachine.phaseRunFrom`/`flowFrom` (`runsPhases`, `endOf`), which the dispatch door and
the phase prompts' forward claims read too, so the page and the agent cannot disagree. A missing or
unknown mode is a 400; a feature or a task is a 409 (no phase of its own); a blocked ticket or epic is a
409 naming the block; no workspaces context is a 503; a
project with no wrapper is a 409.

**A person's Dispatch pre-approves the scheduling (qits-1075), so one press goes REPORTED →
VERIFIED.** `DispatchDoors.press` builds the caller's `Mover` with `EntityMovers.of` (qits-891's
person check). A person's FLOW press at REPORTED stores their name in `entity.pre_approved_by`
(epics V27, `EntityDispatchService.setPreApprovedBy`, audited; no body, tool or create writes it),
and when the refine claim lands REFINED with `dispatchContinues` set, `PhaseAdvance` moves it
REFINED → READY_FOR_DEV through `WorkEntityService.transitionFrom(…, Mover.person(name))` — every
gate runs, and the audit row and `EntityTransitioned` name that person — clears the flag, and hands
the implement turn to the same session (the FLOW arm's own `handOff`, so it ends IMPLEMENTING). A
gate refusal moves nothing, keeps the flag and says so once on the thread. A person's FLOW press
**at** REFINED is the scheduling itself (same gates, a refusal is the press's 409) and then a
READY_FOR_DEV press. A machine's press (an agent, `qits:admin-agent` headers)
and a PHASE press at REFINED keep the 409; a PHASE press clears a pending pre-approval, a machine's
press never touches it (the delivery desk's under `start_refined` is the one exception, below), and any move to DROPPED clears it (`WorkEntityService.move`,
`EntityTransitionService`). So the registry's `flow` describes a person's press: REPORTED runs
refine, implement, verify, REFINED runs implement, verify, and REFINED's `next` stays null; the
read's `dispatchable` is true at an unblocked REFINED.

**The delivery desk presses too, inside its project's declaration (epic qits-1440).** The press
admits `qits:desk` at the method (`@RolesAllowed({"qits:admin", "qits:admin-agent", "qits:desk"})`;
a plain `qits:agent` is still a 403). `EntityMovers.of` makes a `qits:desk` caller holding neither
admin role a `Mover.desk(principal, project claim)` — a machine — and the body names the rule it
presses under (`{"mode", "rule"}`; `rule` is ignored for anyone else). `EntityDispatch` refuses a
desk, with no side effect and before every other refusal, in this order: an item of another project
(403 "The delivery desk may dispatch only the items of its own project."), no rule (400 "The
delivery desk names the rule it dispatches under."), the project's `delivery_enabled` false (409
"The delivery loop is off for this project (front_desk.delivery.enabled in
.config/qits/project.yml)."), an issue (409), a condition or unmet needs (409), then **the slots**
(qits-2573, `api/DeskSlots`, one reading of the project besides the item pressed): an item of the
project waiting for a workspace (409 `1 of this project's items waits for a workspace: qits-2716.
Dispatch again once its lease is granted.`), then no target able to grant a workspace lease (409 `No
target can grant a workspace lease now (running 3 of 3): ws-proof runs its maximum of 3 WORKSPACE
lease(s); localhost has no free WORKSPACE slot; workstation is not connected.`, each clause the
allocator's detail from qits-system's `GET /system/api/targets/capacity?slotType=WORKSPACE` with its
leading `target ` dropped). A capacity that cannot be read refuses nothing and warns; a dispatch that
then lands QUEUED makes K = 1 and stops the next one. Every desk press is checked, `resume-orphaned`
included; a person's press is not. No setting caps the slots: `max_running` went in qits-2728 (below). **Running** (`api/RunningItems`)
is an EPIC or TICKET of the project, not DONE or DROPPED, not explicitly blocked
(qits-1569: the row's `blocked` flag only — a derived agent-waiting block keeps its slot, because
that agent is in-flight work), not held at REFINED or READY_FOR_DEV by a need not met now (qits-2053:
the platform refuses to start it, so it is not in-flight work; read through `NeedService.unmet`, not
`UnmetNeeds.holding`, whose slug read is a second datasource; it counts again once its last need is
met and `PhaseAdvance.resumeHeld` schedules it, past no slot check), with an assignee and an ACTIVE agent from
`WorkspaceAgentDispatch.agentsFor` **whose `slot` is HELD** (its workspace holds its lease); the
same candidates with an agent whose `slot` is QUEUED (no workspace yet, or placed RUNNING in a
workspace whose lease waits) are **waiting**, not running; NONE is neither; a qits-workspaces that
predates `slot` is read from `runState` QUEUED or no `workspaceRowId` (waiting), else running
(`Agent.slotOrFallback`). The item pressed never counts itself. Then REFINED
while `delivery_start_refined` is off (the `REFINED_WAITS` 409 plus "start_refined is off."). With
`start_refined` on, a desk's FLOW press at REFINED is the scheduling, exactly as a person's: REFINED
→ READY_FOR_DEV under the desk mover stamped `withDeclaredApproval`, which `PersonApprovalGate`
accepts in a person's place (every other gate still runs), and `preApprovedBy` records `delivery
desk (start-refined, .config/qits/project.yml)`. Every other machine is unchanged. The dispatch
comment ends ``Dispatched by the delivery desk under rule `<rule>`.``.

**A desk's FLOW press at REPORTED pre-approves the scheduling under `start_refined` (qits-1714).**
Before it, a desk's backlog dispatch refined the item and left it REFINED with "waiting for a
person", and no desk trigger fired for it. Now, with the loop on and `start_refined` declared,
`EntityDispatch` stamps the desk mover with the declaration at REPORTED too (the one settings read in
the desk checks; it schedules nothing there) and writes `preApprovedBy = EntityDispatch.DESK_PRE_APPROVAL`.
When the refine lands REFINED, `PhaseAdvance` re-reads the project's delivery settings in a
transaction of its own (projects datasource; the row is on the epics one): withdrawn meanwhile (loop
off or `start_refined` off), it clears the pre-approval and posts `WAITING_FOR_SCHEDULE`; standing,
it moves REFINED → READY_FOR_DEV as `Mover.desk(DESK_PRE_APPROVAL, projectId).withDeclaredApproval(DESK_PRE_APPROVAL)`
— the audit names the declaration, not the desk principal, because the item's newest audit row is the
refine agent's move and not the press — then clears the pre-approval and hands implement on. A gate
refusal keeps it and posts "The delivery desk (start_refined) pre-approved scheduling this …". A
desk PHASE press clears a pending `DESK_PRE_APPROVAL`; with `start_refined` off the desk writes
nothing; a desk press never writes over or clears a person's pre-approval.

**The assignee is the dispatched agent (qits-887).** `ASSIGNEE` is permitted on EPIC as on TICKET
(declaration only: `entity.assignee` is on every row), and every successful press — refine, implement
or verify, a person's or the delivery desk's — writes it through
`EntityDispatchService.setAssignee` (audited) to the `agentIdentity` qits-workspaces answers on the
dispatch (`WorkspaceAgentDispatch.Dispatch.agentIdentity`: the commissioned client id, or the
workspace token's subject on a runner), **never the person who pressed**. When the far side names
none — null before a fresh workspace is commissioned, absent from an older qits-workspaces — it is
`workspace <workspaceRowId>` (`Dispatch.assignee()`). The press's answer carries it as `assignee`
and its thread comment names it; a refused or failed press writes nothing.

**Blocking is for every archetype that runs a phase (qits-592)** — a ticket, an epic —
through one rule, `api/EntityBlocks` (reason required to block, 409 where `PhasePrompts.phaseOf`
starts no phase or the kind is a feature or a task, the reason on the entity's own thread), behind `POST
`/work/{qualifiedId}/blocked` (UUID or qualified id), which the central server's `work_block` and
`work_unblock` call (the ticket-only `POST /tickets/{id}/blocked` and `/entities/{id}/blocked`
went with qits-976).
Every transition clears the flag; `blocked` is on the merged shape for every kind that runs a
phase.

**BLOCKED has two sources and one effective flag (qits-895, epics V28).** `entity.blocked` is the
EXPLICIT block — set only by the doors above, which now also keep `blocked_by`/`blocked_reason` (the
thread is still where the blocker is said) — and the only one any gate reads: `EntityDispatch`'s
refusals and the state read's `dispatchable`, and `PhaseAdvance`. The DERIVED block is an agent session waiting for a
person: `POST /work/{qualifiedId}/agent-waiting` (`WorkAgentWaitingController` → `api/AgentWaiting`
→ `entities/control/AgentWaitingService`, `qits:system` alone, `{waiting, cause, sessionId, at}`,
always 204 for a known entity) records `agent_waiting_since`/`_cause`/`agent_activity_at` with one
native UPDATE (no audit, no comment, `updated_at` untouched), and only where `EntityBlocks.blockable`
says a block could stand. A frame older than `agent_activity_at` less
`qits.projects.agent-waiting.skew` (5s) is ignored; every status move (`WorkEntityService.move` and a
status-changing `EntityTransitionService` write — a reshape that keeps the status keeps both blocks)
clears both sources and stamps `agent_activity_at`. **Every answer's `blocked` is the effective
value**, computed at read time by `entities/control/EntityBlockState` (explicit OR a wait standing
for `qits.projects.agent-waiting.debounce`, 60s), with three NON_NULL scalars beside it —
`blockSource` (`EXPLICIT`/`AGENT_WAITING`/`BOTH`), `blockReason` (the stated reason, else a fixed
sentence) and `blockedBy` — on `TransitionedEntity`, `EntitySummary`, `EntityBlock`,
and `EntityDispatchStateDto`. An explicit
unblock clears the derived wait too and counts as a change whenever the effective value was true.
`AgentWaiting.sweep` (every `qits.projects.agent-waiting.sweep-interval`, NORMAL mode only — the
suite calls it) announces each wait as it crosses the debounce: the archetype's hint and
`AgentEntitySignals`, which sends the effective flag. A dispatch's seed and a refinement container's
`_BLOCKED` env stay the explicit flag.

**A declared wait is not a block (qits-1153, epics V29).** A frame may name `waitingOn`, the label of
a wait the agent declared in qits-workspaces (`{waiting, cause, sessionId, at, waitingOn?}`).
qits-workspaces sends it with cause `Wait`, the open waits' labels joined by `; `; a `Wait` frame
without a label reads `a declared wait`. `WaitMatched`/`WaitTimedOut`/`WaitCancelled` are ordinary
reports. It is stored in `agent_waiting_on`, kept whether or not the same frame's `waiting` is true
(qits-1460: a wait can be open, or freshly declared, while the agent is still busy with its turn, and
the item keeps showing it rather than losing the label until the agent goes idle), and cleared by a
frame without it, an unblock and every status move. `EntityBlockState.waitingOn` reads the column
unconditionally, with no coupling to `agentWaitingSince`; `EntityBlockState.agentWaitingEffective`
still derives a block only when `agentWaitingSince != null`, `waitingOn` is null and the debounce has
passed — so a non-null `waitingOn` keeps derived blocking off exactly as it always did, whatever
`waiting` says. `waitingOn` (NON_NULL, no debounce) is on `TransitionedEntity`, `EntitySummary` and
`EntityDispatchStateDto`. A frame that starts, changes or ends it is announced at once.
**The label shows where no phase runs (qits-2520).** A project agent's commonest wait is on a person
at REFINED, so where `EntityBlocks.blockable` drops a frame, one naming a non-blank `waitingOn` still
sets the label and one with `waiting: false` still clears it, at every status but a closed one
(`AgentWaiting.labelable`: not DROPPED, not `EntityStateMachine.isTerminal` — DONE, and an issue's
RESOLVED/OBSOLETE). Such a frame writes `agent_waiting_since = null`, so no derived block can stand
there; every other frame (a bare wait, an unnamed `Wait` frame) is dropped as before.

Every one of those refusals is `EntityDispatch.precheck` (qits-417): decided with no write and no
call out, thrown as `api/DispatchRefused`, and run first inside `dispatch`, so anything thrown after
it means "outcome unknown". **A durable listener's database work runs in its own
`QuarkusTransaction.requiringNew()`**: the library's claim transaction has already enlisted
`eventstream`, and a second non-XA resource in it is refused (`ARJUNA016045 … Enlisted connection
used without active transaction`, measured on 2026-09-27).

Five things are rules rather than details:

- **The bit lives on the entity row** — `entity.dispatch_continues` (epics V16, `not null default
  true`, existing epic rows backfilled `false`) — because the press that decides it and the
  transition that reads it are different requests hours apart, and the workspace the run stands in
  is qits-workspaces' row in another service. Every press writes it (`EntityDispatchService
  .setDispatchContinues`, audited) *before* the dispatch, so an agent faster than the response still
  finds it; nothing else writes it and a transition leaves it alone. `PhaseAdvance` reads it at one
  place: before delivering the next phase's turn. A second PHASE press continues from the new status
  and records PHASE again — that is how an entity is stepped through by hand.
- **The release at VERIFIED is not part of the bit.** A move into VERIFIED asks for the release of
  the branch whichever mode started the run, and so does the IMPLEMENTED note about a release still
  standing open — see "Tickets", which argues both, for an epic exactly as for a ticket.
- **Prompts are per archetype, the phase is not.** `PhasePrompts.render(archetype, phase, entity)`:
  an epic's refine turn writes the description, the feature/task tree (each piece with its `needs`) and the
  dossier and ends with `work_status` to REFINED (the freeze); its implement turn works the tasks
  in needs order, marks each with `work_update` (`implementingAt`) as it starts and
  (`implementedAt`) as it lands, releases every touched
  repository, does **not** integrate the workspace, and ends with `work_status` to IMPLEMENTED
  only once every task is marked; its verify turn confirms live on the platform and ends at
  VERIFIED. All three record on the epic's thread with `work_comment_create`, never "in your report" — a
  chat reply nobody reads again (qits-551). Every turn of both archetypes ends the same way
  (qits-592): the forward transition as the claim (`work_status`), or `work_block` with what is missing or what
  was found — no "leave the status alone" arm, and no backward move, a failed verification
  included. Each turn is at most 900 characters (`PhasePromptsTest` enforces it) and copies nothing
  from the tool descriptions or the flow brief. Every turn opens with
  `PhasePrompts.FLOW_BRIEF_POINTER`, prepended once at the render seam, followed by
  `DeskBrief.hashNote(hash)` with the **agent** variant's guide-hash at render time (qits-1734; the
  callers, `EntityDispatch` and `PhaseAdvance`, supply `DevelopmentGuideService.renderHash("agent")`)
  — neither counts against the 900.
- **A dispatch writes one comment on the entity's thread, and nothing else on it.** The comment
  names the phase (and, for PHASE, that the run stops there), for an epic exactly as for a ticket
  since qits-551, with the hint of its archetype (`EPICS`/`TICKETS`); every sentence `PhaseAdvance`
  says lands on the same thread. An epic's *description is the plan* and is never written by
  either.
- **The two old doors are gone (qits-399).** `POST /tickets/{id}/dispatch-agent` (a FLOW delegate)
  and `POST /epics/{id}/dispatch-agent` (a PHASE delegate that first froze a REPORTED epic to
  REFINED, because its button read "Start implementation") were removed with their DTOs once the SPA
  (qits-frontend 072512f) pressed the unified door; both paths answer **404** now
  (`RetiredEntityDoorsTest`). The ticket door's refusal cases survive in `TicketFlowDispatchTest`,
  pointed at the unified door, and the two no-workspaces classes are one,
  `EntityDispatchWithNoWorkspacesTest`.

**An agent claims an epic phase with `work_status`** (qits-394, qits-1174): a phase whose claim cannot
be made is a phase whose advance never fires. The door is adjacent-only and reversible below DONE
(which is final) like a ticket's, goes through `EntityResolutions`, and is followed by
`PhaseAdvance`. A read-only surface (`epic.autonomous`, `ticket.dispatch`) gets no write tools from
the central server, so an unattended run cannot move a status.

**The task markers are `PATCH /work/{id}` fields** (`implementingAt`, `implementedAt`), written with
`work_update`. They land on `WorkEntityService.update`'s marker arm alone (an `EntityWrite` touching
the marker and no scope), so `EntityLifecycle.requireBeingImplemented` is the guard that runs. The
refining agent's refusal ("the implemented marker is not editable here") is a stance about a
plan being drafted and stays intact: a drafting agent must not declare parts of it shipped. Marking
a task implementing also stamps its feature, and moves an epic still READY_FOR_DEV to IMPLEMENTING.
**The marker writes go when merge-derived markers exist** — a consumer that reads a landed change
back to the task it implements — and the marker's semantics are identical either way; only the
writer moves from a prompt to an event.

## The dossier

**The epic's long form, and it belongs to the EPIC rather than to the refinement that produced it**
(`dossier_page`, epics V5; `dossier_asset` + `dossier_page_asset`, V6). The epic's description is the
value pitch; a dossier page is what the agent implementing the epic builds from — what changes and
how it works, in paths, names, commands and exact values, with examples, sketches and framed
designs, and **not** the problem or the argument, which are the description's. It is
written on the refining route, using the rest of that route — but storing it beside `refinement`
would cascade it away on a discard, and the plan has to outlive the container: implementation reads
it months later, when no refinement is open at all.

Being in the entities module is the point, not a filing decision: `DossierService` inherits the
`REPORTED`-only guard `EntityLifecycle.requireReported` already applies to features and tasks
(**reuse it, never restate the condition**), an `AuditEntry` per create/update/move/delete under the epic's own id, and
the `CausationStamp` listener.

- **A page has ONE owner and there are two kinds of owner: an epic or a TICKET** (epics V8,
  2026-09-14). `dossier_page.epic_id` is nullable now, `ticket_id` joins it, and
  `ck_dossier_page_owner` (`num_nonnulls(epic_id, ticket_id) = 1`) is what makes "exactly one" a
  fact rather than a convention. Both are **real foreign keys with `on delete cascade`** — Ticket
  and Epic are both in this database, the fact V5 leaned on — which a generic `owner_type`/`owner_id`
  pair would have given up for a third owner nobody has asked for. `entity/DossierOwner` is the
  value every repository and service method takes instead of an epic id. What a ticket's dossier is
  *for* is the refine phase: the result goes in the ticket's `description`, and a page is what that
  phase writes when the body cannot hold it. Four consequences, each a rule:
  - **The `REPORTED` guard applies to epic-owned pages only.** A plan freezes; a ticket freezes
    nothing (`EntityLifecycle`'s guards are about an epic's scope), so a ticket page is writable at
    every status and the refine phase is not the only phase allowed to write one.
  - **`dossier_asset` is NOT widened, deliberately.** A figure is a copy of the refining route's
    sketches and designs, a route a ticket has not got, so `DossierAssetService.syncReferences` is
    **skipped** for a ticket-owned page rather than handed a null epic id — and a ticket page whose
    markdown names an asset id gets no copy and no dangling `dossier_page_asset` row. The REST side
    matches by absence: `/work/{qualifiedId}/dossier-assets` is a 404 for anything but an epic.
  - **The audit subtree key is the ticket's id**, with no schema change, because `auditentry.epic_id`
    is the subtree key rather than literally an epic (V4's stated reading).
  - **One door family serves both owners.** The central server's `work_dossier_*` tools take the
    qualified id of the epic or the ticket. `work_dossier_inline` stays epic-only.
  - **Both owners' pages are one route family**, `entities/api/WorkDossierController` —
    `GET/POST /work/{qualifiedId}/dossier`, `GET/PUT/DELETE …/{page}`, `POST …/{page}/move` — whose
    `{qualifiedId}` names the epic or the ticket, same roles and the same 409-with-current-page for
    both. The page segment accepts a slug **or** an id, so the SPA's slug URLs and the old epic
    half's id addressing are one contract. (Until qits-976 the two owners had two root resources,
    `DossierController` under `/epics/{epicId}/dossier` and `TicketDossierController` under
    `/tickets/{ticketId}/dossier`; both are deleted.)
- **Flat, and nothing may add a `parent_id`.** The nav's second level is the *current* page's own
  `h1`/`h2`/`h3`, derived in the browser from the rendered DOM and stored nowhere. It cannot drift
  from the page because it *is* the page.
- **Slug at create, never re-derived** — `?tab=dossier&page=<slug>` is in URLs people have sent each
  other. A rename changes the title alone.
- **`version` stands where an acceptance step would be.** Nobody accepts a write on this route, so a
  person editing in the SPA while an agent writes from a prompt is the ordinary case: a stale write
  answers **409 carrying the current page**, body included, and never a merge. `StaleWriteException`
  (one per module: `entities.error` and `projects.error`) is what the two exception mappers put
  `current` on the wire for. `WorkDossierController` carries it, and the central server's
  `work_dossier_put`, `work_dossier_move` and `work_dossier_delete` return it to the agent.
- **A figure is COPIED into the epic when it is inlined, keeping its id.** Both sources — a
  `refinement_prompt_attachment` and a `refinement_design` — cascade away on a discard, so a link
  would break every dossier the day its refinement went. `DossierAssetService.copyFrom` writes the
  copy under the **source's own id**, which is what keeps a written markdown URL valid for ever,
  makes re-inlining idempotent, and makes the Sketch/Design tabs' `inUse` flag one id join.
  `syncReferences` runs inside every page save: rewrite `dossier_page_asset`, then delete any asset
  no page names any more — reference counting, not a sweeper, so the dossier is self-contained at
  every instant. The bytes are a **snapshot**: rewriting a design upstream does not change a page
  that already argued from it.
- **The module boundary is `service`'s to cross, not entities'.** `refinementhost/DossierFigures` reads
  the source (domain's database) and hands `copyFrom` bytes, mime and label; the entities module still
  sees nothing of `domain`. It also validates the source against **this** epic's refinement — a
  figure from somebody else's is a 404, which is the boundary that keeps copy-on-reference from
  becoming a cross-epic reference by accident.

### The one hardened content route

`GET /work/{qualifiedId}/dossier-assets/{assetId}/content` (`entities/api/WorkDossierAssetController`,
headers from `DossierAssetContent`) is the
single place this estate serves agent-authored HTML, and it does **not** lift `RefinementDesign`'s
prohibition — it scopes it. The Design tab still renders from a JSON field; what is served here is a
*copy*, in the epics database, with

    Content-Security-Policy: sandbox; default-src 'none'; img-src 'self' data:; style-src 'unsafe-inline'
    X-Content-Type-Options: nosniff
    Cache-Control: private, max-age=3600

on **every** response whatever the kind — an asset is addressed by id and the kind is a column, so a
route that read its own hardening off a database value would be one bad row away from serving a
document unsandboxed. The CSP `sandbox` **directive** is what carries the safety, not the iframe
attribute: the browser applies it to the response, so the document lands in an opaque origin even
when the URL is opened directly, which is the case the attribute cannot cover. The SPA sets the
attribute too, never with `allow-same-origin`. Any archetype but an epic is a 404: only an epic's
dossier inlines figures.

**The figure link is data, not a route (qits-976).** What a page body stores for an inlined figure is
`/epics/{epicId}/dossier-assets/{assetId}/content`, and it stays that: `DossierAssetService.contentUrl`
/`markdownFor` still write it, its `REFERENCE` pattern still parses it for the reference count
(`syncReferences`), and `refinementhost/DossierFigures`, the inline-figure door and `listWorkDossierAssets`
still hand it back as `url`/`markdown`. Only the **route** of that shape is deleted — qits-976
removed `DossierAssetController` with the rest of the per-archetype surface — because the string lives
in stored page bodies and the reference count is read off it, so moving it is a migration of every
body and of the parser together, and a half-done one breaks every inlined figure; leaving it costs a
consumer one mapping. The bytes
are served by the `/work` route above, which takes the epic's UUID as readily as its qualified id, so
a consumer maps the stored `/epics/<epicId>/dossier-assets/<assetId>/content` onto
`/work/<epicId>/dossier-assets/<assetId>/content` — qits-projects-frontend's `STORED_DOSSIER_ASSET`
and `dossierAssetContentUrl`, and qits-landing-app's work-detail store, do exactly that. A change to
the stored shape is therefore a data migration of `dossier_page` bodies plus the `REFERENCE` pattern
plus those consumers, in one release, never a route change alone.

`GET /work/{qualifiedId}/dossier-assets` (`listWorkDossierAssets`) lists the epic's assets without their
bytes: kind, mime type, label, the stored content URL, the markdown line and the ids of the pages that name
it, by label. It is how a reader shows what a dossier inlines; the bytes stay this route's alone.

## Tickets

A **second root beside `Epic`, not a row under it** (V4). A ticket is a bug or an improvement small
enough that a plan would be overhead: `Ticket` + `TicketComment`, project-scoped exactly as an epic
is, with the same slug rule (minted from the title at create, unique within the project, never
re-derived) and no join to the epic tree anywhere. A ticket that turns out to need a plan is an epic
somebody writes, not a foreign key somebody sets.

**Almost everything here is the entities module's idiom applied again** — `WorkEntityService` on
`ReadPatience`/`WritePatience` with no `@Transactional`, in-service cascade delete so each removed
comment gets its own audit row, the `value` + `clear*` pairing on the three nullable fields
(`EntityWrite`; since the per-ticket `PUT` went in qits-399 the REST edit is the whole-row
`POST /work/transition` or its one-entry `PUT /work/{qualifiedId}`, where a field left out is a
field emptied — or the merge `PATCH /work/{qualifiedId}`, where it is left alone), a
target naming no status answering 409 while an absent one answers 400. Three things are *different*,
and each one is a decision rather than a simplification:

- **Nothing freezes.** `EntityLifecycle`'s two guards (`requireReported`, `requireBeingImplemented`) are about
  which of an epic's fields a phase still permits, because an epic carries a scope that was committed
  to; no ticket write calls them, and there is no `requireOpen` and must not grow one: a DONE ticket's
  fields stay editable and its thread commentable. Its *status* is final like every DONE entity's:
  a closure that later turns out wrong is a new ticket, which may refer to the done one.

  **The lifecycle is five phases (V7, 2026-09-14) and one exit off them** — and since qits-392 it
  is the epic's lifecycle too, one `EntityStatus` over one graph (see "Epic lifecycle"): `REPORTED → REFINED →
  READY_FOR_DEV → IMPLEMENTING → IMPLEMENTED → VERIFYING → VERIFIED → DONE`. **A status is what has been ACHIEVED —
  or a fact the platform recorded — and the phase that runs while it holds is what happens next** —
  REPORTED means somebody said what is wrong (refine runs), REFINED means the ticket says what to do
  (nothing runs: it waits for a person to schedule it, qits-887), READY_FOR_DEV means a person
  scheduled it (implement runs), IMPLEMENTING means an implementation was started (implement keeps running),
  IMPLEMENTED means the change is released and deployed (verify runs), VERIFYING means a
  verification was started (verify keeps running), VERIFIED means it no longer occurs on the
  platform (the platform closes it, qits-150 below), DONE means closed. **IMPLEMENTING and VERIFYING are the two statuses
  naming work in flight, and neither is the `IN_PROGRESS` this rule forbade** (qits-749, V22/V23):
  the platform sets them — the dispatch press, the FLOW hand-off that delivers the phase's turn, and
  for IMPLEMENTING an agent's first `implementingAt` marker — so nobody keeps them current by hand,
  and "an implementation / a verification was started" does not go stale. No status a person must
  maintain is allowed, still. Both are skippable: READY_FOR_DEV → IMPLEMENTED and IMPLEMENTED →
  VERIFIED are legal `SKIP`s. `docs/unified-entity-model.md` § "IMPLEMENTING, and the rule it rewrote" and § "VERIFYING, the mirror one phase later" are the
  whole of it.
  Moves along that pipeline are **adjacent-only in either direction** (but IMPLEMENTING has no move
  back, and READY_FOR_DEV none to REPORTED), asking for the
  status a ticket already has stays refused, a move back corrects a claim that turned out wrong and
  is not how a phase reports failure — a failed verification blocks the ticket at IMPLEMENTED
  (qits-592) — and **DONE is the one terminal status**: it has
  no exits, not back to VERIFIED and not to DROPPED (owner decision, qits-310 follow-up). Acceptance
  could only ever throw a done item further back than VERIFIED, which is not a flow to support.

  **`DROPPED` is the sixth word and it is not a sixth step.** It says a decision was taken not to do
  the work: nothing was implemented, nothing was verified, and nothing is expected to be. It exists
  because without it abandoned work has nowhere to go and sits where it was left — READY_FOR_DEV
  being precisely the word `work_list` advertises as ready to be picked up — so the next agent asked to take on the
  outstanding work picks up the one thing that was ruled out. It is reachable from **every status
  that is not already closed** (REPORTED, REFINED, READY_FOR_DEV, IMPLEMENTING, IMPLEMENTED,
  VERIFYING, VERIFIED) and it reopens to
  **REPORTED and nothing else**, because reviving abandoned work means asking again what it is for.
  **DONE is offered no drop**, nor any other move: it is final. The whole rule is declared once, in
  `EntityStateMachine`, and every other javadoc points at it rather than restating it. The one door
  that skips adjacency, `POST /work/transition` (`work_transition --map`), still keeps finality:
  an entity that is DONE keeps status DONE and its archetype there, while its plain fields and its
  place in the tree stay writable. No migration came with this — existing DONE rows simply stay DONE.

  **A drop says why (qits-248, epics V30).** Every move into DROPPED carries an `outcome`
  (`entities/entity/WorkOutcome`): `DUPLICATE`, `RESOLVED_ELSEWHERE` and `SUPERSEDED` name the item
  that answers for it in `supersededBy` (required — a qualified id or a UUID of the same project,
  never the item itself), `OBSOLETE`, `INVALID` and `WONT_DO` name nothing (refused). An outcome or a
  `supersededBy` on any other move is a 400, and the reopen clears both. The rules are
  `control/DropOutcome`'s, judged in `WorkEntityService.move` after the lifecycle's own 409s (never a
  `TransitionGate`: a gate sees no request), and by `EntityTransitionService` for a stated DROPPED —
  where a row already DROPPED with no outcome (the rows dropped before V30, never backfilled) may be
  restated DROPPED without one. Every kind with a lifecycle carries `supersededBy` on a DROPPED row
  (`Archetypes.isDropReference`, a status-conditioned slot), and the outcome is no registry property
  at all: the served `permitted` lists did not move, because consumers pin them element for element
  (the qits-platform-access-cli and qits-projects-frontend pacts). The epic's supersede is still the
  one operation that spawns a successor, and it records `SUPERSEDED`. Every
  machine drop states its outcome in the move: `TicketUnattendedGateTickets` drops a MAINTENANCE
  ticket `OBSOLETE`. Readers: `outcome`/`supersededBy` on every answer, `GET
  /projects/{project}/work?outcome=&supersededBy=` (the second is the reverse link), and
  `get_ticket`'s `supersedes`. The `EntityTransitioned` event does not carry the outcome.

  **A ticket names the error issue it was made from (qits-2538, epics V45).** `errorIssue`, the
  qits-observability fingerprint (`^[0-9a-f]{32}$`, `WorkEntity.ERROR_ISSUE_PATTERN`), in
  `entity.error_issue` with a partial index. A TICKET's alone: written by `POST /work` and `PATCH
  /work/{qualifiedId}` (null clears it), 400 on any other archetype and for any other value, never
  checked against qits-observability, and one issue may have any number of tickets. **Not a registry
  property**, for the tags' reasons: qits-projects-frontend's pact pins TICKET's `permitted` list at
  nine entries, so `EntitySchemas` adds it to the ticket's create and update schemas and
  `EntityWireProperties.ERROR_ISSUE` names it. The PUT-shaped transition carries it while the row
  stays a TICKET and clears it on a reshape to anything else. `getWork` answers it (absent while
  null); the list entries do not, and `GET /projects/{project}/work?errorIssue=` is the exact-match
  filter. Provider state `a ticket made from an error issue`.

  **`impetus` is the intake field and `description` is the refinement's output.** A REPORTED ticket
  has an impetus and nothing else. The impetus takes one of two shapes — *"{some error} occurs {in
  some context}"* or *"{an existing part} should be {something to introduce or improve}"* — and is
  almost always one sentence, rarely a paragraph, very rarely two; a bug's steps to reproduce may be
  included and do not count against that length. The rule exists because an impetus that grows into
  an essay is indistinguishable from the refined description and stops being a record of what was
  originally asked for. It is never rewritten by a later phase, and stays editable by triage. The
  column is nullable (V7 invents none for the rows that predate it) and required at every intake
  surface. V7 also remaps the old vocabulary: `OPEN → REFINED`, because today's ticket descriptions
  are already refinement-grade so no open ticket goes back through phase 1, and `RESOLVED → DONE`,
  because nobody verified those against the platform.
- **`created_by` and `author` are columns, and they are STAMPED.** Every other actor in this module
  lives only in the audit log. These two are duplicated onto the live rows because a ticket list
  wants a reporter and a thread wants a writer without a join per row — and they are read from the
  request identity at the seam (`EntitiesPrincipal.changedBy`), never from a
  request body, so nobody can file as somebody else. An agent's comment is the one exception to
  "principal name": its `author` is the agent id (`EntitiesPrincipal.commentAuthor`, qits-1448). An
  edit does not re-stamp either: who wrote it and who last changed it are different facts, and the
  second one is the log's.
- **The platform sets a ticket DONE, and nobody else does (qits-150).** A ticket is DONE once the
  wrapper release request carrying its branch `ticket/<qualified id>` is FINALIZED, or is withdrawn
  with `EMPTY_WRAPPER_WITHDRAWN` (its fold adds nothing to main). `control/WrapperBranchEndingListener`
  (a `BranchDeliveryStepListener`) hears the branch's ledger row go LIVE, or WITHDRAWN on that
  request, in the project's `PROJECT` repository, and after the commit tells the port
  `control/WrapperBranchEndings`; `entitieshost/TicketWrapperDone` moves a VERIFIED ticket
  (`transitionFrom` VERIFIED → DONE, as `qits-projects`) and names the request on the thread. Keyed
  on the ledger row, so a MOVED or superseded branch closes its ticket when the request that carried
  it finalizes. A ticket not yet VERIFIED is closed at its arrival at VERIFIED (`PhaseAdvance`
  reads the row, and closes at once when that move found nothing left to release), and
  `TicketWrapperDone.reconcile` (`qits.projects.wrapper-done.reconcile-every`, 10m, `off` in
  dev/test) is the floor. Two more endings count as "nothing left to release": a wrapper branch
  deleted with the last fold that carried it already in main (`DELETED_MERGED` — told at the
  deletion by `onBranchDeleted` when its lineage answer is `Lost.NOTHING`, and found by the
  reconcile on a WITHDRAWN row, or one naming a WITHDRAWN/OBSOLETE request, whose fold the git host
  says main contains, with the branch gone), and a ticket with no wrapper row and no wrapper branch
  past `qits.projects.wrapper-done.no-branch-grace` (PT15M) after VERIFIED (`NO_BRANCH`, reconcile
  only). A row in flight, a NO and an unanswered ask close nothing. The reconcile's first pass
  after a deploy is the backfill. Both doors refuse a ticket's DONE for every role, a 409
  (`EntityTransitionService.TICKET_DONE_IS_THE_PLATFORMS`) — except the status door for a ticket
  tagged `CONDITION`, which a person or the desk closes under `CONDITION_MET` (qits-1972); DROPPED
  stays open, an epic's DONE is unchanged. Every ticket move out of IMPLEMENTED into VERIFYING or VERIFIED passes the
  `QUALITY_CHECKS` gate (`control/QualityChecksGate` over `Instance<QualityCheck>`, none yet), so the
  step is empty and every ticket passes it.
  **The read door** (qits-1873) is `GET /projects/api/projects/{project}/wrapper-closings`
  (`api/WrapperClosingsController`, `listWrapperClosings`, `getBranchDeliveries`' roles; id or
  slug, unknown 404): `{closings: [{ticket, branch, verdict, step, requestId, requestQualifiedId,
  requestState, approval, version}]}`, one per VERIFIED ticket by number. `verdict` is
  `TicketWrapperDone.Verdict`, classified beside the close rules from the same facts: `NO_REQUEST`
  (no wrapper, no row, a PUSHED row), `CLOSING` (`endedOnTheLedger`), `UNPROVEN` (`rowEnded`
  without it — only the reconcile's git-host proof can still close it), else `IN_FLIGHT`.
  `approval` is `ReleaseRequests.approvalStates`, the release-request read's derivation. No git
  host is asked. Provider state `a project with VERIFIED tickets in every wrapper verdict`.
- **An agent can make the transition.** `work_status` reaches `POST /work/{id}/status`, because
  resolving a ticket is a statement about work that is done — which the agent that did it is the one
  who knows — and every move an agent makes is reversible (only DONE is final, and nobody asks for a
  ticket's: below), so a wrong answer costs a click. A dispatched epic's phases end with the agent's claim the same way
  (see "Epic lifecycle"). `work_comment_update` is there for the front desk's sake — an agent that
  came back knowing more corrects its own earlier note rather than stacking a contradiction under
  it — and it obeys the rule above rather than bending it: an edit moves `updatedAt` and never
  `author`, and only the author may make it (qits-1448). A read-only surface gets none of the write tools. Deleting is not an agent's door,
  since an agent that could delete what it disagrees with could erase the record of its own mistake.

**`AuditEntry.epic_id` is the subtree key, not a foreign key**, and tickets are what make that
visible: a `TICKET` row and every `COMMENT` row under it carry the *ticket's* id there, so
"the whole history of this thing" stays one indexed query and still answers after the live rows are
gone. The column is not renamed — renaming it across an applied lineage and a live log buys a better
word and nothing else. V4 also widens `auditentry`'s entity-type check constraint, which V1 wrote
inline and unnamed, so the drop names postgres' derived `auditentry_entity_type_check` and the
replacement is named `ck_audit_entity_type`.

**Comments read oldest first** (`created_at`, id tie-break) — the opposite of the audit log's
newest-first, and deliberately: a log is scanned from the top, a conversation is read from the
start.

**One thread per entity, of every archetype (qits-551).** The ticket's thread was the only one, so
an agent implementing a REFINED epic — scope and dossier frozen by `requireReported` — had nowhere to
write but its chat reply. The freeze stays; the thread is the writable log beside it. Epics V20
renamed `TicketComment` to `entity_comment` (`ticket_id` → `entity_id`, the FK already named
`entity (id)` since V12) and the audit word `TICKET_COMMENT` to `COMMENT`, rows included; the
snapshots already written keep their `ticketId`. What rides with it:

- **Doors:** `GET/POST /work/{qualifiedId}/comments` and `PATCH/DELETE
  /work/{qualifiedId}/comments/{commentId}` (`WorkCommentController`, a comment of another entity a
  404). `{qualifiedId}` is the UUID **or** the qualified id
  (`qits-551`), resolved by `entitieshost/EntityIdResolver` — the id first, then the grammar,
  because a UUID whose last group is all digits parses as a qualified id; `CommitSubjectEntities`
  keeps the grammar and delegates its lookup there. The PATCH is a JSON merge patch read as a
  `JsonNode`, like `PATCH /work/{qualifiedId}`, and `body` is its only property: `{}`, null, blank, a
  server-owned or unknown property are one 400. It never moves `author`, and **only the author
  edits** (qits-1448): a caller is exactly one author (qits-3423) — its agent id with an `agent`
  claim, else its principal name — and one whose author is not the row's `author` is a 403 `Only
  the comment's author may edit it.` — admins included; a null author is nobody's. Order: 404 entity, 404 comment, 403 project, 403 author, 400 patch.
- **An agent's comment is authored by its agent (qits-1448).** A bearer carrying the `agent` claim
  (a uuid, qits-1213) stamps `author` with it (`EntitiesPrincipal.commentAuthor`), and the agent's
  work item is resolved at write time (`WorkspaceAgentLookup`) into `entity_comment.author_work_id`
  (epics V31, no FK). The wire adds `authorAgentOf` (that row's qualified id, read-time, null when
  unresolved or gone) and `editable` (whether this caller may edit it); both are server-owned in the
  patch. The audit row's `changedBy` stays the principal. In-service writers keep the 3-arg
  `EntityCommentService.addComment`, which stamps `author = changedBy`. The block door's remark is
  authored the same way (qits-3423, `EntityBlocks.apply` six-argument form); `blockedBy` and the audit
  actor stay the principal.
- **A comment through the door tells the item's agent (qits-1448).** After `POST
  /work/{qualifiedId}/comments` commits, `api/CommentTurns` hands one `WorkspaceAgentTurns` turn,
  `(<who> just commented on <qualifiedId>)`, to the agent of `auditRootOf(entity)` (a task's comment
  reaches its epic's agent; the text names the task) on a `ManagedExecutor` with no context, so the
  POST never waits on the 30 s hop. `<who>` is `<authorAgentOf>'s agent`, else the token's `name`,
  `preferred_username`, the principal, `someone`. An agent's comment on its own root item, or one
  whose agent could not be resolved, tells nobody (fails closed: no self-turn loop). Nothing is
  written on the thread about it; INFO when spoken, DEBUG on `NO_AGENT`, WARN otherwise. The
  in-service writers (`PhaseAdvance`, `EntityDispatch`, `EntityBlocks`,
  `TicketUnattendedGateTickets`) call the service directly and tell nobody.
- **The old REST doors are deleted (qits-976)** — `GET/POST /tickets/{id}/comments`, `PUT/DELETE
  /ticket-comments/{id}`, `GET/POST /entities/{id}/comments` and `PATCH/DELETE
  /comments/{commentId}` all answer 404 (`RetiredEntityDoorsTest`).
- **Central server:** `work_comment_create` and `work_comment_update` write the thread;
  `work_details` carries it.
- **Audit key:** the entity's own id for a root, the epic's for a feature or a task
  (`WorkEntityService.auditRootOf`). A delete removes every comment in the subtree in-service,
  **before** any row goes — the audit write flushes, and a row already deleted would have cascaded
  its comments away with no trace.
- **Hint:** `ProjectChangeHint.Topic.of(archetype)` — `TICKETS` for a ticket, `EPICS` otherwise.

The SSE topic is its own (`ProjectChangeHint.Topic.TICKETS`, `tickets` on the wire) and every ticket
mutation and every write on a ticket's thread fires it, through `TicketsTopicHints` — a sibling bean to `EpicsTopicHints`
rather than four more methods on it, because the two announce different channels. Firing on `EPICS`
would redraw a board because somebody commented on a bug.

**A ticket can be handed to an agent, through the one dispatch path every lifecycle archetype
shares** — `POST /projects/api/work/{qualifiedId}/dispatch` (`projects/api/EntityDispatch`, qits-394; see
"Epic lifecycle" for the route, the FLOW/PHASE bit and the read). The old ticket door,
`POST /projects/api/tickets/{id}/dispatch-agent`, was removed in qits-399. It asks for the ticket's
agent on `ticket/<qualified id>` at the project's **wrapper** — a ticket names no repository, so the
whole estate is the answer — over the `control/WorkspaceAgentDispatch` port (qits-1152: the agent
is keyed by the work item and placed in a workspace slot). It lives in `projects.api` because it needs `domain` (the project, the wrapper, the port) and
the **entities jar depends on `domain` nowhere and must keep not depending on it**; the service layer
may cross, which is the crossing the `projects.api` `/work` controllers (`WorkDispatchController`,
`WorkWorkspacesController`) already make. `EntitiesPrincipal` is
public for that one caller rather than copied into a second package.

Three things travel with it:

- **The workspace is told what it is for, and is given no goal.** The dispatch carries the ticket's
  **id** (`WorkspaceAgentDispatch.Subject.ticket`) and no preamble. It used to render the whole row
  into the workspace goal — `# Ticket: <title>`, a type/status/assignee/reporter line, the
  description — and that copy served no reader well: the instruction sends the agent to read the
  ticket *live* with `work_details`, so the prose was stale by construction, and on the workspace page
  it buried the one fact a person scanning the list wants. **With this and the refinement's own
  removal (V22), no stored render of a row is left on the platform.** qits-workspaces carries the id
  as a field (`workspace.ticket_id`, its `V5`) and resolves it with nothing; the workspaces SPA
  composes the link, because that needs the platform's public origin, which the browser has and no
  service here holds a key for.
- **The agent's first turn is `api/PhasePrompts` and the ticket's STATUS picks it.** Three
  ticket templates (an epic has its own three, over the same status→phase rule), one per phase — REPORTED starts refine, READY_FOR_DEV starts implement, IMPLEMENTED starts
  verify — and REFINED (a person schedules it, qits-887), VERIFIED, DONE and DROPPED render
  **nothing**, so the door answers **409** naming the
  status and stands no workspace up (the refusal runs before the port is asked for anything). The
  same emptiness is what makes a transition into DROPPED deliver no turn and say nothing on the
  thread: one switch answers both. The prompt is
  never passed in: pressing "assign agent" on a half-finished ticket **resumes** it at the right
  phase instead of starting it over, and there is exactly one place mapping a status to words.
  Each template's own load-bearing sentences are argued in its javadoc; four rules span all three:
  - **Refine writes into the ticket's `description` with `work_update`** — not a comment, not a
    file in the tree — and uses `work_dossier_put` against the ticket where prose cannot hold it.
    Its hardest job is **refusing to implement**, stated as the phase's boundary with its reason,
    because an agent that has just found the bug wants to fix it.
  - **Implement comments as the work goes with `work_comment_create`**, which deliberately replaces
    "keep one comment current" (the epic asks for a thread, not a scratchpad); **releasing is the
    goal** — released and deployed, not merged and not a green build; and **DO NOT INTEGRATE THE
    WORKSPACE**, in the imperative, because verification happens in that same workspace after the
    release and today's threads still carry the opposite sentence.
  - **Verify verifies ON THE PLATFORM**, and reads the relevant code changes only where the
    situation is conceptually unreproducible — the order of those two is the design, so the fallback
    is never the easy path. A failure is `work_block` with what still occurs — the ticket stays
    IMPLEMENTED, nothing moves back — and closing is the platform's (qits-150, below).
  - **Each ends the same way** (qits-592): `work_status` to `<next>` as the agent's claim, or
    `work_block` with what is missing or what was found. There is no comment-only arm — a
    comment is invisible to everything that hands out work — and `DROPPED` is **not** the answer
    either, because dropping asserts a decision nobody took. Each turn stays within 900
    characters and copies no rule from a tool description or the flow brief.

  The phase prompts name only tools of the central `qits` server, which every shipped surface
  attaches. A surface with `epic.autonomous` or `ticket.dispatch` is read-only: the harness appends
  `agentReadOnly=true` to the `qits` URL, and the server then serves no write tool. A prompt that
  ends with `work_status` or `work_block` therefore needs a surface that is not read-only.
- **A dispatch that succeeded stamps the thread, naming the phase it started (and, for a PHASE-mode
  press, that the run stops after it); one that failed writes nothing.** The comment is
  stamped from the caller's identity like any other, and a re-dispatch that qits-workspaces answered
  `SKIPPED_RUNNING` says it found an agent already working rather than claiming a second one — and
  names no phase, because that agent was started for whatever the status said then. A
  failure surfaces on the door instead — 502 from the far side, 503 with no workspaces context at all
  — because a comment saying an agent is on it when none is would be worse than the error.

**A transition starts the next phase by itself — when the run was dispatched as a flow — and the
transition is the whole trigger.** `projects/api/PhaseAdvance` (application-scoped,
`afterTransition(entity, statusBefore, changedBy)`; `TicketPhaseAdvance` until qits-394) is called by **every**
lifecycle transition surface — `entities/api/WorkEntityDoors.move`, behind `POST
/work/{qualifiedId}/status` for every archetype (it was `EntityRoutes.move`, behind the per-archetype
transition routes, until qits-976) — *after* the move is recorded and outside its
transaction, exactly where it fires its hint. It delivers the next turn only when the
entity's `dispatch_continues` says the last press asked for the whole flow; a PHASE run stops there,
silently, and waits for the next press. It reads `PhasePrompts.startedBy` and **adds no second table
and no second switch**: the prompt for a status is the work that starts from it, so a
move back from IMPLEMENTED to IMPLEMENTING — a correction, not a failure path — gets the *implement* turn and a close to DONE
gets nothing. Direction is consulted once (qits-749): the platform's "phase started" moves,
READY_FOR_DEV → IMPLEMENTING and IMPLEMENTED → VERIFYING, push nothing when made by hand, because each
says the phase already started. **And a person's scheduling, REFINED → READY_FOR_DEV, pushes nothing
either (qits-887)**, even with a FLOW workspace standing: it is an approval, and starting the work is
the next press. A FLOW refine that lands REFINED delivers nothing (REFINED starts no phase) and, when a
workspace stands on the branch, says *"Refined; waiting for a person to schedule it (READY_FOR_DEV)."*
so the run does not end silently. And a FLOW hand-off whose implement or verify turn was spoken moves the entity on to
IMPLEMENTING or VERIFYING itself, through `WorkEntityService.transitionFrom`, never
a route — as the dispatch press does (`EntityDispatch`). It hangs off the transition and off nothing else — not
assignment, not a comment, not a release.

- **VERIFIED asks for the release of the work item's branches** (qits-1152, reworked by
  qits-1218). It is gated on the work item having had **any** agent, in any state: none at all is
  an item walked through by hand and asks for nothing ("No agent is working on this …"). An
  OBSOLETE agent is not one whose branches are all gone — it becomes OBSOLETE as soon as **any one**
  of them is released — so the candidates are (1) every branch the git host lists
  (`control/BranchListing`, shipped as the `@DefaultBean` `RepositoryBranchListing` over
  `RepositoryService.listBranches`'s `ls-remote`) in each repository of the work item's project
  that lies in the scope this side derives (`WorkBranches.isAgentBranch` over the work item's own
  wrapper branch) — which also catches a plain `git push` no push log recorded — unioned with (2)
  the pushed branches of **every** agent of the item, in scope and in a repository of its project,
  deduplicated on (repository, branch). An agent-reported branch outside that scope is left off and
  the thread says so. The listings run inside the transition request, so they fan out on a pool of `LISTING_THREADS` (8) daemon threads under one `LISTING_DEADLINE` (10 s) for all of them — ~60 repositories at ~270 ms per `ls-remote` was ~16 s in series; a repository whose listing throws or misses the deadline is logged and skipped, and results keep the project's repository order. Each candidate is
  asked for in its own repository through `ReleaseRequests.request`, which converges per
  repository, so this opens or joins one request per repository, the wrapper last. Listed or pushed
  is not still there (qits-1220): each candidate is put to `ReleaseGitHost` first
  (`api/ReleasableBranch`), and one the git host answers `no-such-branch` for (released and
  deleted), or whose head its default branch or a release pending its merge already contains, is
  not asked for and is named on the thread. Anything short of the host saying so — no git host,
  unreachable, refused — asks as before. **The work item's wrapper branch is then asked for
  always, last** (qits-1224), because the wrapper's release is what runs the estate-pins automation
  and that bumps onto the request's branch, never onto `main`: an unreleased one as any candidate,
  a released one anyway, and a gone one after creating it at the wrapper's default branch through
  `BackingBranchMerger` (the merge door with an absent target and `refs/heads/<main>` as the one
  source is a fast-forward that creates it). A creation that fails asks for nothing and says why on
  the thread. **When nothing is asked and nothing was refused** (every candidate gone or released,
  or none at all, and the wrapper branch could not be created) the workspace is handed to cleanup through
  `ReleasedBranchWorkspaces.branchReleased(wrapperRepoId, wrapperBranch, "verified", null)`: only a
  release marks an agent OBSOLETE and only an OBSOLETE agent is cleaned up, so without it the
  workspace stood for ever (qits-1223). Where a request was asked, that release resolves it; where an
  ask was refused, nothing is resolved. A move back to VERIFYING or IMPLEMENTED names each open
  request that still carries one of the ACTIVE agent's branches. Tests stage the listing through
  `testsupport/RecordingBranchListing` (a repository nothing staged lists no branch).
- **It is not on `WorkEntityService`** because the entities module has no idea what a workspace is and must
  keep not having one, and because recording a fact and calling out to a sibling service must not
  share a transaction. Both call sites wrap the call in the belt `ReleaseRequests` carries: the port
  must not throw, and a throw is a port bug that may not touch a transition that already happened.
- **`projects/api/EntityWorkspaces` is where the wrapper and the branch are resolved**
  (`ticket/<qualified id>` or `epic/<qualified id>`), for the dispatch path and the hand-off's
  sentences alike. The hand-off itself finds the agent by the work item's id, never by the branch. `require` carries the dispatch door's 409 unchanged; `find` answers
  empty for the caller that has nobody to refuse.
- **What lands on the thread is what actually happened**, stamped from the caller like the dispatch
  comment (the stamp is passed *in*): *"Started the implement phase: the agent working in the workspace on
  `ticket/x` was told."*, or *"…no agent was running in the workspace on `ticket/x`, so one was
  launched to take it."*, or *"Could not start the verify phase: &lt;reason&gt;. The ticket is
  IMPLEMENTED and nothing is running on it."* — which claims nothing about an agent. **A ticket with no
  workspace gets no comment at all**, and so do a project with no wrapper and an absent port: in all
  three there is nothing standing to speak to, and a person walking a ticket through by hand must not
  have their thread filled with "there was nobody to tell". The `TICKETS` hint fires only where a
  comment was written.

## Front desks (qits-767)

**A project's agent container is a front desk now, and this service no longer starts it.** A desk
is a `front_desk` row (V37) that runs under a **DESK lease on an execution target** (epic qits-1481,
qits-1551, V62): qits-system grants a DESK slot of one of its targets, and that target's
`qits-system-runner` runs the container. `service/…/deskhost/` is the desk, `service/…/targethost/`
its lease. **The front-desk runners are gone** (qits-1551): `DeskRunnerSocket`
(`/projects/runners/socket`), `DeskRunnerRegistry`, the codec, install script, login command,
`DeskRunnerWork`, `FrontDeskWork`, `FrontDeskEstates`, `DeskRunners`/`DeskRunner`/`DeskRunnerDto`,
`DeskRunnerController` (`/projects/api/runners/**`), `DeskRunnerCommissionReconcile`, the
`desk_runner` table, the `qits-projects-desk-runner-protocol` and both qits-runner-javalib
dependencies, and every `qits.projects.desk-runner.*` key — `LegacyRunnerClientsTest` keeps it so.
**The direct path is gone too** (qits-767): `AgentContainers`, `ContainerRuntime`,
`ContainersAgentRuntime`, `AgentContainerFactory`, the idle and stale-image sweeps,
`AgentCommissions`/`AgentCredentials`/`AgentCredentialReconcile`, `IdpAgentCredentials` and the
`agent_credential` table (dropped by V38) — `DirectAgentPathRetiredTest` keeps it so. The
agent-container doors keep their paths:

| route | behaviour |
| --- | --- |
| `POST …/agent-container/ensure` | creates the row if absent, stamps demand, clears a lease failure (an explicit Start tries again), recomputes desired, asks for the lease, answers the state |
| `POST …/agent-container/stop` | ON_DEMAND: clears the demand, so desired is STOPPED and the lease is ended (the work volume is kept on the target). ALWAYS_ON: **409** `{"error":"FRONT_DESK_ALWAYS_ON"}` |
| `GET …/agent-container` | the state; `+ qits:agent`. Every door here binds every caller but `qits:admin`, `qits:admin-agent` and `qits:system` to its token's `project` (`AgentAccess.requireCallerProject`, qits-3454): the desk-admin with or without `qits:desk`, and an agent on the read |
| `DELETE …/agent-container` | row deleted, lease ended and, once ENDED, the work volume `desk-<projectId>` purged, every token revoked; 204. A wanted desk is created afresh and leased by the next sweep |

- **Desired state** (`FrontDeskDemand`, a list of `FrontDeskDemandSource` beans): RUNNING while the
  project is `ALWAYS_ON`, its delivery loop is enabled (`DeliveryDemand`, epic qits-1440), or
  `last_demand_at` is inside `qits.projects.agent-idle-timeout` (PT4H).
  Demand is the ensure door and the daemon frames `AgentDaemonRegistry` counts as use, at most once
  a minute per project and only on a wanted desk. `FrontDeskSweep` (`agent-idle-sweep-interval`,
  and at boot, NORMAL mode) creates the row of every ALWAYS_ON project, clears a lease failure (so a
  FAILED lease is tried again once an interval, never in a loop), recomputes desired and brings the
  lease in line; the project.yml flip does the same at once (`FrontDeskHooks` implements
  `FrontDeskLifecycleChanged`).
- **The lease** (`targethost/DeskLeases`, over `targethost/SystemLeases` → `HttpSystemLeases`, a
  `java.net.http` client of `qits.system.url` with `Map`s and no DTOs, bearer the `qits` oidc
  client's through `SystemBearer`): every change to a desk's desired state ends in
  `DeskLeases.apply`. A wanted desk with no lease gets one: its `agent-container` token is minted
  through `FrontDeskTokens` immediately before, stored in `token_*` (the previous lease's token is
  given back first), then `POST /system/api/leases` with `slotType DESK`, `ownerRef <projectId>`,
  `workKey desk-<projectId>`, `priority 0` and the spec `FrontDeskSpecs.compose` made. An unwanted
  desk's lease is ended (`DELETE /system/api/leases/{id}`); its token goes when the lease is over.
  A refusal about the request (4xx but 409) is FAILED `TARGET_REFUSED: …`; anything else (a 409
  `LEASE_EXISTS`, no answer) waits and the reconcile asks again.
- **What a lease's state does** (`DeskLeases.observe`), from qits-system's `TargetLeaseChanged`
  (owner `qits-projects`, slot type DESK; `targethost/TargetLeaseEvents`, a live
  `QitsEventListener` binding the local record `targethost/TargetLeaseChanged`, which
  `bus/EventWireReflection` registers) and from the reconcile every
  `qits.projects.target-leases.reconcile-interval` (PT30S; `off` in the suites). `reported_state`
  holds the lease's state, `lease_detail` why a QUEUED lease waits, `target_id` its target:

  | lease | desk `runtimeStatus` |
  | --- | --- |
  | none, wanted / QUEUED | `QUEUED`, the lease's `detail` answered as `failureDetail` |
  | GRANTED | `PROVISIONING` — for as long as the cold pull of the multi-GB image takes; nothing times a grant out |
  | RUNNING | `RUNNING`, and only then; a legacy desk's `legacy_placement` entry is deleted |
  | EXITED | token given back, lease ended; a desk still wanted asks for the next lease |
  | FAILED | `FAILED` with the target's detail, token given back, lease ended; retried by the sweep or a person's Start |
  | ENDING / ENDED | lease cleared off the row at ENDED, token given back; a wanted desk asks again |

  A desk is found by its lease id, never by the owner ref. **The reconcile never ends a lease from
  a listing that predates it** (qits-workspaces' qits-1532 fix, copied): the desks that name a
  lease are read first, then `GET /system/api/leases`; a snapshot lease the listing lacks is asked
  for directly and only a 404 is ENDED; an unreadable listing moves nothing; a live lease no desk
  names in a fresh read, older than two minutes, is ended. **RUNNING is only ever a lease's word**:
  a desk with no lease reads QUEUED or STOPPED, so a desk whose container is gone never reads
  RUNNING (qits-1592's lesson; V62 cleared every runner report). `UNAVAILABLE` is no longer
  answered. The answer carries `targetId`; `runnerId` and `runnerName` are gone.
- **Legacy adoption.** V62 copied every desk a runner held into `legacy_placement` (the runner,
  its recorded `engineId` and `hostname`, its name) before dropping `front_desk.runner_id` and
  `desk_runner`. Such a desk's first lease adopts `qits-projects-desk-runner-desk-<projectId>-
  <oldRunnerId8>` (container and volume) and is pinned to the target whose engine id, else host
  name, else name matches; with none installed yet it waits QUEUED, saying for which target, and
  keeps its token (its old container still runs on it). RUNNING deletes the entry; the name stays
  in `adopted_volume` and every later lease adopts it too. An entry naming nothing to find the node
  by starts unpinned on a fresh volume, at WARN.
- **The retirement's boot one-shot** (`targethost/LegacyRunnerClients`, NORMAL mode, idempotent)
  deletes every idp client and token of the kinds `desk-runner` and `desk-runner-registration`
  through `idphost/IdpClients` (what is left of `IdpRunnerCommissioner`: client listing and delete,
  token listing and delete, no commissioning). **It only gives credentials back**: nothing in this
  service can send a runner `Retire{DELETED}` or a 1008 `RUNNER_DELETED` close, on which the runner
  toolkit purges every container and volume it holds (qits-1592). The kinds go from qits-idp in a
  later release.
- **The spec** is `FrontDeskSpecs.compose`, pure and golden-tested (`FrontDeskSpecsTest`); its
  `spec_hash` is SHA-256 over canonical JSON (sorted keys, env included). `FrontDeskSpecRoll`
  (`agent-stale-sweep-interval`) rolls a leased desk onto a new spec — `PUT
  /system/api/leases/{id}/spec`, on which the target recreates the container — only while the
  lease is not RUNNING or the desk is quiet (`agent-stale-quiet-window`) — except a front-desk
  settings change (qits-1514): the `front_desk.lifecycle`/`front_desk.delivery` hooks set
  `roll_requested_at` (V51) and roll the desk at once unless a turn is actually running (BUSY;
  WAITING does not hold it up — qits-1514), else on the next pass after the turn ends; the quiet
  window does not apply to a requested roll. The image is `registry.qits.<d>/qits/project-agent:<pin>`
  (the pin rule moved here: the override, else `ProjectAgentImage.VERSION`); `user` is
  `qits.projects.agent-user`, else the host uid; memory and swap `agent-memory-limit`, then
  `agent-pids-limit`, `agent-cpus`, `agent-oom-score-adj`. Mounts, network, init and restart policy
  are the target's DESK slot policy, which also owns `HOME`, `CLAUDE_CONFIG_DIR` and `BUILDKIT_HOST`
  and FAILS a spec naming one (`FrontDeskSpecs.POLICY_OWNED_ENV`). A blank, dotless or `localhost`
  `qits.domain` refuses to compose: FAILED `EDGE_PLANE_UNCONFIGURED`.
- **Stale resolvers** (qits-2091, qits-2230). The runner decides a lease container's DNS resolvers
  only at create, so a desk leased before its node's qits-dns or tunnel answered keeps public
  DNS for life; qits-system says so as the lease's `resolversStale` (with its refresh counter
  `generation`). The reconcile's `listLeases` (and its `getLease` fallback) keeps what it read per
  lease in `DeskLeases` — in memory, no column; a `TargetLeaseChanged` says nothing of it and
  changes nothing. `FrontDeskSpecRoll`'s pass, for a desk whose spec is current, refreshes a
  RUNNING lease that reads stale (`DeskLeases.refreshResolvers`, `POST
  /system/api/leases/{id}/refresh`: the container recreated on the same work volume, every
  process in it restarted) **between turns, under the requested roll's rule** (`turnRunning`: only
  a BUSY turn holds it back; WAITING and recent use do not, qits-2230) — a desk behind a dead
  resolver is broken now, no MCP and no private names, which is as urgent as a
  settings change. One pass decides both, so a refresh and a roll never race: a desk that rolls is
  not refreshed (the roll recreates the container too), and a listing read within
  `DeskLeases.ROLL_SETTLE` (2 min) of a roll is not believed. A refresh is one INFO line (project,
  lease, generation, `resolvers stale`); a refusal (409 `LEASE_NOT_RUNNING`) is an INFO and the
  next pass asks again. A lease still stale at the generation its refresh answered is left alone
  for `qits.projects.target-leases.refresh-cooldown` (PT30M) after that refresh — the runner's
  report may lag — and past it may be refreshed again, still only between turns.
- **The token** is one `qits_tok_` per lease (`FrontDeskTokens`, idp kind `agent-container`,
  claims `{project}`, `gitRefs []`), minted immediately before the lease is asked for and revoked
  once it is over (EXITED, FAILED, ENDED), on DELETE and on project deletion
  (`ProjectFrontDeskRemoval`); `FrontDeskTokenReconcile` reaps unclaimed ones, and a desk token held
  by a desk with no lease (and no legacy entry) counts as unclaimed: it is cleared off the desk and
  revoked. A failed mint is FAILED `TOKEN_UNAVAILABLE: …` and the next pass mints it again.
- **The delivery token** (epic qits-1440, V48) is a second `qits_tok_` per desk, idp kind
  `desk-delivery` (`qits:agent` + `qits:desk`), claims `{project}`, `gitRefs []`, held in
  `front_desk.delivery_token_*` only while the project's `front_desk.delivery.enabled` is true:
  `FrontDesks.syncDeliveryToken` mints it (on the project.yml flip, at row creation and every
  sweep) and revokes and clears it when the loop is off; it goes with the desk, and
  `FrontDeskTokenReconcile` reaps unclaimed ones of its kind too. A failed mint is a WARN, not
  FAILED: the desk is usable, the loop just has no credential until the sweep mints it. The sweep
  also creates the desk of a project whose loop is enabled, as it does for `ALWAYS_ON`. Since
  qits-1482 it is in **no** environment: it travels only in the `sessionCredentials` frame, under
  `front-desk` (see "The sessions' credentials ride the control socket" below).
- **The session token** (qits-1482, V49) is a third `qits_tok_` per desk, idp kind `desk-session`
  (`qits:agent`), context id and claim the project, `gitRefs []`, in `front_desk.session_token_*`.
  The delivery loop runs in the front desk itself (owner ruling 2026-10-22: one session, no second
  desk), and this token is what the desk's own sessions are to run on, a principal other than the
  daemon's. `FrontDesks.mintSessionIfMissing` mints it beside the desk token (at row creation and
  every sweep); it is revoked with the row (DELETE, project deletion, `removed` of an unplaced row)
  and `FrontDeskTokenReconcile` reaps a live `desk-session` token no row's `session_token_id` names.
  It is in **no** environment: it reaches the daemon only in the `sessionCredentials` frame, under
  `desk-agents` always and under `front-desk` while the loop is off (below). A failed mint (an idp
  that does not know the kind yet) is a WARN and leaves the desk usable.
- **The legacy one-shot** (`LegacyAgentPlaces`, boot, NORMAL mode, on a virtual thread, idempotent)
  clears what the direct path left: every project's `owner/project-agent/<projectId>` place is
  deleted with its volumes (404 is done; any other failure is a WARN the next boot retries), every
  idp client of kind `agent-container` is deleted, and a `qits_project_<projectId>` volume that
  survives its place is named in a WARN for a person — there is deliberately no volume door. It is
  the one production class left naming the `project-agent` workload.
- **Binding**: `AgentControlSocketAccess` admits only the desk's `token_subject` or a non-`tok-`
  `qits:system` caller, and never lets another identity replace a live admitted socket (409,
  qits-3454); `DaemonStreamRoute` requires a `tok-` subject to be the desk's `token_subject`; the dial-back requires an authenticated caller (the nonce stays the
  second factor). `SocketBearerLifetime` keeps `/projects/daemon/*` and `/projects/daemon/stream/*`
  open past the five-minute JWT a `qits_tok_` arrives as (idp's
  `qits.idp.token-introspection-jwt-ttl-seconds=300`), for `tok-` subjects.

**The desk's environment, exactly** — and nothing else: no `QITS_COMMISSIONED_*`, no
`*_AUTH_TOKEN_URL`, no `*.internal`, `-qits-` or `.localhost` value (the golden test asserts the
belts).

| name | value |
| --- | --- |
| `TZ` | `qits.projects.agent-timezone`, only when set |
| `QITS_PROJECTS_DAEMON_URL` | `wss://projects.qits.<d>/projects/daemon/<projectId>` |
| `QITS_PROJECTS_DAEMON_API_BASE_PATH` | `/projects/container/<projectId>/` |
| `QITS_PROJECTS_DAEMON_PROJECT_ID` | `<projectId>` |
| `QITS_PROJECTS_DAEMON_REPO_NAME` | the wrapper, `<slug>-<slug>` |
| `QITS_PROJECTS_DAEMON_GIT_BASE` | `https://githost.qits.<d>/git` |
| `QITS_PROJECTS_DAEMON_API_TOKEN` | `qits.projects.daemon-api-token` |
| `QITS_PROJECTS_DAEMON_API_PORT` / `_HOOKS_PORT` | `13338` / `13337` |
| `QITS_PROJECTS_DAEMON_CLAUDE_MOUNT` | `/claude-home` |
| `QITS_PROJECTS_DAEMON_AGENT_CONFIGURATION_PATH` / `_AGENT_CONFIGURATION` | `qits.projects.agent-configuration-path` and the resolved document (both or neither) |
| `QITS_PROJECTS_DAEMON_LIFECYCLE` | `ALWAYS_ON` or `ON_DEMAND` |
| `QITS_PROJECTS_DAEMON_DELIVERY` | `on` or `off`: the project's `front_desk.delivery.enabled` |
| `QITS_TOKEN` / `QITS_TOKEN_SUBJECT` | the desk's `token_value` / `token_subject` |
| `QITS_DOMAIN` | `<d>` |
| `GIT_CONFIG_GLOBAL` | `/etc/qits-gitconfig` |
| `QITS_GIT_AUTH_HOST` | `githost.qits.<d>` |
| `QITS_PLATFORM_MCP_URL` | `https://mcp.qits.<d>/mcp` |
| `GIT_AUTHOR_NAME/EMAIL`, `GIT_COMMITTER_NAME/EMAIL` | `GitIdentity` |
| `KIMI_CODE_HOME` | `/claude-home/.kimi-code` (`CLAUDE_CONFIG_DIR`, `/claude-home/.claude`, is the DESK slot policy's since qits-1551) |
| `MAVEN_OPTS` | `-Dmaven.repo.local=/caches/m2` |
| `npm_config_store_dir` | `/caches/pnpm/store` |
| `QITS_WORKTREE_COMMANDS` | `false`: the `qits worktree` group refuses in the desk and in every refinement room, which is a session of the desk (qits-2982) |

`QITS_DELIVERY_TOKEN` / `QITS_DELIVERY_TOKEN_SUBJECT` were in this table until qits-1482 and are
gone on purpose: no session's token is in the environment, which every process under the
container's uid can read. `FrontDeskSpecsTest` asserts their absence with the loop on.
`QITS_PROJECTS_DAEMON_DELIVERY_INTERVAL` (`front_desk.delivery.interval`, the daemon's tick) left
it with qits-1597 (owner ruling 2026-10-24): the delivery desk has no timer and runs only when a
person prompts it, so there is no interval to state. The setting went with it — `Project`'s
`delivery_interval` column (V56), `DeliverySettings.interval` and the wire's
`ProjectDeliveryDto.interval` — and an `interval:` a project.yml still carries is ignored like any
unknown key.

`front_desk.delivery.max_running` went the same way in qits-2728, once qits-2573 had made the
desk's slots the targets' derived workspace capacity and nothing read the setting any more:
`DeliverySettings.maxRunning`, `Project.deliveryMaxRunning` and the wire's
`ProjectDeliveryDto.maxRunning` are gone, and a `max_running:` a project.yml still carries is
ignored like any unknown key, whatever value it holds. Because `DeliverySettings` no longer holds
it, a wrapper that still says 5 is not a moved delivery setting and rolls no desk. The
`delivery_max_running` column stays one release longer, unmapped (`not null default 2` fills it on
insert), and the next release drops it: see "Expand/contract" under "Schema changes". The retired
brief and guide texts (`QITS_2573_PRE_DELIVERY_DESK_PROMPT`, `QITS_2573_DESK_GUIDE` and older)
keep their `max_running` wording, because the boot rollout matches stored rows against them
verbatim.

### Prompting the desk and reading its last answer (qits-1572)

`api/ProjectFrontDeskController`, `qits:admin`, `qits:admin-agent` and (epic qits-1621)
`qits:desk-admin` only — a plain `qits:agent` and a desk holding only `qits:desk` are 403, the read
included (`AgentReadAccessTest`'s one
`ADMIN_ONLY_READS` entry says why):

| route | proxies to the daemon |
| --- | --- |
| `POST /projects/api/projects/{projectId}/front-desk/prompt` `{text}` (`promptFrontDesk`) | `POST <base>front-desk/prompt` |
| `GET /projects/api/projects/{projectId}/front-desk/last-answer` (`getFrontDeskLastAnswer`) | `GET <base>front-desk/last-answer` |

`<base>` is `ContainerProxyPath.base(projectId)` (`/projects/container/<projectId>/`), because the
daemon serves its API under the address it was told is its own. Both go down the reverse tunnel
through `agenthost/DaemonApiClient` — the hop `AgentCapabilityRelay` makes, lifted out of it so there
is one tunnel client: `tunnels.originFor`, `Authorization: Bearer <daemon-api-token>`, the authority
pinned to `localhost:<daemon-api-port>`, and the exchange composed and awaited once (the relay's
javadoc says why each matters). The daemon's 200/400/404/409/429 bodies pass through **verbatim**.
This service adds: **400** `{reason}` for blank text, before anything is proxied; **404** for an
unknown project; **503** `{reason}` for no connected daemon, a failed hop, or an answer outside the
daemon's contract (a 5xx, an empty body); and **409** `{reason}` for a daemon too old for the routes —
its router's 404 is `{"message":"No such endpoint"}`, which carries no `reason`, while the daemon's
own 404 (last-answer, no kept command) always does. 409 rather than 503 because nothing is down: the
spec roll onto the pinned daemon resolves it, not a retry. That reading is
`agenthost/FrontDeskPrompter`'s since qits-1604 (`classify`, `unreachable`), shared with the desk
trigger sweep below, which asks it for a typed outcome (`prompt`) instead of a response.

**The prompt door prefixes the brief pointer** (qits-1734): the daemon is handed
`DeskBrief.pointer(<desk variant's guide-hash now>) + "\n\n" + text`, never the person's text
alone, so the desk re-reads its guide before answering whenever it moved. The blank-text 400 is
decided on the person's own text, before the prefix.

### Named agents (qits-2154)

**A named agent is a further kept Claude session in the desk's container**, beside the desk's own,
with its own name, surface (its briefing), credential and session, tied to no work item.
`control/NamedAgents` is the closed registry and every project has every name: `desk` is the front
desk itself (its `front_desk` row, its keeper, its `front-desk/*` doors, all unchanged) and
`ui-builder` runs on surface `project.ui-builder` (`AgentSurfaceDefaults.PROJECT_UI_BUILDER`,
briefed by `UI_BUILDER_PROMPT` since qits-2156: the page, the `qits ui-builder` reads, pitching,
filing and the `<opened-context>` block the page's Insert page context pastes into its input
since qits-2499; qits-2154's placeholder and qits-2156's brief are kept as
`QITS_2154_UI_BUILDER_PROMPT` and `QITS_2156_UI_BUILDER_PROMPT`, and `AgentBriefRollout` rolls an
unedited row forward; never the desk's brief, skills or triggers). The session key on
the control socket is `agent:<name>`, spelled by qits-projects-daemon's protocol `NamedAgents`
(capability 4: `namedAgentKey`/`namedAgentName`), which the hosts call; the registry holds no copy,
only names that protocol's `NAME` admits (`NamedAgentsComposeTest` checks each).

- **The row** (`named_agent`, V76, `@Uncaused`): `(project_id, name)`, `surface`, `session_id`,
  `token_*`, `last_demand_at`, `pending_prompt`, `created_at`; created on the agent's first prompt or start,
  dropped with the project (`FrontDeskHooks.projectDeleting` revokes the tokens first, the FK
  cascades). The desk never has one.
- **The token**: one `qits_tok_` per row, idp kind `named-agent` (`qits:agent` only, claims
  `{project}`, `gitRefs []`) through `FrontDeskTokens.mintNamedAgent`/`revokeNamedAgent`. In no
  environment: `DeskSessionCredentials.compose` carries it under `agent:<name>`. A failed mint is a
  WARN and the next prompt mints again; `FrontDeskTokenReconcile` keeps every token a row's
  `token_id` names and reaps the other live `named-agent` tokens (5 min grace).
- **The session** (`RefinementSessions.compose`): `agent:<name>`, its surface, RUNNING,
  `resumeSessionId` = `session_id`, no entity — only while `last_demand_at` is inside
  `agent-idle-timeout` and only to a daemon whose `hello` said
  `AgentDaemonRegistry.NAMED_AGENTS_CAPABILITY` (4). Outside the window it is left out, so an agent
  nobody prompts costs no session. A `SessionReport`'s non-blank `sessionId` for the key lands on
  the row (never cleared); an `AgentActivity` of its command re-stamps `last_demand_at` (throttled,
  only inside the window). The desk's demand and the spec roll's busy rollup count every session of
  the container already, the agent's included. `deskhost/NamedAgentDemand` wants the desk while an
  agent is inside its window. No lease or slot of its own: the desk's one DESK lease.
- **A kept agent** (`NamedAgents.Agent.kept`, qits-2499; `ui-builder` is one) is long-running like
  the desk: once its row has a `last_demand_at` (it was started or prompted once), its session is
  asked for whenever the container runs, outside the idle window too
  (`RefinementSessions.sessionWanted`), so it is never stopped for being idle. Its window still
  bounds `NamedAgentDemand`: a kept agent never holds an `ON_DEMAND` container up on its own.

`api/ProjectAgentsController`, `ProjectFrontDeskController`'s roles (`qits:admin`,
`qits:admin-agent`, `qits:desk-admin` bound to its project; `qits:agent` and `qits:desk` 403,
reads included — `AgentReadAccessTest` names all three):

| route | behaviour |
| --- | --- |
| `GET …/projects/{projectId}/agents` (`listAgents`) | `{agents: [{name, surface, state, sessionId, commandId}]}`, the desk first, every name listed; `state` STOPPED / STARTING / IDLE / BUSY / FAILED (WAITING reads BUSY); `commandId` is the terminal proxy's `/projects/container/{projectId}/terminal/commands/{commandId}` |
| `POST …/agents/{name}/prompt` `{text}` (`promptAgent`) | `desk`: the front desk's prompt (brief pointer included) after `FrontDesks.ensure`, so a stopped desk starts. Any other: row and token if absent, both demands stamped, desk ensured, sessions pushed, then `POST <base>named-agents/{name}/prompt` passed through — or, with no capable daemon connected (or the daemon's 404 "not in the frame"), held in `pending_prompt` and **202** `{commandId:null, state:"STARTING", delivered:false, queued:true, position:null}`; a second prompt while one waits is 409; never the brief pointer |
| `POST …/agents/{name}/start` (`startAgent`, qits-2499) | `desk`: `FrontDesks.ensure`. Any other: row and token if absent, both demands stamped, desk ensured, sessions pushed — the prompt's path without a prompt. A running agent is left as it is. Answers the agent as the listing does (`{name, surface, state, sessionId, commandId}`), STARTING while it comes up |
| `GET …/agents/{name}/last-answer` (`getAgentLastAnswer`) | `desk`: the front desk's last answer; any other: `GET <base>named-agents/{name}/last-answer` passed through; no daemon 503, too old 409 |

Unknown name 404, unknown project 404, blank text 400 before anything moves. A held prompt is
delivered by `NamedAgentHost.deliverPending` after the `hello`'s credentials and sessions, on every
`SessionReport` naming an agent, and every `desk.sessions-resend-interval`; it is cleared only once
the daemon took it (or called it malformed). Desk triggers still prompt only the desk. Contracts:
provider state `a project whose named agent is running` (params `projectId`, `name`); consumer
rows `listNamedAgents`, `promptNamedAgent`, `getNamedAgentLastAnswer` under the daemon's `a daemon
whose named agent is running`, which the daemon golden masters record from 2026.1113.34426 on.
`ProjectAgentsTest`, `NamedAgentsComposeTest`, `NamedAgentGuideVariantTest`.

**Event** `NamedAgentStateChanged` (qits-2157: `projectId, agentName, state
STOPPED|STARTING|IDLE|BUSY|FAILED, commandId, sessionId, changedAt` — the listing's words) through
`control/NamedAgentStateAnnouncer` → `bus/NamedAgentStateEventAnnouncer` (`@DefaultBean`); the
suite records through `RecordingNamedAgentStateEventAnnouncer`. `NamedAgentHost.observe` re-evaluates
every agent **but the desk** (whose state costs a daemon call per read) from the rows, the rollup and
at most one daemon `GET named-agents` (only with a row and a capable daemon), and
`deskhost/NamedAgentStates` announces only when an agent's (state, commandId) differs from the last
one announced for it — in memory, so the first observation after boot announces; an agent never
prompted and never announced stays silent. Triggers, each off the socket thread through the
coalesced `observeLater` (one pass per project at a time, frames during a pass cost one more): an
`AgentActivity` whose session or command a named agent is known to run (from reports and earlier
passes), a `COMMANDS` nudge for a project with a named agent row, the `hello` and the socket's
close, a `SessionReport` naming an agent, a held prompt delivered, the rows removed with the
project — and, synchronously after its commit, a prompt held (`STARTING`). Matchable by
`qits wait` since qits-2235 (qits-workspaces' `event-fields.json`). `NamedAgentStatesTest`.

### Pitches (qits-2155)

**A pitch is a named agent's mock snapshot of one UI-builder screenshot, kept per agent with every
version of its HTML.** `pitch` and `pitch_version` (V77, both `CausedRow`): a pitch names its
`repository_id` (of its project), the freeze's `route` and `screenshot` (`manifest.json`'s `file`
key), `kind` (DATA/NO_DATA/PENDING/ERROR), `viewport` (PHONE/TABLET/DESKTOP), `color_scheme`
(LIGHT/DARK/null) and `manifest_version` (the `@routes` bundle version, opaque); versions are
append-only, `n+1` under a lock on the pitch row. Nothing is deleted: an archive stamps
`archived_at`, and rows go only with their project or repository (cascade). `RefinementDesign`
stays as it is: it belongs to a refinement and is rewritten in place.

- **Who is calling** is `control/NamedAgentCaller`: the caller's token subject
  (`AgentControlSocketAccess.subjectOf`) and its `project` claim → the `named_agent` row with that
  `project_id` and `token_subject`, or the desk's `front_desk.token_subject` → `desk`; cached by
  subject (hits only).
- **Doors** (`api/PitchController`, `/pitches`, JSON only — no door answers `text/html`, and the
  HTML is not sanitised: its reader frames it sandboxed and script-free): reads (`listPitches`
  `?project=<id|slug>&agent=&repository=<id|name>&route=&screenshot=&archived=false`, newest
  `updated_at` first; `getPitch`, with `versions[]` and no HTML; `getPitchVersion` `/{id}/versions/{n|latest}`,
  the one answer with `html`) admit `qits:admin`, `qits:admin-agent`, `qits:desk-admin`,
  `qits:desk`, `qits:agent` and `qits:system`, each bound by `EntitiesAgentAccess.requireProject`.
  `createPitch` (201): only a named agent of the body's project, which owns the pitch — anyone else
  403 `Only a named agent pitches`, admins included. `addPitchVersion` (201, no HTML): only the
  pitch's agent (403 `Only the pitch's agent may change it`), 409 on an archived pitch.
  `archivePitch`: the pitch's agent, `qits:admin`/`qits:admin-agent` or `qits:desk-admin`;
  idempotent. Empty `html` 400, larger than `qits.projects.pitch-max-bytes` (4 MiB) 413, a bad
  enum 400.
- **Event** `PitchChanged` (`projectId, pitchId, agentName, repositoryId, route, screenshot, change
  CREATED|VERSION_ADDED|ARCHIVED, version, changedAt`) after the commit, through
  `control/PitchAnnouncer` → `bus/PitchEventAnnouncer` (`@DefaultBean`); the suite records through
  `RecordingPitchEventAnnouncer`. Not yet matchable by `qits wait`.
- **Contracts**: provider state `a project with a pitch` (params `projectId`, `repositoryId`,
  `pitchId`, `archivedPitchId`, `authorization` — the ui-builder's bearer) records all six doors for
  `qits pitches`. `PitchControllerTest`.

### The development guide (qits-1679)

`api/DevelopmentGuideController`, `GET /projects/api/guide[?for=<variant>]`
(`getDevelopmentGuide`) and `GET /projects/api/guide/variants`: the guide `qits help guide` prints,
composed by `control/DevelopmentGuideService.render` from the agent-surface store. The answer
carries `variant`, `detected`, `markdown` and (qits-1734) **`hash`**: the first 16 lowercase hex
characters of the SHA-256 of `markdown`'s UTF-8 bytes (`DevelopmentGuideService.hash`), computed
over exactly the text returned. `renderHash(variant)` is the same value without the HTTP hop; the
desk trigger message and the front-desk prompt state the `desk` variant's, every dispatched phase
turn the `agent` variant's, so a session compares the hash it is handed with the one it last read
(or runs `qits help guide --hash-only`) and re-reads only on a change.

Variants (`DevelopmentGuideDefaults.VARIANTS`): `workstation`, `agent`, `desk`, `refinement` and
(qits-2599) `project-agent`, the long-running project agent. Detection order: `qits:desk` → desk, an
`entity` claim → refinement, `context_kind` `project-agent` → project-agent, `qits:agent` or
`qits:admin-agent` → agent, else workstation. Every variant but `workstation` ends with the flow;
only a variant in `HOLDER_SURFACE` gets a "## Your brief" part, and `project-agent` has none (its
system prompt is its own). A new variant's row enters through `KEYS`/`SHIPPED`, so the boot seed
writes it on a running database that lacks it; it has no `PREVIOUS` history until its text changes
(`project-agent` got its first, `QITS_3428_PREVIOUS_PROJECT_AGENT_GUIDE`, with qits-3428).

Contracts: the provider state `a project whose front desk is running` stands up
`agenthost/FakeProjectDaemon` (a test-scope daemon that dials the control socket and serves the
dial-backs, as `AgentTunnelProxyTest` does inline) behind the real tunnel, and `cleanUp` closes it;
both doors are recorded there. As a consumer, `ProjectsDaemonContract` names both daemon routes
under its state `a daemon whose front desk is running`, pending until qits-projects-daemon records
it, and `ConsumerCallCoverageTest` reads all three daemon rows as stand-ins for
`DaemonApiClient#get`/`#post`.

### Desk triggers (qits-1604)

**The delivery desk is prompted by what happens, not only by a person.** `service/…/desktriggers/`
is the whole of it:

    qits-events --EntityTransitioned / ApprovalRequirementChanged / DeskWaitClosed / EntityCommented--> DeskTriggerListener
       (durable, consumerId projects-desk-triggers, replayFromEpoch false)
       each DeskTriggerSource naming the signature: qualify(frame) -> DeskTrigger*
       drop: project delivery_enabled false, or cause = one of the desk's subjects
         (neither for a source whose requestedByDesk() is true: qits-1618's wait)
       DeskTriggerWindows.admit: join the project's OPEN window, or open one closing a window later
         (requestedByDesk: also bring closes_at forward to now, so the next sweep delivers it)
    DeskTriggerSweep (every sweep-interval, NORMAL mode only)
       OPEN past closes_at -> render DeskTriggerMessage, store message + closed_at, OWED
       SENT / QUEUED / UNDELIVERED (issue open) -> FrontDeskPrompter.turn (POST <base>front-desk/turn)
          -> DELIVERED (confirmed_at) | SENT | lone Enter (POST <base>front-desk/submit) | UNDELIVERED + issue
       oldest OWED per project, none while one is SENT/QUEUED/UNDELIVERED-with-open-issue
          -> FrontDeskPrompter.prompt (POST <base>front-desk/prompt)
          -> SENT | QUEUED | still OWED (attempts, last_status, last_detail) | FAILED

- **Storage** (V57): `desk_trigger_window` (one OPEN row per project, a partial unique index;
  `closes_at` set by the trigger that opened it and never extended, so a busy project is prompted
  on a clock; only a trigger the desk asked for brings it forward, qits-1618) and `desk_trigger_event` (one line, unique on `(window_id, source, item_ref, label)`, so a
  redelivered frame or the same item twice is one line). Both `@Uncaused`. Admit reads the OPEN row
  `for update` and inserts with `on conflict … do nothing` on both tables — a lost race re-reads the
  winner's window and never raises a unique violation into the caller's transaction.
- **The listener lives here and not in `bus/`**, deliberately: it is the feature's own seam, and it
  knows no source by name. Like every durable consumer here it does its `projects` work in a
  `QuarkusTransaction.requiringNew()` of its own — the claim transaction already holds the
  `eventstream` connection (`ARJUNA016045`, see "A durable listener's database work" above). A source that cannot read a
  payload is a WARN and contributes nothing; a database failure throws and the frame stays owed.
- **What is dropped**: a project with `delivery_enabled` false (only admission is gated — an
  already open window is still closed and delivered), and a trigger whose `cause` equals a non-null
  `front_desk.delivery_token_subject`, `session_token_subject` or `token_subject` of its project —
  the desk is not told what it did. A delivery token re-minted since leaves its old subject
  unmatched; accepted, toggling is rare. **Neither drop applies to a source whose
  `requestedByDesk()` is true** (qits-1618): the desk asked to be woken, so it is woken with delivery
  off too — the prompt goes to the project's one kept front desk session either way, delivery only
  decides that session's rights.
- **The message** (`DeskTriggerMessage`): one preamble line — `You are the delivery desk of
  project <slug>.`, then `DeskBrief.pointer(hash)`, then `Then act on what happened below.` — the
  window id and its bounds, then each source's section in `order()`, a blank line between, and
  last (qits-1778), for a delivery-enabled project under the delivery preamble only, the Slots
  section `DeskTriggerSweep` reads just before the close (`VerifiedSlotHolders`): `Slots: running
  <N> of <M>[, <K> waiting for a workspace][, <V> VERIFIED waiting to ship]` (qits-2573: N the
  running items, K the waiting ones, M = N + F with F the WORKSPACE leases the targets can grant now
  through `api/DeskSlots`, so N never exceeds M; with F unknown `Slots: running <N> (the targets'
  workspace capacity could not be read)`), then one line per VERIFIED running item,
  oldest first, `- <qid> (VERIFIED 1h 5m; <request qid> <STATE>, … | no open release request)`
  (open = PENDING, READY, RELEASED, REJECTED, CONFLICTED; a source on the item's wrapper branch or
  `<branch>-*`, the wrapper's request last). An unsatisfied or throwing agent port is a WARN and no
  section, never a failed close. `DeskBrief` is qits-projects-daemon's `projects-daemon-protocol` class and the **only**
  owner of the pointer sentence (qits-1734): it sends the desk to `qits help guide` and states the
  **desk variant's guide-hash at the close** (`DevelopmentGuideService.renderHash("desk")`, supplied
  by `DeskTriggerSweep`), so the desk re-reads its guide only when that hash differs from the one it
  last read. No brief file is written into the container any more. The message is rendered at
  the close and again before every delivery attempt (qits-2501), from the lines still live and
  with a fresh Slots reading and hash, and stored as `message` before it is sent. The opening words `You are the
  delivery desk` are what the desk's brief keys on. A window whose every line came from a
  `requestedByDesk()` source opens instead with `A wait you declared has closed.`, the same
  `DeskBrief.pointer(hash)` and the same bounds: the desk asked, and is not called the delivery desk.
  `BriefSourceScanTest` keeps the pointer sentence from being spelled out anywhere in this
  repository — compose it from `DeskBrief`.
- **Delivery** reuses the person's prompt door's reading (`FrontDeskPrompter`), outside any
  transaction, one window per project per pass so owed windows arrive in order: 200 `delivered` →
  DELIVERED, 200 `queued` → QUEUED (with `queue_position`), both stamping `accepted_at` and
  `command_id`; 409 (no kept command, or a daemon too old), 429, 503 and no tunnel stay OWED with
  `attempts`, `last_status` and `last_detail`; 400 is FAILED (our bug, never retried); a window
  still OWED `give-up` after its close is FAILED before it is tried again.
- **Typed is not taken** (qits-2839, V82). On 2026-11-29 eight windows read DELIVERED while their
  text sat unsubmitted in the desk's input line for hours: the daemon's `delivered` only means the
  keystrokes were written. So `delivered` makes a window **SENT** (`sent_at`), and the sweep's
  confirm step — every pass, and once right after an accepted attempt — asks the daemon `POST
  front-desk/turn {marker: "desk trigger <window id>", commandId}` whether the desk's transcript
  shows a real user turn carrying it. `takenAt` → **DELIVERED** with `confirmed_at`; QUEUED and no
  longer `queued` → SENT from now; SENT past `confirm-within` (PT60S) → one `POST front-desk/submit`
  (a lone Enter, `nudged_at`); another bound after it → **UNDELIVERED**, and `DeskTriggerIssues`
  files an ISSUE in the project through `WorkEntityDoors` with an in-process `qits:system`
  identity (qits-2803's rules: description ≤ 280, a one-line reason on RESOLVED), stored in
  `issue`. The issue resolves (`issue_resolved_at`) when the marker turns up after all (the window
  becomes DELIVERED late), when a later user turn lands (`lastPromptAt` > `sent_at`), when the desk
  runs another command than the one it was typed into, or when somebody closed it. **While a project
  has a window SENT or QUEUED, no other window of it is delivered**: it would be typed onto the
  unsubmitted text. An UNDELIVERED window does not hold the next one back. An idle desk takes no
  turn unless something is typed, so waiting for "a later turn" deadlocks it (seen live on
  2026-11-30). The daemon types the next window only when the desk is IDLE with nothing queued and no
  draft, else it queues it, and that turn landing resolves the issue. A QUEUED window is SENT once
  it leaves the daemon's queue after being seen there (`queue_seen_at`, V84). One never seen there
  and no longer held is OWED again and typed afresh: the daemon lost it, as a roll onto a fresh inbox
  does. A daemon too old for the route (404 with
  no `reason`) makes the window DELIVERED as before, `confirmed_at` null and `last_detail` saying so;
  an unreachable one changes nothing until the next pass.
  **One Enter and one issue per project**: within a pass only the first window of a project due its
  Enter presses it, the rest are recorded as covered by it; a window that goes UNDELIVERED while
  another of its project holds an open issue shares that issue. Seen live on 2026-11-30: seventeen
  windows left QUEUED by the jam went SENT at once and drew seventeen Enters and seventeen issues.
- **A line that no longer holds is dropped, never deleted** (qits-2501, V80). Each sweep pass
  re-checks the live lines of every OPEN window, and of an OWED window before each attempt:
  `DeskTriggerSource.holds(line, now)` (default true; batch `resolved(projectId, lines, now)` for a
  source whose answer is one lookup), called outside any transaction, a failed or throwing lookup
  holding (fail open). approval-needed holds while the request is PENDING at the cause's fold with
  the label's requirement unsettled in `release_request_approval_notice`; request-failed while it
  is in the label's state at the cause's fold (by attempt: not keyed to an older attempt);
  request-stalled while its `stallKey` is still the scan's; agent-idle while the agent is ACTIVE,
  not BUSY, at the key's `lastActivityAt` (a stuck line: at the key's phase and `phaseSince`); wait-broken while the cause's agent is active;
  capacity-opened while F > 0 and K = 0 (`VerifiedSlotHolders`; F unknown holds); verified-unshipped while
  the scan would still raise it. A raise of a stuck state (qits-3096, below) holds under the same
  rule as the line it repeats: each source's check accepts the key of any raise ordinal from 0 to
  the current one. Within a window approval-needed, request-failed and
  request-stalled keep only the newest line per `item_id` (`supersedesOlderLinesOfItsItem`), and a
  live approval-needed line supersedes the request's request-failed lines (`supersededBy`). A
  dropped line gets `dropped_at` and `dropped_reason` (`resolved`/`superseded`) under the window's
  row lock and stays in the read door; its row keeps V65 refusing the event again. A window with
  no live line at its close or before an attempt goes `REDUNDANT` (closed, no prompt), and the next
  trigger opens a new OPEN window.

**The source contract** is `DeskTriggerSource`: `id()` (stored in `desk_trigger_event.source` —
storage, never rename it), `order()` (section order), `signatures()` (bus event simple names),
`qualify(EventFrame)` (0..n `DeskTrigger(projectId, itemRef, itemId, cause, label, eventId,
occurredAt[, commentId, principal])`; the listener drops a trigger whose `principal` is a desk
subject, and the short constructor sets `principal` to `cause`), run inside the listener's `projects` transaction so it may read rows),
`render(projectSlug, events)` (its own section: a heading line, one line per event) and the default
`requestedByDesk()` (false: news; true: an answer to the desk's own request, see above), and the
default `scan(now)` (qits-1689: triggers found by reading rows on each sweep pass, admitted under the
listener's drops; the source makes them idempotent itself). Eleven ship:

**A stuck state reaches the desk again until it moves** (qits-3096). The desk has no timer, so a
source whose condition still holds raises it again on one cadence, `desktriggers/DeskTriggerRaises`:
raise ordinal `n = floor((now - firstDue) / every)`, `every` the setting
`qits.projects.desk-triggers.reraise.every` (PT2H), `firstDue` when the source's first line was
due. Raise 0 keeps the source's own event id (lines admitted before stay valid), raise `n > 0` is
`nameUUID(<base> | raise | n)`; each raise is a distinct event id, so V65's index needs no
migration, and the count guard on the current ordinal's key keeps each raise to one line. Every
repeat re-checks its condition as `holds`/`resolved` do, names how long it has been stuck, and stops
at the source's max age. request-stalled, approval-needed, request-failed and agent-idle raise again;
an unanswered issue does not (the desk cannot answer it; `IssueAnsweredSource` wakes it when a
person does), and neither does a failure an ACTIVE told agent owns.


| source | id, order | qualifies | line |
| --- | --- | --- | --- |
| `WorkVerifiedSource` | `work-verified`, 10 | `EntityTransitioned` entry moved to VERIFIED (`statusBefore` not VERIFIED), EPIC or TICKET | `- <slug>-<n> (<title>)`, cause `changedBy` |
| `WaitClosedSource` (qits-1618) | `wait`, 0 | qits-workspaces' `DeskWaitClosed` (a desk's `qits wait` matched or timed out); `requestedByDesk()`; a wait id any window already holds qualifies nothing, so a wait wakes the desk once | section `Waits you declared:`, then each `turn` verbatim (stored as `label`, a blank line between), `item_ref`/`item_id` the wait id, cause `wait "<label>" <state>` |
| `IssueAnsweredSource` (qits-1819) | `issue-answered`, 25 | `EntityTransitioned` entry, an `ISSUE` moved to RESOLVED, or `EntityCommented` on an `ISSUE` that no agent wrote; the desk's own is dropped as usual | `- <slug>-<n> (<title>; resolved by <who>)` or `(<title>; comment from <who>)`, section `Issues a person answered …` |
| `ApprovalNeededSource` | `approval-needed`, 20 | `ApprovalRequirementChanged` `OPEN` whose `admits` names `desk` (already the project's `approves`). **Scan** (qits-3096): a notice of `release_request_approval_notice` OPEN, admitting `desk`, at the fold the request is PENDING at and unsettled there, raised again one hour after `announced_at` (`FIRST_REPEAT`) and then every `reraise.every`, from the later of the notice and `delivery_enabled_at`, never past `…stall.max-age`; event id `waitKey(request, requirement, fold)` by raise ordinal | `- <qualifiedId> (<summary>; waits on <requirement>: <reason>), fold <sha8>`; a repeat `(<summary>; waits on <requirement> for 3h 0m: <reason>)` |
| `DeskMentionedSource` | `desk-mentioned`, 30 | `EntityCommented` whose `mentions` names `desk` (qits-1660) | `- <slug>-<n> (<title>; from <author>)`, cause `comment <id8>`, `comment_id` the full id (V63), principal `changedBy`. One row per comment, so the Desk page links each one; the message shows equal lines once |
| `RequestFailedSource` (qits-1689) | `request-failed`, 40 | `ReleaseRequestStateChanged` to REJECTED, CONFLICTED or FAILED, only when no active agent was told: no qits-1722 branch notice (`branch_delivery_notice`, step `FAILED`) for the fold, or all of its notices settled with none told to a still-ACTIVE agent. **CONFLICTED, and REJECTED with `rejectingGate` `fold` (a missing source), are read by fold attempt, not by sha** (qits-1725): the request's current attempt is the `fold_attempt` of its newest `branch_delivery` row at that step, its notices those whose key starts `attemptPrefix(step, request, attempt)` — so a build's notice at the same `mergedSha` never silences a later conflict — and the why is `no agent owns <branch>` (the heads or the missing branch whose notice settled `NO_AGENT`, comma-joined; the missing branch, else `it`, with no notice at all). Owed notices are decided by `scan` once settled (an attempt only while the request still stands at it). Event id: the bus event's, or `foldKey(request, sha)` — `foldKey(request, attempt)` for an attempt — when decided from notices. **Repeats** (qits-3096): `scan` raises a line already admitted again every `reraise.every` from its `admitted_at` while the request stays in that failed state on the same fold (the newest first line that still holds, admitted since `armed_at` and, by attempt, since the current attempt), never past `NOTICE_HORIZON` (2d); event id `nameUUID(foldKey | anchor's id)` by raise ordinal, no principal | `- <qualifiedId> (<state>: <detail>; <why no agent>)`, cause the decline's actor (its principal, so the desk's own decline drops) else `fold <sha8>`; a repeat appends `; still <STATE> for 4h 0m` |
| `RequestStalledSource` (qits-1689) | `request-stalled`, 50 | no signature; `scan` finds RELEASED not FINALIZED past `…stall.released` (from the tag) and PENDING past `…stall.pending` (from `armed_at`, not waiting on an open approval requirement or queued), younger than `…stall.max-age`. Event id `stallKey(request, state, sha, arm)` by raise ordinal from the threshold (qits-3096): raised again every `reraise.every` while it lasts | `- <qualifiedId> (RELEASED <version> for 2h 5m, not FINALIZED; DEPLOYMENT gate PENDING)` or `(PENDING on fold <sha8> for 3h 1m; <detail>)`, no principal |
| `AgentIdleSource` (qits-1756) | `agent-idle`, 55 | no signature; `scan` reads the ACTIVE agents (`WorkspaceAgentLookup.active()`, now also `activity`, `lastActivityAt` and `waits[]`) and raises each whose `activity` is not `BUSY` (null counts) and whose `lastActivityAt` is at least `THRESHOLD` (2h, a constant, not a setting) old, measured from the later of `lastActivityAt` and `delivery_enabled_at`, younger than `MAX_AGE` (7d). The item is this service's `WorkEntity` by `workId` (unknown: skipped); `item_id` is the agent id. Event id `idleKey(agent, lastActivityAt)` by raise ordinal (qits-3096), skipped when a row holds it: raised again every `reraise.every` while the stretch lasts, and a new turn (a new `lastActivityAt`) is a new stretch. **Stuck coming up** (qits-3096): an agent whose `phase` (qits-workspaces' `AgentDto`, read with `phaseSince` into `ActiveAgent`) is QUEUED, PROVISIONING or STARTING for `STUCK_THRESHOLD` (1h, a constant) from the later of `phaseSince` and `delivery_enabled_at`, under the same id and `MAX_AGE`; event id `stuckKey(agent, phase, phaseSince, n)`; resolved once the phase or `phaseSince` changes; such an agent is never idle. No migration: V65's one-per-agent index is `capacity-opened`'s only | `- <qualifiedId> (<title>; <STATUS>; idle 2h 19m since 2026-10-30T07:03Z; waits on: <label> (<subjectState or state>, expires <instant or never>)[; …] or no open wait[; blocked: <reason>])`, section `Agents idle for 2h or more:`; stuck `- <qualifiedId> (PROVISIONING for 54h 2m since <instant>; <title>; <STATUS>)`, section `Agents stuck coming up:`; cause `agent <id8>`, no principal |
| `TargetOomKilledSource` (qits-1818) | `target-oom-killed`, 45 | qits-system's `TargetOomKilled` (a target's node OOM counter rose: `nodeOomKills`, else `kernelOomKills`, by `delta`), one trigger per project in its `projectIds` (the projects leasing the target then); `delta` below 1 or no project qualifies nothing. `item_id` the target id. Event id `oomKey(event, project)`: V65's `(source, event_id, item_ref)` spans projects, so each project's line has its own key and a replay adds nothing | `- target <name>: the out-of-memory killer killed 3 processes (node counter 292 → 295)` (`kernel counter` when the node reports none; no bracket with neither), section `Out-of-memory kills on targets running your work:`, cause `oom <target id8>`, no principal |
| `ErrorIssueOpenedSource` (qits-3555) | `error-opened`, 46 | qits-observability's `ErrorIssueOpened` (a flush stored a fingerprint it had never seen: that service detects and dedupes, so a repeat publishes nothing). One trigger for the platform project's desk (slug `qits`: the event names no project); a blank fingerprint qualifies nothing. `ErrorIssueRegressed` is not read, so a dismissed error stays quiet. `item_id` the fingerprint; event id the bus event's, so V65's `(source, event_id, item_ref)` makes a replay add nothing | `- error <fingerprint>: <service> <version>: <exception type>: <message>; at <location>; first seen <instant>`, under a heading that names `qits observe issues show`, `qits observe --filter` and `qits observe issues dismiss`; cause `error <fingerprint8>`, no principal |
| `TargetConnectivitySource` (qits-3249) | `target-connectivity`, 58 | no signature (`TargetConnectionChanged` names neither slots nor login, and flaps on every runner upgrade); `scan` reads `GET /system/api/targets` (`SystemLeases.targets()`, now also `connected`, `connectedSince`, `lastSeenAt`, `login.claude`, `used.workspace`, `maximums.workspace`, `slotsTotal`) once per pass and keeps each target's confirmed connection in memory: a state that differs on two consecutive passes is a flip, the first pass after a restart only seeds. One line per flip and delivery-enabled project; `item_id` the target id; event id `key(project, target, connected, since)`. Supersedes older lines of its target in a window; a line resolves once the confirmed state differs (none confirmed: holds). No migration | `- workstation online since 20:24Z: ws 0/1, claude PRESENT` / `- workstation offline since 20:24Z: ws 1/1, claude PRESENT` (offline since `lastSeenAt`; `ws` held over `maximums.workspace`, else `slotsTotal`; login `UNKNOWN` when unset; dated when over a day old), section `Targets that came online or went offline:`, cause `target <id8>`, no principal |
| `CapacityOpenedSource` (qits-1689, qits-2573) | `capacity-opened`, 60 | **Event**: qits-workspaces' `AgentObsolete` or `AgentRemoved` whose work item's project's slots are then open — F > 0 and K = 0 (`api/DeskSlots`, the dispatch check's reading); F unknown qualifies nothing. `item_id` is the agent id: one line per agent. **Scan** (qits-2573): one capacity read per pass, estate-wide; per delivery-enabled project one line only when F > 0 and K = 0 on this pass and the previous one (in memory), no line of this source of that project admitted within `qits.projects.desk-triggers.window`, and `slotKey(project, sorted running agent ids, sorted granting targets as name@connectedSince)` — its `item_id` and event id, kept to one by V65's `(source, item_id)` index — not stored yet: once per running set and granting connection (qits-3249: a target back online able to grant announces again; `connectedSince` from `TargetConnectivitySource.onlineSince`). | event `- <slug>-<n> (its agent is done; running 1 of 2)`, cause `agent <id8>`, the drop's or discard's principal; scan `- <slug> (running 2 of 3; the targets can grant 1 more workspace lease: ws-proof 1)`, cause `slots`, no principal |
| `WaitBrokenSource` (qits-1961) | `wait-broken`, 56 | qits-workspaces' `AgentWaitClosed` naming `BROKEN` (an agent's `qits wait`, not the desk's own — `MATCHED`, `TIMED_OUT` and `CANCELLED` are ignored); no project, wait id or agent id qualifies nothing. `item_ref` is the agent's work item, qualified, read by `workId` against this service's own `WorkEntity` and its project's slug (`AgentIdleSource`'s reading) when that resolves, else `agent <id8>`; `item_id` the wait id. Event id the bus event's: `item_ref` is stable per event, so V65's `(source, event_id, item_ref)` already makes a replay add nothing | `- <item_ref>: broken wait "<label>": <reason>`, section `Agents' waits that broke:`, cause `agent <id8>`, no principal |
| `ShipMissingSource` (qits-1778) | `verified-unshipped`, 55 | no signature; `scan` reads each delivery-enabled project's running items (`VerifiedSlotHolders`, over `api/RunningItems`) and raises each VERIFIED one, VERIFIED for at least `THRESHOLD` (30m, a constant) from the later of its move into VERIFIED (the newest audit run whose snapshot says VERIFIED, else `updated_at`) and `delivery_enabled_at`, younger than `MAX_AGE` (7d), that no open request (as in the Slots section) carries. Event id `shipKey(item, VERIFIED-since)`, skipped when a row holds it: once per move into VERIFIED | `- <qid> (VERIFIED 43m; no open release request carries ticket/<qid>)`, section `VERIFIED work with no open release request:`, cause `verified <instant to the minute>`, no principal |

`EntityCommented` (qits-1660) is published by `bus/EntityCommentAnnouncer` from the comment door
(`WorkEntityDoors.addComment`) after the write: the item, its root work item (`rootEntityId`,
`auditRootOf` — the epic of a feature or task, the item itself otherwise), its author and the
author's display name (`authorName`, `entities/api/CallerDisplayName`: the token's `name`, else
`preferred_username`, else the principal — and where that fallback is a person's bare account id,
their qits-idp username, `UserNames.displayName`, qits-2952; `EntityAssigned.changedByName` takes
the same rule), `changedBy` and the body's `@names` (`mentions`, lower
case), never the body. In-service thread writers announce nothing.

`EntityAssigned` (qits-2518) is published by `bus/EntityAssignAnnouncer` over the `entities` port
`control/AssigneeAnnouncer`, told by `control/AssigneeWrites` — the one writer of
`WorkEntity.assignee` (`claim` for a person's create, PATCH and PUT-shaped transition; `dispatch`
for `EntityDispatchService.setAssignee`). Each write owes the change to the transaction's
registry (`ReleaseRequestStates`' shape) and one after-commit synchronisation announces each row
whose assignee ends different from the value before the first write — once per row and
transaction, nothing for a restatement or a rollback. The payload: the item, its qualified id,
title and status after the change, `assignee`/`previousAssignee` (null for none), `claimed`,
`changedBy` and `changedByName` (`CallerDisplayName` of the request on that thread when it is by
`changedBy`, else `changedBy`). A workspace agent's bearer is named `<qualified id>'s agent`, its
work item's, exactly as a comment's author: `entities/api/CallerAgents` resolves it for both, and
`AssigneeWrites` asks it through the `AssignerNames` port inside the write and carries the name, since
the after-commit has no request or database to read. A new assignee writer goes through `AssigneeWrites` or it is
silent. The suite records through `RecordingEntityAssignAnnouncer`.

`EntityBlockChanged` (qits-2674) is published by `bus/EntityBlockAnnouncer` over the `entities`
port `control/BlockAnnouncer`, told by `control/BlockWrites` — `AssigneeWrites`' shape, owed to the
commit and announced once per row whose **explicit** `blocked` flag ends the transaction different.
Two writes tell it: `WorkEntityService.setBlocked` (the block door, `EntityBlocks.apply`; the reason
is the stated blocker, or the unblock's stated reason) and a transition's `clearBlocks` on either
status door (`reason` `cleared by transition to <STATUS>`). The derived agent-waiting block is never
published. It also carries who waits on the item (qits-3085): `createdBy`, the row's creator, and
`neededBy`, the distinct roots (`auditRootOf`) of every item whose `work_need` names it, both read
by `BlockWrites` at the first write inside the transaction, so qits-agents-service can tell the
agent that filed it or holds work that needs it. The suite records through
`RecordingEntityBlockAnnouncer`.

**Adding a source is one `@ApplicationScoped` bean implementing the interface, plus its tests.**
The listener (`@Any Instance<DeskTriggerSource>`) subscribes to the union of the sources'
signatures and the sweep renders each line through the source that admitted it, so neither
changes. Two things outside the bean do: a signature no source read before moves the consumer pact
(`EventstreamPactTest` constructs the listener over the shipped sources; rewrite it with
`-Dgolden.update=true`), and a signature nothing registers needs `EventWireReflection`. A source
with no actor sets `cause` to something no subject can equal (`fold <sha8>`).
`DeskTriggerSourceExtensionTest` shows a third source admitted through an unchanged listener —
constructed with the list rather than registered as a bean, so it cannot leak into other suites.

**Config** (`application.properties`): `qits.projects.desk-triggers.window` (PT15M),
`…sweep-interval` (30s, `off` in `%test`; the suite calls `sweep()`), `…give-up` (PT4H), and the
stall thresholds `…stall.released` (PT1H), `…stall.pending` (PT2H) and `…stall.max-age` (P7D), and
`…reraise.every` (PT2H, qits-3096).
`AgentIdleSource`'s 2h and 7d are constants, deliberately not settings (qits-1756). The
prompt hop's bound is the door's `qits.projects.front-desk.relay-timeout-ms`.

**The read door** (qits-1612) is `GET /projects/api/projects/{projectId}/desk-triggers`
(`api/ProjectDeskTriggersController`, `listDeskTriggerMessages`) over `desktriggers/
DeskTriggerHistory`, which writes nothing: `{messages: [DeskTriggerMessage]}`, every state, newest
`opened_at` first (the id breaks a tie), each window with its stored `message`, its delivery
bookkeeping (`attempts`, `lastStatus`, `lastDetail`, `acceptedAt`, `commandId`, `queuePosition`)
and its lines (`DeskTriggerEvent`, by `admitted_at` then `item_ref`). Every member is present, a
missing value `null`. `limit` is 20 when omitted and 1..100, else 400; an unknown project is a 404.
The roles are `ProjectReleaseRequestsController`'s, `qits:agent` included, because that is what the
desk's own token holds and the desk's transcript is not readable on it — and every caller but
`qits:admin`, `qits:admin-agent` and `qits:system` reads only its own project's (403 after the 404,
`AgentAccess.requireCallerProject`, qits-3454): `acceptedAt` and
`commandId` are the evidence a message arrived. The three schemas are named, so no anonymous one in
`docs/openapi.yml` is renumbered. The provider state `a project whose desk received a trigger
message` writes one DELIVERED window with a `work-verified` and an `approval-needed` line straight
to the tables, with fixed ids and instants and its message rendered by the shipped sources, and
records `listDeskTriggerMessages` — what qits-platform-access-cli's `qits projects desk triggers`
and the landing app's desk page consume.

### The sessions' credentials ride the control socket (qits-1482)

The desk's daemon runs every session on a credential qits hands it, never on its own
`QITS_TOKEN`. `deskhost/DeskSessionCredentials` composes the list and sends it as one
`SessionCredentials` frame (server → daemon, `type: sessionCredentials`) over the project's control
socket: `{credentials: [{key, token, subject}]}`, **always the full list** — a frame replaces
everything the daemon held, so a key left out has no credential any more. Three kinds of key:

| key | token | who runs on it |
| --- | --- | --- |
| `front-desk` (`SessionCredentials.FRONT_DESK_KEY`) | the desk-delivery token (`qits:agent` + `qits:desk`) while `project.deliveryEnabled` and the row holds one; else the desk-session token | the ONE front desk session, which runs the delivery loop as turns (owner ruling 2026-10-22) |
| `desk-agents` (`SessionCredentials.DESK_AGENTS_KEY`) | the desk-session token (`qits:agent`), always | every launch a person starts from the desk panel, so a person-started session never holds `qits:desk` |
| an entity id | that refinement room's own token (`RefinementTokens.credentialOf`) | one per refinement row of the project holding a token — the key qits-770's sessions will use |
| `agent:<name>` | that named agent's own token (`named-agent`, `qits:agent`) | one per `named_agent` row holding a token (qits-2154) |

**A key with no token is omitted**, never sent blank: after its first frame the daemon **fails
closed** on a missing key (the session is not launched) rather than falling back to another
credential. `DeskSessionCredentials.compose(Project, FrontDesk, List<Refinement>)` is pure and
unit-tested (`DeskSessionCredentialsTest`). Token values are never logged — the protocol's
`Credential.toString` redacts, and the send logs keys and subjects only.

**When it is sent** (`DeskSessionCredentials.push`, never throws, reads nothing unless a capable
daemon is connected):

- right after a `hello` is accepted (`AgentDaemonRegistry`, after the `Ack`) — a capability-2
  daemon defers every launch until this frame arrives (its grace window, PT20S);
- a session or delivery token minted or revoked (`FrontDesks.mintSessionIfMissing`,
  `syncDeliveryToken` both ways, `removeDesk` — which sends an empty list — and `removed`);
- the delivery setting toggled (`FrontDeskHooks.onDeliveryChanged`, the project.yml reconcile);
- a refinement room created or discarded, or its token minted (`RefinementService` fires the CDI
  event `refinementhost/RefinementCredentialsChanged`, which this bean observes — so
  `refinementhost` names no `deskhost` type);
- once per `FrontDeskSweep` pass, the safety net under all of the above.

Re-sending an unchanged list is harmless: the daemon restarts the front desk session only when the
`front-desk` credential itself changed (the loop toggled, a rotation). Nothing is sent per
heartbeat.

**Only to capability 2 or later** (`AgentDaemonRegistry.SESSION_CREDENTIALS_CAPABILITY`, a fixed 2
rather than `DaemonProtocol.CAPABILITY_VERSION`, which moves with every bump): an older daemon
drops an unknown frame type, so it is never sent one. Received from a daemon, the frame is ignored
like `RunCommand`/`Describe` — it is the server's own. (`AgentTunnels` likewise gates on its own
fixed floor, `TUNNEL_CAPABILITY = 1`, so the bump to 2 did not strand capability-1 daemons.)

**Rollout: the env removal ships together with the daemon pin.** An old daemon (capability 1) reads
the delivery loop's rights only from `QITS_DELIVERY_TOKEN` and never receives the frame, so a desk
composed by this release but running an old daemon would **lose the loop's rights** — it would run
the loop on its own `QITS_TOKEN`, which holds no `qits:desk`. That is why the removal and the move of
`qits.projects-daemon-protocol.version` to the capability-2 daemon are one release: the spec hash
moves with both, the spec roll recreates each desk on the new image, and the new daemon reads the
frame from its first `hello`. Never ship one without the other.

## Project agent harness

One container per project — its **front desk** (see "Front desks" above for how it is placed, kept
and composed) — holding a clone of that project's wrapper repository and running
`qits-projects-daemon` over it, so an agent can read and build the project it is planning. What this
section describes is the daemon's side of it: the control socket, the tunnel, the proxy, the pin, the
central MCP server and the agent configuration. The host side is `service/…/agenthost/`; the container's process is its own repository
(`qits-projects-daemon`), and that repo's `AGENTS.md` is the source of truth for every value below.
The whole shape is qits-workspaces-service's daemon harness — registry, tunnels, proxy — adapted
rather than reinvented, so read that repo before changing anything structural here.

**Two path contracts, and both are append-only.** They are baked into every container as env at
creation, and only a container recreate re-injects them:

    control socket   ws://<host>:<port>/projects/daemon/<projectId>
    proxy prefix     /projects/container/<projectId>/

Neither is a literal in this tree. Both live in `DaemonProtocol`'s constants, which arrive here in
`eu.wohlben.qits:qits-projects-daemon-protocol` — **a released dependency, not a source copy**. It
was a vendored module (`projects-daemon-protocol/`) until 2026-09-17, on the grounds that the daemon
repo published it nowhere; it does now, and the copy is deleted.

**Its version IS the agent image pin, which is why the change was worth making.** That artifact's
`${project.version}` is the tag both of qits-projects-daemon's images are pushed under, so
`ProjectAgentImage.VERSION` is the `qits/project-agent` tag every front desk is composed with
(`FrontDeskSpecs.imageVersion()`). The pin is one line — `qits.projects-daemon-protocol.version` in the root pom, written as a
single property reference so qits-maintenance's bump train can move it — and moving it moves which
image the next agent runs. Before, the version arrived as `env.QITS_PROJECTS_AGENT_IMAGE_VERSION`,
rewritten by qits-configuration's release listener the moment an image was pushed: a new daemon
reached the next real refinement run with the pair never having been built, let alone tested,
together. Four rules follow and each one is load-bearing:

- **A protocol change is a version bump, gated here.** The record and the constants change in the
  daemon repo, `DaemonCodecTest` changes there, that repo releases, and the new version arrives here
  as a pom edit on a branch — reviewed through this repository's own release request. There is no
  second copy to keep in step and `CAPABILITY_VERSION` still bumps when the backend must branch.
- **`ProjectAgentDaemonPinIT` is what makes the pin mean something.** It downloads the pinned
  daemon's runnable uber-jar from qits-artifacts, starts it against a stand-in host, and asserts the
  daemon that dials home announces exactly `ProjectAgentImage.VERSION` and still round-trips a
  `RunCommand`. Every `*IT` runs in every `mvn verify`, so it gates every release request.
- **Deleting the module was the load-bearing half of adopting the jar.** The published coordinate is
  exactly the one the vendored module occupied, and Maven resolves in-reactor before it resolves a
  repository — so while that module existed the pin was silently shadowed and a green build proved
  the opposite of what it claimed.
- **`qits.projects.agent-image-version-override` is an emergency hatch and must stay unset.** A
  deployment carrying one is running an image nothing here gated. It is spelled `-override` because
  the old name is the name the release listener writes, so override and automatic pin were one
  string and the automatic one won every deploy; nothing on this platform deletes a configuration
  entry, so a *different name* is the only thing that makes the residue stop deciding.
  `agenthost/RetiredImageVersionKeys` warns once at boot when the old key is still set — a WARN and
  never a refusal, because failing to start over an entry nobody can delete turns a tidy-up into an
  outage.

**No vendored protocol module is left in this tree.** The refinement harness one section down had
the other copy, `workspace-daemon-protocol/`, on the same terms and for the same reason, and it went
first — qits-workspace-daemon published its module days earlier. Both swaps were a pom change with
no source edits, which is what keeping each java package identical to the daemon's bought. Copy was
always the fallback and never the preference; there is nothing left here for the rule to apply to,
and a third daemon arriving is a dependency from its first release, not a directory.

**The daemon has no address.** `ProjectsApi` binds `127.0.0.1` from capability 1, so there is no
direct branch anywhere: qits sends an `OpenStream` over the control socket, the daemon dials *out*
to `/projects/daemon/stream/{nonce}`, and `DaemonStreamRoute` marries that WebSocket to the parked
loopback connection `AgentTunnels` accepted. The nonce is the whole authentication — host-minted,
single-use, short-lived — because the control socket names its caller with a path parameter and a
dial-back that named its own project would reproduce that weakness in a second place. That
token-free control socket is inherited from qits-workspaces and closes with it when qits-idp machine
auth lands; do not add an interim token.

**Nothing rewrites a path.** `ContainerProxyRoute` forwards `/projects/container/{id}/commands` byte
for byte, and the daemon is *told* which leading part is its own address
(`QITS_PROJECTS_DAEMON_API_BASE_PATH`, rendered by `ContainerProxyPath.base`). Do not add a
`substring` here: a hop that rewrites leaves the two ends disagreeing about the destination's own
address, and the disagreement surfaces a long way from the rewrite. A **WebSocket upgrade does not
go through `vertx-http-proxy` at all** — `proxyUpgrade` does it by hand, because the library skips
its whole interceptor chain on an upgrade (so the bearer never arrives) and pipes with no
`writeQueueFull`/`pause`/`drainHandler` at all.

**The proxy admits few callers** (qits-1575). The daemon behind it is the delivery desk's, and the
owner ruled that agents do not reach it. `ContainerProxyRoute.admit` decides before the tunnel lookup
and before any byte or upgrade is forwarded. `qits:system`, `qits:admin` and `qits:admin-agent`
reach any project; `qits:desk-admin` reaches only its token's `project`; anonymous is 401 (also the
`container-proxy` auth permission); everyone else, `qits:agent` included, is 403.
`ContainerProxyAuthorizationTest` pins each row. An agent that needs another agent's transcript reads
it through qits-workspaces, never through this proxy.

**The env contract is the front desk's**, in the table under "Front desks": a desk dials home at
this service's own host (`wss://projects.qits.<d>/…`) with its own `qits_tok_`, and git reads go through the image's
credential helper against `githost.qits.<d>` (`GIT_CONFIG_GLOBAL`, `QITS_GIT_AUTH_HOST`). It grants
reads and no writes: a desk token is commissioned `"gitRefs": []`. The direct path's commissioned
client pair (`QITS_COMMISSIONED_*`, `*_AUTH_TOKEN_URL`) is gone with it.

**The harness gets exactly one MCP server: the central `qits` server** (qits-630, qits-1174).
`QITS_PLATFORM_MCP_URL` names the qits CLI served over MCP — application
`qits-platform-access-mcp-service`, at its own host `https://mcp.qits.<d>/mcp`, which the front
desk's spec composes from `qits.domain` (a refinement room is a session in the same desk). There is
no `qits.projects.platform-mcp-url` or `qits.projects.own-host` any more (qits-1415): nothing read
them once front desks replaced the container factories. This service serves no MCP
server of its own any more, and sets no `QITS_REPOSITORY_MCP_URL` or `QITS_OBSERVABILITY_MCP_URL`.
The server has one tool per leaf command, named by the command path joined with `_`
(`work_details`, `work_update`, `work_status`, `work_block`, `work_create`, `work_list`,
`work_transition`, `work_comment_create`, `work_dossier_*`, `work_members_*`, `work_progress`,
`work_design_*`, `repositories_branches`, `repositories_commits`, `repositories_commit-subjects`,
`observe_errors`, …). It calls this service's REST doors with the agent's own bearer (`qits:agent`),
so those doors decide what an agent may write. It is scoped by that bearer, not by its url, so the
url carries no ids; the one narrowing is `agentReadOnly=true`, which the harness appends for a
read-only surface and which limits the server to read tools. The daemon renders it as the built-in
`qits` server on every surface whose configuration has it on. Claude is launched
`--strict-mcp-config`, so the shared `/claude-home` volume's own MCP entries are ignored.

**The token is not a boundary.** `qits.projects.daemon-api-token` is peer authentication behind a
loopback bind — it says "qits is calling", never "this user is calling" — so the proxy *sets* it,
replacing whatever the caller sent, and a forwarded one would be a credential leak. It ships with a
default so a deployment needs no configuration; the other end is still fail-closed, because a daemon
handed no token does not bind its API at all.

### The direct path's credential and runtime are retired

The per-container idp client (`AgentCommissions`, `agent_credential`), the container runtime over
qits-containers (`ContainersAgentRuntime`), the idle sweep, the stale-image sweep and the stop-never-
remove policy went with qits-767. Their successors are the desk's token (`FrontDeskTokens`), the
DESK lease that runs the container (`targethost/DeskLeases`), the demand and `FrontDeskSweep`, `FrontDeskSpecRoll` and the
DELETE door — all under "Front desks". A daemon's `ProvisionFailed` is still recorded per project
in `AgentDaemonRegistry` and still reads `FAILED` with its `failureDetail`.

### Agent surface configuration

**What a session runs as is a row here now, not a constant in a daemon.** A *session surface* is
where in the product a session was started from — `project.work`, `epic.chat`, `epic.agent`,
`workspace.chat`, `workspace.agent`, `epic.autonomous`, `ticket.dispatch`, `project.delivery` — and one
configuration per surface, **platform-wide**, holds the harness, model, effort, remote control,
permission mode, activity tracking, the system prompt, the initial prompt, and whether the one built-in
MCP server, `qits`, attaches and is read-only. Schema in `V16`; entities, store and shipped
defaults in `domain`; two controllers and the boot seed in `service`.

- **`project.work` is the one desk; `project.epics` and `project.tickets` are retired
  (qits-403, fully deleted qits-404).** The merged front desk at `:project/work` launches every new
  session as `project.work`. The two old keys left `AgentSurfaceDefaults.SURFACES` for `RETIRING` at
  qits-403 — not seeded, not leading the listing, but still in `SHIPPED`, so they resolved and their
  rows stayed, which is what let a container born before the switch keep reading a document naming
  them from its boot-time snapshot. `V30` **inserted** (never updated) a `project.work` row copied
  from `project.epics` — row, built-in and catalog attachments — because the merged desk inherits
  the refinement surface's configuration, not the tickets desk's prompt. It is guarded so an
  existing `project.work` row is never touched, and it cannot be pre-empted by the seed: Flyway's
  `migrate-at-start` runs before the `StartupEvent` that starts `AgentSurfaceSeed`, which then finds
  the row and writes nothing. **qits-404 deleted both retired rows** — `V31` removes
  `project.epics`/`project.tickets` from `agent_surface_configuration` and their attachments from
  both attachment tables (children first, for the foreign keys), and `PROJECT_EPICS`/
  `PROJECT_TICKETS` are gone from `AgentSurfaceDefaults` along with their `SHIPPED` entries and the
  now-unused `TICKETS_DESK_PROMPT` constant — so a container old enough to still name either key now
  reads the neutral default rather than the tickets prompt or the empty epics prompt it used to.
- **`project.delivery` is the delivery desk (qits-1496, epic qits-1440).** The project's front desk
  runs the delivery loop in a session of its own surface, appended **last** to `SURFACES` because the
  order mirrors `AgentSurface.KNOWN` in qits-coding-agents, where it was appended last too. It ships
  the one desk's fields with the brief qits-1517 wrote and qits-1560, qits-1569, qits-1571,
  qits-1568, qits-1596, qits-1601, qits-1597, qits-1604 and qits-1621 amended as its system prompt (`DELIVERY_DESK_PROMPT`:
  one judging rule — approve a change that is what the request's work should change, `.config/qits/`
  included, ask the owner once per item otherwise — and no file or category named the owner's; since
  qits-1571 every command it names is one the shipped `qits` CLI takes, and step 10 reads free slots
  from `qits workspaces list`; since qits-1568 step 4's approval of verified work also clears
  `no-changes`; since qits-1596 it holds the coordinator's rights in its project; since qits-1601
  step 2 excepts a BUSY agent from its thirty-minutes-quiet clause; since qits-1597 nothing wakes it — a person prompts it, it does what was asked, a whole pass when asked for one,
  and ends the turn; since qits-1604 a desk trigger message, starting "You are the delivery desk",
  prompts it too and it acts on each item the message names; since qits-1621 it holds the
  coordinator's platform rights across the estate — logs and telemetry, waits, workspaces, targets
  and their sign-ins, CI cancels, leases, Docker on targets — with its project writes still bound
  and both "never" lines kept) and `Run one pass of the delivery loop.` as its initial prompt, the first turn
  of a session launched on the surface and nothing sent on a schedule. The seed writes the row at
  boot; no migration.
  **The row is platform-wide and the seed never overwrites it**, so the briefs that shipped before
  (qits-1440's dossier text as `PREVIOUS_DELIVERY_DESK_PROMPT`, qits-1517's, qits-1560's,
  qits-1569's, qits-1571's, qits-1568's, qits-1596's, qits-1601's, qits-1597's and qits-1604's as
  `QITS_<n>_DELIVERY_DESK_PROMPT`, each kept byte for byte) are rolled forward by
  `startup/DeliveryDeskBriefRollout`, a boot step beside the seed: a stored `project.delivery`
  prompt **exactly** equal to any previous text is rewritten to the
  current one through `AgentSurfaceConfigurationService.replaceSystemPromptIfUnedited` (every other
  field kept, one unattributed revision); any other text is an owner's edit and is left alone, and a
  row already current, or absent, is a no-op. A future brief change repeats the move: the outgoing
  text becomes one more constant in `DeliveryDeskBriefRollout.PREVIOUS_BRIEFS`.
- **The seed is the safety.** `control/AgentSurfaceDefaults` carries the seven surfaces seeded from
  what the two daemons hardcode today, so turning the store on changes nothing: the tickets desk's
  text block byte for byte, an **empty** system prompt on the epics desk (a value, not an absence),
  skip-permissions everywhere because every launch renders it unconditionally, and on every
  surface the `qits` server alone, marked read-only on `epic.autonomous` and `ticket.dispatch`.
  `AgentSurfaceDefaultsTest` asserts every one of those against the daemons' literals **copied in**
  — deliberately not derived, and it names the file and line each came from.
  <br>**The real test is not written yet and the class says so.** What this feature wants is each
  seeded configuration rendered through `eu.wohlben.qits:qits-coding-agents` and compared against
  what that library renders with no configuration at all; the library is still being extracted from
  the two daemons and is not published, so the literals stand in until it is. The TODO names the
  task and the coordinate.
- **Two surprises in the seed, both faithful.** Remote control is seeded **on for chat and off for
  interactive**, the opposite of the intuition: `--remote-control` is dropped under `--print`, so
  both daemons enable it over the SDK control channel in `claudeChatProtocol` and an interactive
  launch enables nothing. And the two composed surfaces carry **different** bootstrap sentences
  ("this project" vs "this workspace"), because their two daemons spell the constant differently.
  Both read the work item with `work_details` and then implement it: "Read the work item for this
  project with the qits MCP server's work_details tool, then implement what it describes." and
  "Read the work item this workspace is for with the qits MCP server's work_details tool, then
  implement what it describes."
- **A read never 404s.** A surface with no row answers its shipped default; a surface outside the
  vocabulary answers a neutral one with **no** servers. That is what lets a daemon ship ahead of
  this store and a ninth surface be added one repository at a time — which is also why
  `surface_key` carries no check constraint and why the seed is a boot bean
  (`startup/AgentSurfaceSeed`, insert-if-absent) rather than an `insert` in V16. A DDL seed would
  have made the constants and the rows two copies free to disagree.
- **Built-in servers: `qits` only (qits-1174).** `AgentSurfaceDefaults.BUILT_IN_SERVERS` is
  `[qits]`. `RETIRED_SERVERS` is `repository`, `observability` and `actions`; they are gone from
  the store. `RESERVED_SERVER_KEYS` is those three plus `qits`, so the catalog refuses all four as
  external entry keys (as `AgentConfigurationDocument.RESERVED_SERVER_KEYS` in qits-coding-agents
  does). A surface write that names a retired server is a 400 "Unknown MCP server". `V42` read-only marked `qits` where the surface had read-only marked a retired server, deleted
  every attachment to a retired server and renumbered the positions. It adds no `qits` row: a
  stored surface without one had `qits` switched off, and stays so.
- **The pre-approval tool lists are gone.** The constants (`PROJECTS_REPOSITORY_TOOLS` and the
  rest, `shippedToolsFor`) were deleted. A new attachment stores an empty tool list; Claude
  pre-approves `mcp__qits__*`. The editor's write body still has no field for the list.
- **Two doors, and they are different subjects.** `api/AgentSurfaceConfigurationController`
  (`/agent-surfaces`, `qits:admin`) is the editor's — list, read, replace, plus the revision trail;
  it validates a known harness, a known permission mode, an MCP attachment naming a server that
  exists, and the same server attached twice (both harnesses render one `key → config` object, so a
  repeat silently displaces). `api/AgentConfigurationController` (`/agent-configuration`, admitting
  `qits:agent` too) is the readout of the container's document — one versioned snapshot of **every**
  surface, with each external MCP server's credential reported as `credentialSet` and **never its
  value** (qits-3435: it used to answer the resolved document, so every agent token read every MCP
  credential). The document a container actually runs with, values included, is built in process
  (`documentForContainerSpec`) and leaves this service only inside a container spec; nothing fetches
  it over HTTP. A snapshot, not a subscription: a container keeps what it was born with and an edit
  applies to the next one, deliberately and with nothing in the UI about staleness.
- **The revision trail is `AuditEntry`'s shape**, because that is this estate's answer for edited
  text with a history and an author: append-only, one row per write, the principal beside a JSON
  snapshot of the whole configuration afterwards, and **not** foreign-keyed to the row it describes
  so a retired surface's history survives it.
- **The attachment set is replaced by an explicit delete–flush–insert**, not a cascaded collection.
  The unique `(surface_key, server_key)` constraint is why: a Hibernate flush is free to insert
  before it deletes, which turns a no-op edit into a constraint violation.
- **`agenthost/AgentConfigurationWireReflection` is the native-image registration**, the third
  member of `bus/EventWireReflection`'s family. The REST return type would have been registered
  anyway; what would not is the same records going through the injected `ObjectMapper` outside a
  request — every revision snapshot today, and the mounted document next.

### The harness capability catalogue

**What fills the model and effort dropdowns is discovered, never hardcoded.** The valid values belong
to the harness binary inside the image: they differ per harness and change when the image is rebuilt.
So a daemon probes its harnesses once at container start, reports through `GET /agents/available`,
and this service caches the report — `V17`, `entity/AgentHarnessCapability`,
`control/AgentCapabilityCatalogueService`, `api/AgentCapabilityController` at `/agent-capabilities`
(`qits:admin` + `qits:system`).

- **Two doors on one noun, facing opposite directions.** The `PUT` is the daemon's report and is the
  **only** writer; there is no editor door onto this store and there must not be one, because a
  hand-typed model list is exactly the hardcoded catalogue this feature removes. The `GET` is the
  editor's and must never spawn a process or wait on a container — the editor is a platform-wide
  route with no container in front of it — so it is one query and a fold.
- **The ingest body IS the daemon's `/agents/available` body**, with `imageVersion`, `reportedBy` and
  `capabilities[]` added; `agents` and `defaultAgent` may be present and are ignored. Pass-through
  rather than a translated shape, so the relay (this service for its own agent container,
  qits-workspaces for a workspace's) has no opinion to drift.
- **Keyed by harness AND image version, and the union is refused on purpose.** Two containers can run
  two builds at once, so merging their answers would offer a model set no single binary has. The
  newest report wins **whole**, names its `imageVersion`, and the losers appear as
  `otherImageVersions` — named, never folded in. **Newest by arrival, not by version string**: an
  image version is a name, a report is an event, and only the second has a time.
- **Three booleans, each distinct from an empty list.** `modelsEnumerated: false` — the harness has
  no listing command and this is a shipped alias set (Claude Code), so the editor leads with the
  free-text escape. `effortSupported: false` — no effort flag exists at all (Kimi), so the editor
  shows **no** effort control rather than a disabled one carrying Claude's values. `probeFailed` —
  these lists are a fallback rather than a reading of the binary, which the editor can say.
- **An empty cache is supported, not degraded.** `control/AgentCapabilityDefaults` answers a harness
  nobody has reported, flagged `shipped`, so the editor works on a fresh estate. Those values are a
  deliberate **copy** of the library's, which is where the probes live; the copy is only ever read
  while the cache is empty, so a drift lasts one container start rather than for ever. It reports
  `authenticated: false` — fail-closed, since nobody has looked.

### The external MCP server catalog

**Servers this platform does not own, defined once and attached per surface.** `V18`;
`entity/AgentMcpCatalogEntry` + `entity/AgentSurfaceExternalMcpAttachment`,
`control/AgentMcpCatalogService`, `api/AgentMcpCatalogController` at `/agent-mcp-catalog`
(`qits:admin`). A surface names the entries it attaches in its ordinary write body
(`externalMcpServers`, keys only).

- **A sibling attachment table, not a `kind` column.** A built-in attachment carries three narrowing
  booleans, a read-only marker and a per-attachment tool list; an external one carries none of them —
  the url is the entry's, there is no narrowing to apply to somebody else's server,
  `agentReadOnly=true` is this platform's own marker, and the tools belong to the entry. One table
  would have been five always-null columns and a discriminator deciding which half of the schema
  applies.
- **Three refusals on write, each closing a silent failure.** A reserved key (`repository`,
  `observability`, `actions`, `qits`) would displace a platform server in the rendered `key → config` object
  and the session would look normal while talking to somebody else's server. A non-http(s) URL cannot
  be carried: Kimi's ACP shape is `(key, url, tools)` with no place for a stdio command. And a
  credential key with no credential set is a 400 naming it and the `qits agent-mcp credentials set`
  verb; the document build checks again, because a credential can be deleted after the entry.
- **`AgentMcpCatalogEntryDto` never carries a value; `AgentResolvedMcpServerDto` is the only shape
  that does.** The first goes into the editor's answers, revision snapshots and the OpenAPI document;
  the second exists only inside `AgentDocumentSurfaceDto`, in the document built in process for a
  container spec — never in an HTTP answer: `GET /agent-configuration` answers
  `AgentMcpServerReadoutDto`, which says `credentialSet` instead (qits-3435).
  `AgentMcpCatalogControllerTest.theEditorsAnswersNeverCarryAHeaderValue` and
  `noAdmittedRoleReadsACredentialValue` are the load-bearing negatives here, and
  `theContainerDocumentCarriesTheFullyRenderedServer` is the positive they pair with.
- **The document is version 2 and a surface is `{configuration, externalMcpServers}`.** The previous
  feature answered both doors with one record so operator and container could not drift, and the
  configuration record is still shared — what could not be shared is the *bytes*, because the
  container needs a header value the editor must never see.
- **An unresolvable reference fails the whole document build, naming the key and the surface** (the
  readout door reads no value and answers `credentialSet: false` instead). Never
  a partially-resolved document: a server rendered without its credential 401s on the agent's first
  tool call, which surfaces as a confused agent hours later with nothing pointing back at the store.
- **A delete is refused while any surface attaches the entry**, naming them — which is why
  `agent_surface_external_mcp_attachment.catalog_key` carries no foreign key. An FK would make that
  message unreachable and a 500 inevitable.
- **`allowedTools` IS operator-editable here**: the platform ships no pre-approval list for a
  server it has never heard of. Under
  `--dangerously-skip-permissions` it is the only lever until the permission-mode knob is used.

#### The credentials: this service's own store, write-only (qits-1394)

The values behind the catalog's credential keys live in `agent_mcp_credential` (`V72`;
`entity/AgentMcpCredential`, `control/AgentMcpCredentialStore`, the one implementation of the
`control/McpCredentials` port). They used to be read from qits-configuration under the reserved
application `qits-agent-mcp` (`confighost/`, deleted with that service's removal, epic qits-765);
that application held nothing when the store moved, so nothing was migrated.

    PUT    /projects/api/agent-mcp-catalog/credentials/{key}  {"value":"…"}
           → 200 {key, updatedAt, updatedBy}          qits:admin, qits:admin-agent
    DELETE /projects/api/agent-mcp-catalog/credentials/{key}
           → 204, 404 when none is set                qits:admin, qits:admin-agent
    GET    /projects/api/agent-mcp-catalog/credentials
           → 200 {credentials:[{key, updatedAt, updatedBy}]}   the catalog GET's roles, qits:agent included

- **Write-only.** No answer carries a value — not the PUT's, not the listing's, not a log line, a
  revision snapshot or an exception message. The value leaves the store only through
  `McpCredentials.value`, into the document a container is created with.
- **The key grammar is the catalog's `env.<VAR>`** (`AgentMcpCatalog.requireCredentialKey`), 400
  otherwise, kept from the qits-configuration days so every reference an entry already holds stays
  valid; a blank value is a 400 too. `credentials` is refused as a catalog key, since the literal
  segment wins over `/{key}`.
- **The desk-admin is refused both writes** (`DeskAdminParityTest.REFUSED`,
  `AgentReadAccessTest.DESK_REFUSED_WRITES`/`DESK_ADMIN_REFUSED_WRITES`): the catalogue its surface
  is built from is its own rights, like the entry writes.
- **A credential change moves the document's bytes**, so the desk's `spec_hash` moves and the spec
  roll replaces it once it is quiet — the same "an edit applies to the next container" as any store
  edit.

### Injecting the document into the project's agent container

**A project agent container is born holding what its sessions run as.** `FrontDeskSpecs`
builds the resolved document from the store **in process** — no fetch, because the store is here —
and puts it in the container's spec beside the path it is to land at. The surface this
container's sessions launch with is `project.work` (`project.epics` and `project.tickets`, the two
desks it replaced, are retired outright since qits-404 and resolve to the neutral default); what
goes in is *every* surface, which is the container door's own decision and its javadoc carries the
argument.

    QITS_PROJECTS_DAEMON_AGENT_CONFIGURATION       the whole resolved document, serialized
    QITS_PROJECTS_DAEMON_AGENT_CONFIGURATION_PATH  /tmp/qits/agent-configuration.json
                                                   (qits.projects.agent-configuration-path)

- **Both or neither.** A path naming a file nothing wrote must fail the daemon at boot rather than
  read as "this container was given no configuration" — which is a real and different state (every
  container created before this shipped is in it) and has to stay distinguishable.
- **The shape is the estate's, landed first by qits-workspaces-service (38534c4)**, whose pair is
  `QITS_WORKSPACE_DAEMON_AGENT_CONFIGURATION` / `…_PATH` at the same `/tmp` path. The names carry
  each daemon's own prefix and that costs the library nothing: each daemon reads its own environment
  and hands the library a **path**, so `AgentConfigurationDocument.readFrom(String)` stays one
  contract. What must not diverge is the shape — two variables, both or neither, bytes plus path —
  and it does not. Append-only once a container exists, like the two path contracts above.
- **It is an environment variable and not the mounted file the epic specified, because nothing here
  can mount one.** `ContainersWire.Spec` carries `volumeMounts` and `sharedMounts` and *no* way to
  materialize host content, and this service holds no docker socket and writes nothing to the docker
  host at all — so neither host that creates a container (this one or qits-workspaces, which uses the
  same client) can produce the file. The daemon writes it at boot from the value it was created with
  and hands that path to the library's `readFrom`, so every decision the epic made survives — the
  file the library validates at boot, the path passed in by the host, the snapshot taken at creation,
  the recreate-only reach — and only the transport moves. **The cost is stated rather than hidden**:
  a value in env is readable in `docker inspect` and the document carries resolved external-MCP
  credentials. The desk's own env already carries its `QITS_TOKEN` on those terms.
- **`/tmp` because that file is derived, not durable**, and because it is the one place writable by
  the arbitrary host uid the container runs as: `/workspace` is the project's git checkout (a stray
  file there lands in somebody's `git status`) and `/claude-home` is the platform-wide credential
  volume every other container mounts, where a per-container document would be overwritten.
- **The document is stamped with the store's last change, never with `now`, and that is
  load-bearing.** `AgentSurfaceConfigurationService.documentForContainerSpec()` reads the newest
  revision instant instead of the wall clock the container door uses. These bytes are part of the
  desk's `spec_hash`, and the runner recreates a desk whose hash moved: a document that differed on
  every render would make **every spec roll a container replacement**. Nothing else needs a stamp: a catalog entry's url or a resolved credential changing moves
  the bytes themselves.
  <br>**qits-workspaces solves the same problem by storing the document on the workspace row**
  (38534c4) — it has to, because over there the document arrives from a *fetch* and re-fetching per
  ensure would be a new answer every time. Here the document is built from a database this service
  owns, so making the build deterministic is the whole fix and there is no column to keep in step.
  Same rule, different half of it: the spec must be reproducible from what the container already is.
- **That same hash IS the epic's "an edit applies to the next container".** A store edit changes the
  document, so the spec roll replaces the desk once it is quiet and the edit takes effect. No push,
  no poll, no staleness flag, and nothing in the UI about it.
- **A document that cannot be built fails the ensure, loudly.** A surface attaching an external MCP
  server whose credential is not set throws out of `document()` naming the
  key and the surface, and the desk reads `FAILED` with the reason on `failureDetail`. **This is deliberately the opposite of
  qits-workspaces' policy**, and the difference is what fails: over there the document arrives over
  the network from a peer that can be down, so refusing to create the workspace would trade a
  configuration outage for a work outage. Here the build reaches a database this service already
  cannot run without, and the only way it fails is a catalog entry somebody attached with a
  credential that is not there — a configuration error a person made and can undo, which would
  otherwise become an agent talking to a server that 401s on its first tool call.
- Blank `qits.projects.agent-configuration-path` switches the whole injection off: neither variable
  is set and the daemon falls back to the library's shipped constants, which is the state every
  container created before this shipped is in.

### The capability relay: this service's one call site of the ingest door

`PUT /agent-capabilities` was built as a **relay** whose body is byte-identical to a daemon's
`GET /agents/available`, and `agenthost/AgentCapabilityRelay` is qits-projects' carrier of it for its
own agent container. qits-workspaces writes the matching one for a workspace's.

- **It fires on the daemon's `Hello`**, from `AgentDaemonRegistry`, on a virtual thread. That is the
  first moment the container is reachable at all — the daemon binds loopback and is only addressable
  through `AgentTunnels`, so a live control socket is the earliest evidence there is anything to ask.
  It is structurally off every request path: **not** from the ensure door (which returns
  while the container is still pulling an image, long before any daemon has spoken, so a relay there
  would either block the browser or read nothing) and **not** from the capability GET, which is the
  editor's and must never wait on a container. The one process spawn per harness happens inside the
  container at its own boot, not here.
- **`Hello` is NOT the moment the daemon can answer, and the read is retried because of it.**
  Measured live 2026-09-09 (service 2026.909.115344, daemon 2026.909.114544): the probe answered a
  complete report through the tunnel, the ingest door recorded it, and a genuine fresh `Hello` filled
  nothing for minutes. The cause is on the other side of the socket and is structural rather than a
  narrow race — `ControlSocket.start()` kicks the boot self-clone onto a worker and dials home **in
  parallel**, and it is that worker which, when the clone finishes, calls `wireCapabilities()`: probe
  the harnesses, *then* `projectsApi.start()`, the loopback bind. So at `Hello` the daemon's API is
  not listening at all, its own dial-back finds nothing on `127.0.0.1:13338`, the read fails at
  DEBUG, and nothing ever asks again. **There is no better moment to fire at**: no frame announces
  the bind, `Provisioned` is sent from *inside* the clone (still ahead of the bind and the probe) and
  is not sent at all on a reconnect, and inventing one is a protocol change that would strand every
  container already running. So the relay keeps asking **while the daemon says "not yet"** —
  `relay-attempts` (12) reads on a backoff capped at `relay-retry-max-ms` (30s), about four minutes,
  sleeping on the virtual thread. The `inFlight` guard is held for the whole window, so a flapping
  daemon cannot stack windows.
- **The classification is the fix, and it keeps "absent is quiet" intact.** A **404** is a daemon
  that does not serve the route: absence, terminal, quiet. A **503** (what `ProjectsApi` answers on
  every agent route while `agentLaunch` is null), a hop that failed outright, and a **2xx with an
  empty body** are **not ready** and are asked again. A body that *parses* with no `capabilities` is
  an older daemon that answered, so it is terminal and quiet on attempt one; a warm container
  (populated `/workspace`, API up almost at once) still records on attempt one too. **A window that
  ends unanswered is a WARN naming the project and what the last attempt saw** — the whole point of
  bounding it, since every other arm is DEBUG and that silence is exactly how this ran unseen for a
  release.
- **An empty body is NOT a malformed one, and conflating them cost a second release
  (2026.909.130640).** That fix classified by status and then handed everything 2xx to Jackson — but
  the shape the daemon's boot window actually presents through this tunnel is a **200 with nothing in
  it**, not a 503 and not a failed hop. Jackson answers `MismatchedInputException: No content to map
  due to end-of-input`, which landed in the *broken* arm: a terminal WARN, one attempt, no retry.
  Live on 2026-09-09 the entire log for every container start was the HELLO line and that WARN,
  saying the daemon spoke a contract this service could not read — the opposite of true. So the blank
  check runs **before** Jackson, in `ingest` as well as in `read`, and the rule is: a body that is
  absent says nothing about capabilities and can never be the reason to stop asking; only a body
  genuinely present and unparseable is broken. `AgentCapabilityRelayTest` pins the three apart as
  outcomes (`NOT_READY` / `ABSENT` / `BROKEN`) rather than as row counts, because none of them writes
  a row and what separates them is only whether the relay asks again.
- **The read goes through the tunnel like everything else**, at
  `/projects/container/<projectId>/agents/available` — the full proxied path, because no hop rewrites
  one and the daemon serves its API under the address it was told is its own. It presents the same
  `qits.projects.daemon-api-token` bearer `ContainerProxyRoute` sets.
- **Absent is quiet, broken is loud.** Until both daemons are released the ordinary answer carries
  none of `imageVersion`, `reportedBy` or `capabilities` — DEBUG, no row, no failure, and the
  catalogue keeps answering the shipped fallback, which is a state it is designed to be in. A body
  that will not parse, or one naming a harness this platform does not know, is a WARN. A non-2xx is
  never a failure reported to anyone — there is no caller to report a status code to — but it is no
  longer all one answer either; see the status split below. **Nothing here throws into its caller and
  nothing here can fail a container start.**
- **It writes through `AgentCapabilityCatalogueService` in process, but not around the door's
  mapping.** A loopback PUT would need this service to hold a machine bearer for one of its own
  roles and would traverse the whole auth stack to reach the same method; calling
  `AgentCapabilityController.report` directly is not available either — the class is `@RolesAllowed`,
  the interceptor runs on an in-process call too, and a virtual thread reacting to a control socket
  carries no identity (measured: `UnauthorizedException`, which is the door working correctly). So
  the translation moved onto the body record itself, `CapabilityReportRequest.reports()`, a pure
  function the door and the relay share. **Do not write a second one** — that is the third place the
  contract can drift, which is what the ingest door exists to prevent.
- **Two blanks are filled and only two.** `imageVersion` from this host's own image pin and
  `reportedBy` from the project, *when the daemon named neither*. The image version is half the key
  the catalogue stores under and this service chose the pin, so a report keyed on the empty string is
  one that cannot be told apart from another build's. A daemon that names them wins, always.

## Refinement sessions (epic qits-770)

**Every refinement room is a session of its project's front desk**, not a container of its own. The
desk's daemon (capability 3, `qits-projects-daemon-protocol`'s `Sessions`/`SessionReport`) runs every
room's harness session in the one desk container — the multiplex — keyed by the room's entity id, on
the room's own token (qits-1482's `sessionCredentials` key). `refinementhost/RefinementSessions` is
the whole of it. The per-room containers are retired (qits-1316, see "Refinement containers"); a row
opened before V58 is a session room like every other.

- **The desired list** (`RefinementSessions.compose`, pure, `RefinementSessionsComposeTest`) is
  always the full one: `front-desk` (surface `project.work`) RUNNING while the project's
  `front_desk.lifecycle` is `ALWAYS_ON`; on `ON_DEMAND` it is STOPPED when the desk has a stored
  session id and left out when it has none — the desk panel still launches that session with `POST
  /agents`, and the daemon keeps the desk anyway while the delivery loop is on (`deliveryOn() ||
  running`), so a delivering desk resumes and a non-delivering one is not kept. Either way its
  `resumeSessionId` is `front_desk.session_id` (V60, qits-1619), so a recreated desk resumes its
  own session — then one entry per room: key the entity id, surface `epic.chat`, RUNNING
  while `last_demand_at` is younger than `qits.projects.agent-idle-timeout` (PT4H, the desk's own
  key), else STOPPED; `resumeSessionId` the last reported `session_id`; the entity's `qualifiedId`,
  `title`, `status`, effective `blocked` and `blockSource` read live (`entities.fresh`).
- **When it is sent** (`RefinementSessions.push`, never throws, only to a daemon whose `hello` said
  `AgentDaemonRegistry.SESSIONS_CAPABILITY` = 3): after the credentials on `hello`; on every change —
  a room opened, ensured, stopped or discarded (`RefinementService`), its entity moved, blocked,
  unblocked or retitled (`api/AgentEntitySignals` → `RefinementSessions.entityChanged`, with the
  announced facts); and every `qits.projects.desk.sessions-resend-interval`
  for every capable connected desk (`pushAll`). **The credential goes first**: the open mints the
  room's token (which sends `sessionCredentials`) before it stamps demand and pushes, and the hello
  sends credentials before sessions. A room whose token could not be minted is still listed; the
  daemon reports it FAILED until the reconcile mints it.
- **The report** (`SessionReport`, `RefinementSessions.onReport`): each named key's `state`,
  `detail` and `commandId` land on `refinement.session_state`/`session_detail`/`session_command_id`,
  its `sessionId` on `session_id` when it carries one (kept after a stop, so the next launch
  resumes); a room the report leaves out is STOPPED. The `front-desk` key's non-blank `sessionId`
  lands on `front_desk.session_id` the same way (written when it differs, never cleared; nothing for
  a project with no desk row). A row that moved fires its `PROCESS` hint. An `AgentActivity` naming a
  room's `commandId` re-stamps its demand at most once a minute, while the room is still wanted, so
  a person working in a room is not stopped at the idle window.
- **The desk is wanted for a room** (`deskhost/RefinementDemand`, a `FrontDeskDemandSource`): while
  any of the project's rooms wants its session, so a refinement starts an `ON_DEMAND` desk.
  `RefinementService` fires the CDI event `refinementhost/RefinementDemandChanged` on every demand
  move; `FrontDeskHooks` creates the desk row when it is now wanted and reconciles it; the sweep
  creates the desk of such a project like an `ALWAYS_ON` one.
- **The cap**: `qits.projects.refinement-sessions-max` (4) rooms of one project may want their
  session at once. The open of one more, or the ensure of a stopped one, is a **409**
  `{"error":"REFINEMENT_SESSIONS_FULL"}` naming the running rooms by qualified id. Re-opening an
  existing room at the cap answers the room unstamped (its ensure says why).

| route | behaviour |
| --- | --- |
| `POST /work/{q}/refinement` (`startWorkRefinement`) | find-or-create, demand stamped, pushed |
| `POST /refinements/{id}/ensure` (`ensureRefinementSession`) | demand stamped (cap), pushed; `{refinement}` |
| `POST /refinements/{id}/stop` (`stopRefinementSession`) | demand cleared → STOPPED, pushed |
| `POST …/ensure-container` (`ensureRefinementContainer`) | alias of `ensure`, with an already-settled `technicalProcessId` |
| `POST …/discard` | row deleted (draft, sketches, designs cascade), pushed without the key (which stops the session), token revoked, credentials re-sent |

**`ensure-container` stays only because qits-platform-access-cli's pact calls it** (`qits work
refinement open`, pinning `technicalProcessId`); it goes when that consumer releases a pact without
it. `stop-container`, `recreate-container` and `active-process` are gone and answer 404
(`RefinementContainersRetiredTest`). `EntityResolutions` still calls `discard`.

**Nothing server-side composes a room's prompt** (the SPA's draft does, and the session's surface
brief). No branch, no container placement and no 502 are on the open.

**`RefinementDto`** carries `sessionId`, `commandId`, `deskStatus` (the desk's `FrontDeskState`
word: QUEUED, PROVISIONING, RUNNING, STOPPED, FAILED, UNAVAILABLE, ABSENT, through the port
`refinementhost/RefinementDesk`, implemented by `deskhost/FrontDeskRefinementDesk`), `deskDetail`
(its failure) and `deskBase` (`/projects/container/<projectId>/`). `runtimeStatus` is the reported
state (STARTING | RUNNING | STOPPED | FAILED; before any report, STARTING while wanted, else STOPPED)
and `runtimeError` its detail; `agentActivity` is always null. The container fields — `branch`,
`parent`, `clean`, `ahead`, `behind`, `conflictsWithParent`, `daemonConnectedAt`, `daemonVersion`,
`daemonOutdated`, `pinnedDaemonVersion`, `daemonVersionStale` — are gone (qits-1316; no pinned
consumer pact asserts them). `epicId` stays.

**Each room holds its own token (qits-1482, V50).** `RefinementTokens`
(`idphost/IdpRefinementTokens`, the suite's `FakeRefinementTokens`) mints a `qits_tok_` of idp kind
`refinement` (→ `qits:agent` only), contextId the row id, claims `{project, entity}`, `gitRefs []`,
onto `refinement.token_*`. Minted by `RefinementService.findOrCreate` (create, and a later open of a
row holding none) and **never fails the open**: a failed mint is a WARN and
`RefinementTokenReconcile` (boot + `refinement-credentials.reconcile-interval`, NORMAL only) mints
for every row holding none and revokes every live `refinement` token no row names (5 min mint
grace). Revoked by `discard` before the row goes, so `EntityResolutions` revokes it too.
`RefinementService.credentialOf` answers `{key: entityId, token, subject}`; the room's credential is
in its project's desk's `sessionCredentials` frame under the entity id (see "The sessions'
credentials ride the control socket"). **The `entity` claim binds**:
`EntitiesAgentAccess.requireEntity` (via `api/RefinementAccess.reach`) answers 403 on every
`/refinements/{id}/…` door and on `POST|GET /work/{qualifiedId}/refinement` when the bearer carries
an `entity` claim naming another entity; `GET /projects/{projectId}/refinements` filters to the
claimed entity's row rather than refusing. A bearer with no `entity` claim is judged as before
(`RefinementEntityBindingTest`).

**Resolving the entity discards its room, and that is a rule of the service.**
`refinementhost/EntityResolutions` is the only thing a door may use to move an epic's or a ticket's
status: it previews the move (`WorkEntityService.planTransition`, which throws every refusal the
transition would), discards the room when the target **resolves** the entity — `IMPLEMENTED`,
`VERIFIED`, `DONE`, `DROPPED` (supersede included), never the `REPORTED→REFINED` freeze — and only
then transitions. `POST /work/{qualifiedId}/status` (`WorkEntityDoors.move`) uses it; `POST
/work/transition` and its one-entry `PUT /work/{qualifiedId}` do not (a gap, stated rather than
fixed), and neither does deleting an entity. Do not call `WorkEntityService.transition` from a door
(`EpicResolutionCleanupTest`).

**Designs are frozen HTML kept with the refinement** (`refinement_design`, V5) — one self-contained
document per page, styles inline, cascading from the row like the draft and attachments do.
`RefinementDesigns` holds the writes and `/refinements/{id}/designs` serves them; a list leaves the
document out and only the single read carries it. There is deliberately **no content route**:
agent-authored HTML served same-origin would be an XSS door into the platform's own session, so the
bytes only ever travel as a JSON field and the SPA renders them in a sandboxed iframe with scripts
off. **A design has no lifecycle** (V20): a REST `POST` creates and a `PUT` rewrites in place; the
central server's tools are `work_design_list`, `work_design_get` and `work_design_put`; `POST` and
`PUT /refinements/{rid}/designs` admit a `qits:agent` bound to the project. A write carrying a version
somebody has already moved past is a **409 carrying the current row**, never a merge
(`error/StaleWriteException`).

**`processhost/` is the technical-process port's live implementation**; the repository-scoped
narration (pull/push/sync leases) runs on it, `api/TechnicalProcessEventsController` streams it, and
`ensure-container`'s settled process is one of its rows. Everything in it is this process's memory;
an evicted id answers the 404 the frontend reads as "expired".

Tests: `RefinementSessionsComposeTest` (pure), `RefinementSessionsTest` (the frame on hello and on
every change, capability gating, credential-first ordering, the report, the doors, the desk demand,
the cap), `RefinementTokenTest`, `EpicResolutionCleanupTest`.

**Event** `RefinementRoomChanged` (qits-3088: `projectId, workId, qualifiedId, refinementId, kind
ROOM|SESSION|CHAT|DRAFT|IMAGES|DESIGNS, changedAt` — no bodies; a page re-reads through the room's
doors). It exists because the landing app holds only the one shared domain-event subscription and
cannot read the room's own stream (`/refinements/{id}/events`). `refinementhost/RefinementRoomEvents`
decides and reads the row; `bus/RefinementRoomAnnouncer` (`@DefaultBean`) renders the qualified id
and publishes; the suite records through `RecordingRefinementRoomAnnouncer`. **Two ways in:**
`RefinementEventBroadcaster.emit` hands it every hint its debounce lets through, watched or not —
so the event goes out wherever the room's stream emits and at its rate (`PROCESS` → `SESSION`,
`PROMPT_DRAFT` → `DRAFT`, `PROMPT_ATTACHMENTS` → `IMAGES`, `DESIGNS`; `GIT_STATUS`/`FILES` announce
nothing) — and `RefinementService` (open of a new room, discard) and `RefinementSessions.onReport`
(the session's command moved: the chat re-attaches) announce `ROOM` and `CHAT` directly, which the
stream never carried. The work item is `workId`, not `entityId`, because that is the key the landing
app's payload reader collects. Off-thread (a virtual thread), never throws. Not matchable by `qits
wait` yet. `RefinementRoomEventsTest`, `EventWireReflectionTest`.

### The refine action, for any archetype (qits-395)

**Opening a refinement room is one action for an epic or a ticket**, beside the dispatch
door and deliberately not part of it (`projects/api/WorkRefinementController` → `RefinementService
.findOrCreate`; it was `EntityRefinementController` at `/entities/{id}/refinement` until qits-976):

    POST /projects/api/work/{qualifiedId}/refinement   (qits:admin)
      → {"refinement": RefinementDto}                    find-or-create
    GET  /projects/api/work/{qualifiedId}/refinement   (qits:admin, qits:agent)
      → {"refinement": RefinementDto | null}             find only; 404 only for an id naming no entity

It shares an address with `/work/{qualifiedId}/dispatch` and nothing else. A dispatch is a
qits-workspaces agent on `ticket/<qualified id>` or `epic/<qualified id>`; a refinement is a `domain`
row and a session of the project's front desk. `RefinementDto` carries `entityId`; **`epicId` stays,
holding the same value** for every archetype, for an older SPA's `row.entityId ?? row.epicId`.
Nothing new may read it. `POST /refinements {"epicId"}` went in qits-399 (the bare `/refinements`
answers **404**, `RetiredEntityDoorsTest`).

The refusals, all on the **create** path, in order: 404 unknown id; **409 for a feature or a task**
(no phase of its own — refine its epic); **409 unless REPORTED**, since refinement is the REPORTED
phase; **409 while a dispatch runs on it** (below); 409 for a project with no wrapper; and a 409
`REFINEMENT_SESSIONS_FULL` beyond the cap.

Concurrency, decided:

- **One room per entity.** A second open answers the first (unique `entity_id`; a racing insert
  loses to the constraint and adopts the winner). **An existing room is answered whatever the
  entity's state now**: refusing to show a room because its status moved on would strand the only
  place its prompt, sketches and designs are reached from. Discard, or a resolving transition, is how
  a room ends.
- **No new room while a dispatch runs on the entity: 409.** At REPORTED a dispatched agent *is*
  refining, and two authors on one draft overwrite each other. "Running" is an **ACTIVE** agent of the
  entity, read through `WorkspaceAgentDispatch.agentsFor`. That read **never throws and answers empty
  on failure**, so the check **fails open**. The reverse — dispatching onto an entity whose room is
  open — is **not** refused by the dispatch door today.

`work_dossier_inline` and the REST inline door stay **epic-only** — dossier assets are epic-owned by
epics V8's decision — so a ticket's room has sketches and designs but no inline door.
**No surface key moved**: every room's session runs as `epic.chat`, whose rename is the separate
four-repository sequence `AgentSurfaceDefaults` describes.

## Refinement containers

**Retired (qits-1316, epic qits-770).** A refinement room used to run in a container of its own —
the workspace image and `qits-workspace-daemon` on a `refining/<slug>` branch of the wrapper, with a
commissioned idp client per room, its own control socket, tunnel and proxy
(`/projects/refinement-daemon/…`, `/projects/refinement-container/…`), git drift and a stale-image
sweep. All of it is gone: `RefinementContainerFactory`, `RefinementRuntime`,
`ContainersRefinementRuntime`, `RefinementCommissions`, `RefinementCredentials`,
`IdpRefinementCredentials`, `RefinementCommissionReconcile`, `RefinementDaemonRegistry`,
`RefinementControlSocket(Access)`, `RefinementTunnels`, `RefinementStreamRoute`,
`RefinementProxyRoute`, `RefinementPaths`, `RefinementStaleImageSweep`, `RefinementDrift`,
`RefinementAgentEntities`, `RefinementMessageCodec`, `RetiredRefinementImageVersionKey`,
`RefinementDaemonPinIT`, the `refinement-*` container config keys and
`qits.projects.containers.ensure-patience`. V59 dropped `refinement.branch`, `parent`,
`commissioned_client_id` and `commissioned_client_secret`. Every row was kept and is a session room
("Refinement sessions"). `RefinementContainersRetiredTest` keeps it so: the classes absent, the three
removed doors 404, the columns and the config keys absent.

**What the containers left outside the database is cleared at boot** by
`refinementhost/LegacyRefinementContainers` (NORMAL mode, a virtual thread, idempotent; a failure is
a WARN the next boot retries; it logs what it removed, `LegacyRefinementContainersTest`):

- every row's place `owner/refinement/<rowId>` at qits-containers is deleted, then its volume
  `qits_refinement_<rowId>` (404 is done; a refused place keeps its volume for the next boot);
- every idp **client** of kind `refinement` this service owns is deleted — through
  `IdpClients.liveClients`/`deleteClient`, i.e. `GET`/`DELETE <idp>/api/clients…` and
  nothing else. **The rooms' live tokens carry the same kind word and are never touched**: they are
  `qits_tok_`s on the separate `<idp>/api/tokens` listing, which this class has no client for;
- every `refining/*` branch on every project's wrapper is deleted by an ordinary push through the git
  host.

**One remnant answers on a consumer's word**: `GET /projects/api/pins` still has a `refinement` row
(`qits.projects.refinement-image-repo` at `WorkspaceImage.VERSION`, which is why
`qits-workspace-daemon-protocol` stays a dependency), because qits-orchestrator-service's pact pins
that answer at exactly two rows. It goes when that pact stops counting them.

## The container orchestrator

**This service holds no docker socket, spawns no process and starts no container through
qits-containers any more.** A project's agent container is a front desk on a DESK lease and a refinement
room is a session in it. Exactly two classes still call `ContainersClient`, both boot one-shots that
clear what the retired paths left: `deskhost/LegacyAgentPlaces` (the `project-agent` places, deleted
with their volumes, and a surviving volume read back to be named) and
`refinementhost/LegacyRefinementContainers` (the `refinement` places, then their volumes). If a
docker argv, or a third caller of the client, ever appears in this repository, that is the
regression.

- **A place is `owner/workload/ref`.** `qits.projects.containers.owner` **must equal the machine
  token's `sub`** once the far side's gate is on (its `OwnerGuard` compares them), which is why it
  defaults to reading `quarkus.oidc-client.qits.client-id`. Two instances must not share it.
- **The client never throws, and its four answers are the whole vocabulary.** A refusal and an
  unreachable service mean opposite things, so a 404 is "there is nothing there" and everything else
  that is not a 2xx is "we could not ask". Do not add a fifth outcome by catching something.

**Nothing here reaches an orchestrator under test.** The test config points `qits.containers.url`
at `http://127.0.0.1:1`, so a call that escaped a fake fails fast; both one-shots are tested against
`containershost/StubContainersServer`.

**`containershost/ContainersWireReflection` is the native-image registration**, the second member of
`bus/EventWireReflection`'s family — the client jar builds its own `ObjectMapper`, so the wire
records are invisible to the build step that scans for what needs reflecting on. The list is the
client's README's list; keep them the same.

## Schema changes

`domain/src/main/resources/db/projects/migration/`, hand-written, its own lineage on its own
datasource. Never touch the monorepo's `db/migration` — that is a different database. Epics has its
own lineage under `entities/src/main/resources/db/epics/migration/`; the two never mix.

Entities live in a **named** persistence unit (`projects`), not the default one. An `EntityManager`
injection therefore needs `@PersistenceUnit("projects")`.

**Two PostgreSQL databases, and both lineages restarted at V1 to say so.** This application declares
`resources: postgresql:db, postgresql:epics:qits_epics` in `.config/qits/deployments.yml`;
qits-platform-deployments creates a role and a database for each before the container starts and
injects `QITS_RESOURCE_DB_*` and `QITS_RESOURCE_EPICS_*`. The two library jars map those onto
`quarkus.datasource.projects.*` and `quarkus.datasource.epics.*` in their own shipped defaults —
that mapping is the application's job, never the deployer's — and neither triple has a fallback: an
unset variable leaves the expression unresolvable and the process dies at Flyway naming it.

**Every postgresql datasource carries a three-line resilience block, and `DatasourceBaselineTest`
fails the build if one loses a line.** The lines are `jdbc.driver=eu.wohlben.qits.db.PatientPgDriver`,
`jdbc.validate-on-borrow=true` and `jdbc.acquisition-timeout=15S`, and they only work as a set:
stock Agroal does *not* wait for a database that is gone (a failed connection **creation** goes
straight to the caller, so `acquisition-timeout` alone bounds nothing but a starved pool), the
patient driver is what holds the request while postgres comes back, and validation at borrow is what
turns a dead pooled connection into a fresh creation attempt for it to be patient about. The
measurements are in the superproject's `db-patience-plan.md`.

Three datasources, three places the block is written, and the third is the odd one: `projects` in
domain's jar, `epics` in the sibling's, and `eventstream` in **this application's own**
`application.properties` — the one exception to "nothing the bus needs is spelled here", because the
baseline belongs to the deployed application whoever shipped the datasource, and qits-eventstream's
jar does not carry it yet. Drop those three lines when it does.

The enforcement lives in `service` and **not** one per module, the opposite placement to
`ArchRulesTest` above and for the mirror-image reason: those rules judge classes a module owns, while
this one judges configuration only the deployable has all of. It is a `@QuarkusTest` on purpose —
`application.properties` is a Quarkus config source, so a plain unit test would read the jars'
defaults and none of this module's own lines.

**`DbRetry` (qits-db-core) wraps read seams a cutover would otherwise turn into a wrong answer.** One
is wrapped here: `RepositoryService.findByProjectAndName`, the read behind
`GET …/repositories/by-name/{repoName}` — qits-githost's 404 by proxy, and a git client caches "no
such repository" as an answer rather than as an outage. `RepositoryNameResolver.resolve` is wrapped
too, around its own unique-constraint loop rather than inside it: that loop is the alias race and
retries with no pause, and it used to swallow connection losses for three attempts and then report
them as a race that never happened. Two rules govern every new wrap — **outside**
`QuarkusTransaction.requiringNew()` and never inside an open transaction or a `synchronized` monitor
— and the retried block must be re-runnable, which is why these are reads. `RepositoryNameCutoverTest`
is the proof, and it pins both halves: the read survives a severed connection, and a name that
resolves to nothing still answers 404 on the first attempt.

**The epics board's list reads are wrapped too, and `entities` routes them through one bean.**
`control/ReadPatience` holds the deadline (`qits.entities.read-deadline`, 15S) so the five seams —
`WorkEntityService.listByProject` (per archetype), `WorkEntityService.listChildren` and
`AuditService`'s two histories — cannot drift apart, and so a suite can shorten it: a give-up test at
fifteen seconds is a fifteen-second test. What they are worth: a severed connection would draw a
project with no epics, a feature with no tasks, or an audit log saying nothing ever happened, and
every one of those reads as an answer.

The identical repository calls **inside** this module's writes are deliberately left unwrapped —
slug uniqueness in `insert`/`create`, the cascade deletes, and `listDependents`, which no read path
reaches at all. They run inside `@Transactional`, where a retry would re-run statements on a
connection already marked rollback-only. That is why the wraps sit in the services and not in the
repositories: a repository-level wrap would catch both callers and there is no way to tell them
apart from down there. `WorkEntityService.get` and `nested` are unwrapped for the same reason —
the write paths call them.

`EpicListCutoverTest` is the proof, one seam standing for the five since they share the bean: the
list answers after a severed connection, and a database that stays gone still fails at the deadline
rather than never.

**`DbRetry.inNewTx` holds WRITES through the same cutover, and it is a different offer from
`DbRetry.call`.** It owns the transaction — every attempt is `QuarkusTransaction.requiringNew()` —
so it can separate an attempt that *certainly* did not commit (the body threw a connection-class
failure; Quarkus rolls a failed body back and never commits it) from one nobody can place (anything
the transaction manager reports, a `RollbackException` included, because Narayana spells a lost
commit and a real rollback the same way). Only the first is retried. Three rules govern every wrap:

- **The body is database-only.** It re-runs, so an SSE hint, an HTTP call or a git push inside it
  would happen twice. That is the rule that decides which seams are wrapped here and which are not.
- **It replaces `@Transactional`, never joins it.** A method that kept the annotation would run in a
  transaction the retry cannot open again, and a caller already in one is a wrap that must not exist.
- **Flush last.** Hibernate flushes at commit by default, which puts the write on the far side of the
  line `inNewTx` can classify — the whole write would land in the undecidable commit phase and never
  be retried. `WritePatience` does it for the entities seams; the two domain seams do it by hand.

**`entities` routes every write through one bean, `control/WritePatience`** (`qits.entities.write-deadline`,
15S) — `WorkEntityService`'s create/update/transition/blocked/delete for every archetype, and
`EntityCommentService`'s three. Every one is rows and nothing else, and no caller is transactional:
The callers are deliberately transaction-free (two persistence units, non-XA): the controllers
are so, with their change hints fired *after* the service returns. `AuditService.record` keeps its
`@Transactional` and joins, exactly as it joined the annotation's.

**`domain` wraps the two writes that are only rows, and leaves the rest alone on purpose.**
`ProjectService.update` (a rename) and `RepositoryService.recordBackupOutcome` (the bookkeeping after
the push to the twin has already happened — the case `inNewTx` exists for) call `DbRetry` directly,
the module's existing idiom. Everything else in those two services reaches out of the database inside
its transaction and a retry would do it a second time: `cloneRepository`, `cloneWrapperOrigin`,
`createBlankRepository`, `initWrapperOrigin` and `adoptExistingOrigin` clone, push and call the git
host over HTTP; `setMainBranch` and `deleteBranch` run `ls-remote` and a push; `deleteInternal` and
`ProjectService.delete` tear down workspaces, call the git host's delete and remove mirror
directories;
`attachBackupRemote` is rows only but its sole caller `adoptWrapperRepository` is `@Transactional`,
so a wrap there would nest. `RepositoryNameResolver` keeps its `DbRetry.call` around the race loop.
Honest partial coverage, not a contorted wrap.

`EpicWriteCutoverTest` is the proof, one seam standing for the ten since they share the bean.
`FailingEpicWrites` fails **after** `super.persist`, which is what makes exactly-once a real
question: the create lands one epic row and one audit row, a failure that is not the connection is
reported after exactly one attempt, and a cutover that never ends still gives up at the deadline.

The H2 lineages (V1..V6 and V1..V3) were **deleted rather than continued**, which needed one
precondition: the move is an unwrap and a re-bootstrap, so no database anywhere was on either and no
appended migration would have had a reader. Each fresh V1 is where its lineage arrived, translated,
and both files carry the decisions in their headers — the ones worth knowing without opening them:
`repository_submodule` is simply absent (V4 had dropped it), `last_backup_at` gained the time zone
`Instant` always meant, `clob` became `text`, the archetype check constraint stayed while every other
enum column still refuses one, and both epics backfills went because every database reaching the file
is empty. **A second clean start is not a precedent** — this one cost a re-bootstrap, and the
ordinary rule (keep appending, never edit an applied migration) is back from V1 onward.

**A new migration takes main's highest version + 1, read from main at the time of the request, not
from the branch base.** Two branches cut from the same base pick the same number; the fold merges
them cleanly because the file names differ, and Flyway only refuses "more than one migration with
version N" at the first `@QuarkusTest` boot, ~15 minutes into the release run
(qits-projects-service-rr-362: `V57__desk_triggers.sql` from qits-1604 and
`V57__refinement_sessions.sql` from qits-770). A version at or below main's highest that main
skipped is worse: tests on a clean database pass it, and production, already past it, refuses it as
out of order and the new instance does not start. qits-ci's step prelude now checks both and names
the free version (qits-1669); rename to what it names.

**Expand/contract: drop a column one release after its last reader, never in the release that
unmaps it**, because a rolling deploy drains the old instance against the new schema. qits-770's
`V59__refinement_containers_retired.sql` (commit `8b5458ff`) unmapped and dropped four `refinement`
columns in one release, and the draining old instance logged `column ... does not exist`. Unmap
first and drop next release, so the draining old instance never loses a column it still mapped.

**`V2__causation.sql`, once per lineage, is that rule being followed.** Both add the platform's
generic `causation_id uuid` column (qits-eventstream's `CausedRow`): nullable, in no constraint,
never a foreign key — the event it names lives in qits-events' store — and with no backfill, since
no existing row has an answer to invent. The entities of the time all took it. The stamp fills it from
the ambient `CausationScope` at persist, and **nothing here sets it explicitly**, because no insert
crosses a thread hop: the backup executor and the pull executor only ever UPDATE, and the stamp is
insert-only. Where the decisions land, and why:

| entity | | |
| --- | --- | --- |
| `Project` | `CausedRow` | Created on the request thread (`ProjectService.create`, from REST); the boot-time self-seed is rootless, which is the honest answer. |
| `Repository` | `CausedRow` | The one worth tracing. All four mint paths run on the request thread, and `WrapperReconcileService` is the machine-driven one — a reconcile records, per adopted or cloned member, what asked for it. |
| `RepositoryName` | `@Uncaused` | The only opt-out. An alias is derived, idempotent state; the repository it FKs to is a `CausedRow` one join away and is the row that was actually caused. Decisively, `RepositoryNameResolver` mints the self-name in its own transaction off any request context — the provision worker, or container creation — where no scope stands, so a stamp would record null forever. No event id is ever in reach to set as data. |
| `Epic`, `Feature`, `Task` | `CausedRow` | The central server reaches the same services the SPA does, through the REST doors: an agent minting a task is exactly the flow worth tracing. |
| `AgentCredential` | — | Dropped with the direct agent path (V38, qits-767). `FrontDesk` (V37) is `@Uncaused`: machine state written by sweeps and socket frames, where no scope stands. |
| `AuditEntry` | `CausedRow` | Covers what the live rows cannot. The stamp is insert-only, so an epic row records the cause of its own creation and never of an update; and a deleted row is gone while its DELETE entry stays (audit rows are deliberately not FK'd back). |

The decisions are **enforced, not documented**: `ArchRulesTest` (qits-arch-rules) sits in each entity
module — `domain` and `entities`, one per module rather than one in `service`, because a module owns its
entities and `entities` depends on nothing, so a guard downstream of it would neither see its classes
nor survive its lift-out. A new `@Entity` that neither implements `CausedRow` nor declares
`@Uncaused` fails the build naming the class.

**`entities` needed an `archunit.properties` and no longer does.** Every entity in it participates, so
no class there carries `@Uncaused` and the rule set's negative rule ("nothing `@Uncaused` may
implement `CausedRow`") matched zero classes — which ArchUnit fails by default, and the module went
red for being in the best state the rules describe. The module-scoped
`archRule.failOnEmptyShould=false` bought time; the real fix was `allowEmptyShould(true)` on that
rule in qits-arch-rules, it shipped in 2026.811.152803, and the file went with the pin. Do not
reintroduce it: a rule that matches nothing anywhere else is still a typo worth failing on.

## Tests

- App-level config lives in `service/src/main/resources/application.properties` and **the tests
  inherit it** — Quarkus reads main's copy during a test run and merges the test resources over it,
  so `quarkus.rest.path` and the rest are already in effect. Never re-declare
  them in `src/test/resources/application.properties`: a test copy is free to drift from the shipped
  one, and then a green suite proves nothing about what actually starts. That file is for genuine
  test-only overrides (the persistence-unit wiring, `clean-at-start`, the test port, `target/`
  paths, the test-jar index entry).
- **No dev services and no containers, ever.** A dev service is a container start, and the first
  rule here is that a clone tests green with no docker. The stores being postgres does not change
  that answer: `testdb/EmbeddedPg` starts **zonky's** postgres — real binaries resolved as Maven
  artifacts, spawned as a child process — and a config source per module hands its url, username and
  password to every `@QuarkusTest` at an ordinal above `application.properties`, because the port is
  chosen at run time and cannot be written down. Testcontainers is not on this classpath and must
  not arrive. Every **(module, datasource) pair names its own database** (`qp_domain_projects`,
  `qp_epics_epics`, `qp_svc_projects`, `qp_svc_epics`, and the IT's two) so no two suites can mean
  one schema. `EmbeddedPg` travels to `service` in `domain`'s test-jar; `entities` keeps a **copy**,
  because that module depends on nothing and a test-scoped edge is still an edge.
- **The service suite runs on port 0.** 8081 is Quarkus' default test port and also the address the
  platform's own npm registry is published on, so on the machine this is most likely built on the
  whole suite dies with `Port already bound: 8081` — which reads like a code failure and is not one.
  `quarkus.http.test-port=0` in the service test properties is the answer; the flake below is the
  same rock from the other side.
- **A deleted class stays in `target/classes` and can still win a bean lookup, so the gate is
  `./mvnw clean verify`.** Measured here on 2026-08-17: half the REST suite answered 403 and no
  forwarded role ever reached an identity, while the same tree had passed minutes earlier. The cause
  was `eu/wohlben/qits/projects/security/ForwardAuth{Mechanism,IdentityProvider}.class` — this
  repo's own pre-`qits-auth-core` mechanism, whose **source is gone** while an incremental build left
  the compiled classes behind. Two `HttpAuthenticationMechanism` beans then compete, and the stale
  one reads `X-Qits-User` and no roles at all; which of them wins varies between builds, so the same
  working tree is green in one run and red in the next. A `clean` is not a ritual here — it is the
  difference between testing this repository and testing what it used to be.
- `OpenApiSchemaExportTest` pins `docs/openapi.yml`: it **compares** the served document against
  the committed one and fails with a unified diff when the REST surface moved. Rewrite it with the
  golden switch and commit the result:

      ./mvnw -pl service -am test -Dtest=OpenApiSchemaExportTest -Dsurefire.failIfNoSpecifiedTests=false -Dgolden.update=true

  `-Dgolden.update=true` (or `QITS_GOLDEN_UPDATE=true` in the environment) is the one switch every
  golden in this module reads — `contracts/GoldenFiles`, shared with the provider golden masters
  below (and, until qits-976 deleted the routes it pinned, with `EntityRoutesGoldenTest`); without
  it a run only compares. `info.version` is left out of
  the comparison, because every release bumps it and no API change moves it. The other two extra
  flags are load-bearing on a fresh clone, which is the only state this repo promises:
  `-am` because `domain` and `entities` are 1.0.0-SNAPSHOTs published nowhere, so `-pl service` alone
  cannot resolve them, and `failIfNoSpecifiedTests=false` because `-am` then walks those two modules,
  which have no test by that name. (A plain `./mvnw verify` compares it too — the export is a test.)
  Note also that renaming a class the document names needs a `clean`: a stale nested-record `.class`
  in `target/` fails augmentation with `disagree on InnerClasses attribute`, which reads like a
  dependency conflict and is not one. This is the largest
  published surface of the six services and the one a client is generated from, so the diff is the
  review. It runs as a `@QuarkusTest` and indexes the test classpath, so any `@Path` resource under
  `src/test` lands in the document unless it is `@Operation(hidden = true)` — hence the annotation
  on `IdentityEchoResource`.
- **`golden-masters/` (repository root) is this provider's published contract**, the source of the
  golden-master artifact consumers write their pacts against (epic qits-546). `contracts/
  GoldenMasterRecordingTest` runs each `(state, operation)` pair in its table — the state from
  `contracts/ProviderStates`, an injectable bean a pact `@State` method can delegate to — calls the
  route as `ContractBearers.consumerCaller()` (the old `%test` dev user, named), keeps only the list entries the state created, freezes ids,
  instants and the states' random slug tokens (`contracts/Freezer`), and compares
  `golden-masters/<state-slug>/<operationId>.json` plus `index.json`; the same switch rewrites them.
  A state assumes nothing about the database and is safe to run beside any other, so a slug carries
  a random token and the index lists it under `frozen.strings`. A committed `.json` no interaction
  records any more fails the compare. Every `operationId` it names is an
  `@Operation` on a controller, so renaming one is a contract change, not a refactor. A param is
  frozen like the answer, tokens included, so a qualified id param (`contract-<token>-3`) works.
  Only JSON is recorded: `getWorkDossierAssetContent` serves bytes and has no golden master. A
  request body may name a param as a quoted `"{name}"` (a value or a member name); it is expanded like a
  path's and recorded unexpanded. A member name holding a state's token — `transitionWork`'s answer,
  keyed by qualified id — is frozen like a value, and that operation's index entry gains
  `frozen.keys` (the objects whose keys were frozen; written only where there is one) with `.*`
  standing for the key in every path beneath. A param that is a database sequence number (a
  refinement's id) is named in the state's `Setup.sequenceParams`: it freezes to 1, 2, … in that
  order, and so does an equal JSON number in an `id` or `…Id` member, listed under `frozen.numbers`
  (written only where there is one). `a ticket with a design` records the `qits work design` doors
  this way (qits-1174). **The `/work` operations are recorded** — `getWork`,
  `listWorkComments`, `listProjectWork`, `listWorkArchetypes`, `setWorkStatus`, `listWorkDossier`,
  `listWorkDossierAssets`, `dispatchWork` and the rest of the family. Until qits-976 each was a twin
  (`WORK_TWINS`) of an old operation recorded in the same state; the old operationIds
  (`getEntity`, `listEntityComments`, `listProjectEntities`, `listArchetypes`, `moveEntityStatus`,
  `listEpicDossierPages`, `listTicketDossierPages`, `listEpicDossierAssets`,
  `dispatchEntity`, `transitionEpic`, `transitionTicket`) went with their routes, and so did their
  golden-master files — a consumer pact still naming one is a pact against a route that answers
  404. An instant inside a longer string — an
  audit entry's `snapshot` is JSON held as text — is frozen in place and the string listed under
  `frozen.strings`. `startWorkRefinement` is recorded as its 409 in `a refined ticket` and as
  its 200 in `a ticket with a design`, where `ensureRefinementContainer` and `discardRefinement`
  are recorded on the same room (qits-1383; the room's id is the sequence param).
  <br>**The release-request family is recorded too** (qits-112, the landing app's release pages):
  every read of the detail page in each `RELEASE_REQUEST_DETAILS` state, each door it offers, and
  the project-wide list. Those states seed two real repositories through `contracts/SeededGit`,
  which commits at fixed times as a fixed person with the ambient git config shut out, so a fold,
  its commits and its diffs are the same shas on every run. Approve and the waiver are recorded
  where no release can start inside the call (CI not green, or a person still to approve). The
  release flow's shared fakes the states need (`FakeActiveBuilds`, `FakeReleaseDecisions`,
  `FakeDeploymentRequests`, `RecordingReleaseGitHost` per repository) are set by the state, never
  assumed.
  <br>**Each operation names the events its request published** (qits-3314, epic qits-3178):
  `"publishes": ["EntityCommented", "EntityTransitioned"]` on the operation's index entry — the
  sorted, distinct `QitsEvent.name()`s (the wire name a listener subscribes to) — and no key at all
  where it published none; `"publishesRecorded": true`, right after `provider`, says the index
  carries the key (`formatVersion` stays 1, both keys are additive). The recorder reads them off the
  eventstream kit's `PublishedEvents`, a `PublishObserver` the bus tells **before** its enabled
  check, so the bus stays dark in `%test`. **The window is exactly one request**: `start()` after
  `ProviderStates.setUp`, so nothing the state published counts, and `stop()` once the answer is
  read, before `cleanUp()`. What the request publishes before it answers is recorded — after its
  commit (`AFTER_SUCCESS` observers, an interposed synchronization) included; **an event published
  after the response returned — a background fold, a sweep, an executor's follow-up — is not
  recorded**, and no sleep may be added to catch one, so `publishes` is a lower bound on what the
  door leads to, never a claim that nothing else follows. The suite's announcer doubles still
  record and still keep the bus from the outbox, but every publish now reaches the bus's observers:
  the doubles that extend their adapter call `super.publish`, and the eight that implement a port
  instead (`releasehost/Recording*Announcer`, the domain test-jar's project and repository ones)
  are decorated by `bus/SuiteBusDecorators`, which hands the call on to an unmanaged copy of the
  shipped adapter wired with `ProjectSlugs.NONE`/`UserNames.NONE`. **Two doubles do not forward,
  on purpose**: `RefinementRoomChanged` (`RefinementRoomEvents`, a virtual thread after an
  `@ObservesAsync`, debounced hint) and `NamedAgentStateChanged` (`NamedAgentHost.observeLater`, a
  virtual thread) are only ever published off the request's thread, so they raced the response and
  leaked into the next interactions' windows — read doors included — and the index named them on
  some runs only; neither appears in any `publishes`. A new announcer whose double neither extends
  its adapter nor is decorated there publishes nothing the recording can see; one that publishes
  off-thread must not forward either.
  `GoldenMasterMachineryTest` pins the shape.
  <br>**The platform publishes it, from `release.yml`'s `contracts:` declaration** (epic qits-620;
  README "What a release publishes"): the jar `eu.wohlben.qits:qits-projects-golden-masters`, the
  npm package `@qits/projects-golden-masters` and the `@contracts/qits-projects` docs bundle, each
  package only when its content changed since the newest published version. Nothing in this
  repository packages or uploads it, and there is no `release:` slot: the java-service archetype
  builds, and qits-ci's composed postlude publishes. Keep anything that is not a golden master —
  poms, build output, READMEs — out of `golden-masters/`, because every file there ships in every
  package and any byte change publishes a new version.
- **`contracts/ConsumerPactVerificationTest` verifies every consumer's pact against this provider**
  (epic qits-546) — a `@QuarkusTest` on the default profile, one `@TestTemplate` invocation per
  interaction, over real HTTP at the test port as `ContractBearers.consumerCaller()` (plain pact-jvm
  `HttpTestTarget`; the Quarkiverse `quarkus-pact-provider` extension was passed over because its
  newest release is built against Quarkus 3.14.1, pins pact-jvm 4.6.17 against the consumers'
  4.6.21, and drags `quarkus-kotlin` into the test application). Five things are the rule:
  - **A consumer pact arrives as a pinned jar, never as a file in this tree.** Each consumer
    publishes `eu.wohlben.qits:<consumer-repo>-pacts-qits-projects-service` carrying
    `pacts/<consumer-repo>_qits-projects-service.json` (consumer and provider by repository name,
    e.g. `qits-landing-app-pacts-qits-projects-service` with
    `qits-landing-app_qits-projects-service.json`; qits-workspaces' jar still has the older
    `qits-workspaces-pacts-qits-projects` name); it is a test-scope dependency with its version in a
    root pom property, so qits-maintenance bumps it when the consumer releases a changed pact. Its
    PomParser keys a pin on the dependency's `groupId:artifactId` and records the version's
    location as `property:<name>` when the version is exactly one declared `${…}` — any property
    name works, no convention is read; what matters is a literal `<version>${prop}</version>` in
    `dependencyManagement` (a version-less dependency is no pin).
    `contracts/ClasspathPactLoader` reads every `pacts/*_qits-projects-service.json` on the test
    classpath, inside jars included; a pact under any other name is not loaded. **No pact on the
    classpath fails the run**; a new consumer is one more dependency, no code.
  - **Red means a consumer relies on an answer this provider no longer gives.** The failure names
    the consumer and the interaction (`captureWorkspace: getRepository`) and diffs the body. The fix
    is either to keep giving that answer, or to agree the change with that consumer and let its
    re-released pact arrive as a bump. Loosening this side is never the fix.
  - **Every `@State` is one line into `contracts/ProviderStates`** and returns its parameter map,
    which pact-jvm feeds the pact's `ProviderState` generators (`${repositoryId}` becomes the id this
    run created). pact-jvm cannot route every name to one generic handler, so a new state is a
    registry entry **plus** its one-line method here. A state a pact names that the registry does not
    answer for fails before pact-jvm runs, naming the state and the consumer. `PlatformStateReset`
    still truncates first — it is a before-each callback and pact-jvm sets states up in the
    before-test-execution phase — but no state relies on it.
  - **The request is sent as the consumer's caller sends it, and only the request is touched.**
    An interaction whose `qits-trigger.kind` is `ui` rides a person's session cookie, as a browser
    does and as `GoldenMasterRecordingTest` records (so a person's door — scheduling, a criterion's
    approval — answers as it does for them); a CLI command or a service schedule calls as the plain
    consumer caller. And `contracts/StateParamRequestBody` swaps a request-body string — value or
    member name — that is exactly a state param's pinned example, or exactly the golden masters'
    `"{name}"` placeholder, for what this run's `@State` returned: the `ProviderState` generator a
    JSON key cannot carry (`transitionWork`'s body is keyed by qualified id). No response, no
    matching rule and no interaction is touched.
  - **`comments.references` is not verified, and it is required.** Every interaction must carry
    `qits-call` and `qits-trigger`; one without them fails here, so a consumer that drops them is
    caught at the provider too.
  - **The gate runs it with no list to edit**: the archetype's QA verify is a plain `./mvnw verify`
    whose `-Dit.test` selects only `*IT`s, so a surefire `*Test` runs unselected.
- **The chain of pacts — the rule for the first provider state that depends on another service.**
  Every service is a provider and a consumer at once. When a state's answer here needs a call
  downstream, that call is mocked with **the downstream's golden masters, never a hand-written
  answer**. Such a state declares what it depends on in `golden-masters/index.json`'s `dependsOn` —
  `[{provider, state}]`, empty for every state today. A downstream state that does not exist yet is
  **added downstream, together with its golden master**, and released there first; it is never
  stubbed up here. **Only what some pact names is binding**: an answer no consumer's pact asks for
  stays free to change, and a state or field nobody names is not a contract. No code implements
  this yet; the first downstream-dependent state is what builds it, to this rule.
- **`mvn verify` passing does not mean the app starts.** Augmentation runs per `@QuarkusTest`
  regardless of packaging, so a missing `quarkus-maven-plugin` goal is invisible to the suite — it
  was in fact missed here once, an `<executions>` block under a `<build>` whose `<testResources>`
  came first, and only a boot caught it. `<packaging>quarkus</packaging>` is what closed that hole:
  it binds the goals to the lifecycle, and removing `<extensions>true</extensions>` now fails with
  "Unknown packaging: quarkus" rather than quietly building nothing. After touching
  `service/pom.xml`, still boot it and hit a route — and boot the **binary**, since a native-only
  failure is invisible to every JVM run:

      java --enable-native-access=ALL-UNNAMED -jar service/target/quarkus-app/quarkus-run.jar
      ./mvnw package -Dnative && ./service/target/qits-projects
- **`PackagedSurfaceIT` is one of the two tests that run against the artifact.** Every `@QuarkusTest`
  augments in the build JVM, with the whole classpath present and reflection unrestricted — a native
  image has none of those, and three real defects here were invisible to all of them and fatal to
  the binary (H2's `AUTO_SERVER` on a shipped datasource default, the missing `project-template/`
  resources, `RepositoryMetadata` unregistered for reflection). `mvn verify` runs it against the
  fast-jar, `-Dnative` against the binary. Its profile, `PackagedSurfaceWithMockIdp`, is the story
  group's profile on three databases of its own: the prod profile refuses an anonymous request, so
  it presents a person's bearer from the shared `MockIdp`, and it clears the mock's request log
  afterwards so `TokenValidationBootstrapIT` still sees its own process fetch no key before the
  first bearer. It launches a real process, so it reads main's
  `application.properties` and none of the test overrides: paths reach it through
  `quarkus.test.arg-line`, which is why the test resources carry that key. **The two databases
  cannot** — their urls name a port chosen at run time — so its `@TestProfile` hands the launched
  process both `QITS_RESOURCE_*` triples, the generic contract a deployment supplies, which leaves
  the jars' own `${…}` indirection under test rather than restating the datasource keys. Its
  embedded postgres reaches that profile through a **system property**, because a
  `QuarkusTestProfile` is instantiated in two classloaders and a static field is not shared between
  them.
- **`TokenValidationBootstrapIT` is the second, and it is the only place the OIDC tenant is ever
  ON.** The shipped tenant is gated —
  `quarkus.oidc.tenant-enabled=${qits.auth.machine.required:false}` — and every suite here leaves the
  gate shut, so the block this service deploys with (auth-server-url, the discovery document read
  from it and the JWKS it names, against a real listener; audience enforcement; the `groups` claim
  becoming roles) is exercised on the artifact nowhere else. In-JVM, `security/BearerJwksTest` and
  `security/BearerIssuerTest` turn the same discovery-on tenant on against `MockIdp`, and the latter
  holds the issuer pin: a bearer whose `iss` is not the issuer qits-idp's discovery document
  publishes is a 401 however well it is signed (qits-708; with discovery off and no `token.issuer`,
  as shipped before, quarkus-oidc checks no `iss` at all). No issuer is configured anywhere, and
  `ConsumerCallCoverageTest` refuses one. Its
  `@TestProfile` **extends `PackagedSurfaceIT.PackagedResources`** rather than copying it — what a
  launched qits-projects needs in order to boot is one answer — and adds only the gate, the mock
  idp's address, and the three darkening keys (otel, the eventstream bus, the self-seed). The far
  side is qits-service-mock's `MockIdp`, which serves a real JWKS for a generated keypair, mints
  tokens against it and **records what it answered**, so "the service read only the idp's discovery
  document while it was starting, and fetched the keys when the first bearer arrived" is an
  assertion on both halves and not an inference. **The story used to claim the opposite** — a boot-time fetch — and
  `quarkus.oidc.jwks.resolve-early=false` (2026-09-14, after a rollback) is what made it false; see
  the block in `application.properties` and `security/BearerJwksTest`.
  <br>It is also this repo's **first userflow**, and the one every other story class is ordered
  after — see **Userflows** below.
- **Anything read off the classpath by walking is a native-image question.** `ProjectTemplate` is
  the one such reader — it serves the three committed skeletons, `project-template/` (a wrapper's
  first commit), `repository-template/` (a blank component's) and `agent-config-template/` (a
  project's `qits-agent-config`'s) — and it handles three URI schemes:
  `file:` (tests), `jar:` (fast-jar) and `resource:` (native). Quarkus' own `ClassPathUtils.consumeAsPaths` handles the first two and
  rejects the third, which is how the binary came to fail every project creation while the suite was
  green. Anything new that enumerates a resource directory needs the same three, plus an entry in
  `quarkus.native.resources.includes` — a native image carries no resource it was not told about.
- **The sign-in terminal is the one thing a native build can break silently.** `ForeignPty`'s
  downcalls are the only native access in the process. `ForeignPtyTest` and `RemoteLoginSessionTest`
  drive real pseudo-terminals — including a prompt on `/dev/tty`, which is what git actually reads
  credentials from — and both are `@EnabledOnOs(OS.LINUX)`. `domain`'s surefire block passes
  `--enable-native-access=ALL-UNNAMED` for them; a JVM-mode `quarkus-run.jar` needs it on the
  command line, and the binary needs nothing.
- **Never let this process open a pts.** `ProcessBuilder`'s file redirects are opened by the
  *calling* process, not the child, and they carry no `O_NOCTTY` — so
  `redirectOutput(new File("/dev/pts/N"))` makes that terminal **this service's controlling
  terminal**, because the service is a session leader (PID 1 in its container, exec-form
  entrypoint). Closing the master then hangs *us* up, and Quarkus registers SIGHUP as a stop signal
  alongside TERM and INT: the container shut down gracefully with exit 129, three times, ~20-30s
  into every life somebody opened the sign-in dialog. The open belongs in the child
  (`RemoteLoginSessions.terminalProcess` wraps it in `sh -c 'exec 0<>"$0" …'`), where a
  non-session-leader doing it is harmless and `setsid --ctty` then claims the terminal deliberately
  for the child's own session. `RemoteLoginCttyTest` guards both halves — and note its symptom test
  has to relaunch under `setsid`, because a JVM that is not a session leader passes on the broken
  code too, which is exactly why the suite stayed green while production died. `HangupImmunity` is
  the backstop: SIGHUP is a WARN here, never a shutdown.
- **The test-profile budget rule: every distinct `@TestProfile` class is a whole app that is never
  unloaded.** Quarkus' `FacadeClassLoader` loads each test class into its profile's runtime class
  loader at discovery, and JUnit's discovery request holds those `Class` objects until the fork
  exits — so every app that has booted keeps its ~16k classes (~125 MB of metaspace, measured with
  `jcmd <pid> VM.classloader_stats`) for the rest of the run. That retained metaspace is the
  largest single term of the surefire fork's footprint (~1.2 GB of a ~2.7 GB RSS). A profile is
  keyed by its **class**, not its content: two classes returning the same overrides are two boots.
  So reuse an existing profile (`RepositoryCatalogueTest.DeployedPosture`,
  `workspacehost.NoWorkspacesContextProfile`) before writing one, and make a new one only for config
  no existing one can carry.
- **No background git from a test JVM.** The root pom sets `gc.auto=0`, `maintenance.auto=false`
  and `receive.autogc=false` through `GIT_CONFIG_COUNT` for surefire and failsafe. A detached auto
  gc/maintenance orphans itself, and in a qits-ci step the container's PID 1 is the ci-daemon, which
  reaps nothing: every orphan stays a zombie holding a pid until the step ends. The step runs with
  `--pids-limit 4096` (and 6g memory, the runner's `stepMemoryLimit`), and qits-965's gate counted
  3822 `git` zombies at the limit — `OutOfMemoryError: unable to create native thread`, with the
  step's memory at 2.2 of 6 GB. Memory was never the constraint. The env does not reach the far
  side of a push or fetch over a local path — git starts receive-pack/upload-pack with
  `GIT_CONFIG_COUNT` unset — so the pom also sets `GIT_TEMPLATE_DIR` to `.config/git-template/`,
  whose `config` carries the same switches into every repository a test creates (qits-1284: a full
  verify under the step image's git had climbed back to 3.9k zombies, nearly all of them receive-pack's; with the
  template it leaves ~20). A test that builds a repository some other way than `git init`/`clone`
  (copying a committed bare, say) and then pushes into it gets no template, so give it the config.
- A `Failed to start quarkus` / `Port already bound: 8081` failure is the known flake
  (`migration-plan.md` §9 item 14) — `@QuarkusTest` restarts racing for the test port. Re-run first.
- `GitFixtures.path("<name>.git")` is how a test gets a git origin to clone. It returns the
  committed bare fixtures (`submodule-*.git`) as they are and builds the derived ones
  (`testing-repo.git`, `demo-demo.git`, `qits-qits.git`) on first use. Never reintroduce the
  monorepo's `derive-fixture-bares` antrun step: it needs submodules a fresh clone has not got.
- `domain/src/test/java/…/testsupport/` holds the port implementations the suite runs against —
  `InMemoryProcessRegistry` (the monorepo's technical-process framework, vendored) and
  `RecordingWorkspaceLifecycle`. They are **test scope only**; nothing under `src/main` references
  them, and the published jars ship no implementation of any port. `service`'s suite reuses them
  through domain's test-jar rather than carrying a second copy. A fake for a port whose method
  **returns a result** must be `@Alternative @Priority` (`RecordingProjectDomainRegistrar`): a
  second implementation of the port would leave the caller reporting whichever the container hands
  it first. `ProjectDomainRegistrar` has no implementation under `src/main` today — the registrar in
  `notify/` went with qits-platform-dns — so the fake stands alone and the annotations are kept as
  the rule rather than repaired away. A recording fake for a `void` port does not need this, which is
  why the older two do not have it.
- Where a monorepo assertion queried another context's table, it is re-expressed against the seam —
  "did this context ask?" rather than "did the other context's row appear". `RecordingWorkspaceLifecycle`
  exists for exactly that.
- Integration tests (`*IT`) run in every `mvn verify`. None needs docker. `ProjectAgentDaemonPinIT`
  reads qits-artifacts, so a local run needs `QITS_TOKEN` (the bearer your Maven settings send).

## Userflows

`service/src/test/java/eu/wohlben/qits/projects/stories/` is this repository's **user-story
catalogue**. Each `@UserStory` method is a browserless walk (an `Interactions` parameter and no
`Flow`, so the transitive Playwright launches nothing) that emits
`service/target/userstories/<category>/<story>/` — a `userflow.json` sidecar, a markdown rendering
and a self-contained HTML page carrying the story's **network diagram**. The framework is
`qits-userflows`, test scope, pinned on its own `qits.userflows.version` because it is released out
of `components/qits-userflows/qits-userflows-javalib` and not out of the integrations reactor.

**Every story is a `@QuarkusIntegrationTest` against the packaged artifact, and that is not a
preference.** Inside a `@QuarkusTest` the OIDC tenant is off and every caller is one the suite
names (`@TestSecurity`, `ContractBearers.caller`) — it used to be the `%test` dev user holding all
four platform roles, so *every door was open to a plain `given()`* — and a route assertion proves
nothing about what deploys. A launched artifact runs in `NORMAL` mode with the tenant on, where only
a validated bearer is a caller, which is the first moment `qits:admin` and `qits:system` mean
different things for a real token. That is why `stories/refusals/` exists and why
its three stories cannot move into the surefire suite.

**One `@TestProfile` across every story class** — `TokenValidationBootstrapIT.PackagedWithMockIdp` —
so the whole catalogue runs against **one** launched process and one embedded postgres. A second
profile is a second boot and a second minute; every shared seam belongs in that one profile.

**Class order is load-bearing, and it is FQCN-alphabetical within the profile group.** The JWKS is
fetched by the **first bearer** of the run (never at boot — see `TokenValidationBootstrapIT`), so
only the story that presents that bearer can assert either half of it, and a cumulative capture
source is attributed by a cursor, so the fetch lands in whichever story drains after it was
recorded. Hence `…projects.api.TokenValidationBootstrapIT` (`api` sorts before `stories`) owns the
first bearer and the one fetch that follows it, and the
packages under `stories/` are named so that alphabetical order **is** the intended order:
`catalogue` → `planning` → `refusals` → `review`, with the read-only review last because it reads
what the first two put there. Each story also declares `@UserflowRunsAfter` for the same order, so a
later package rename cannot silently reshuffle the diagrams. Every class is nonetheless runnable on
its own (`-Dit.test=EpicPlanningIT`), because the fixture and both far-side floors are per-JVM
idempotent rather than per-order — see below.

**The diagram is observed, never narrated.** `Interactions` records notes; nothing draws an edge by
hand. Three taps feed `NetworkCapture` and there is no fourth:

| tap | what it draws | where it lives |
| --- | --- | --- |
| `NetworkTaps.restAssured("qits-projects")` | `<actor> -> qits-projects`, one edge per request a story makes, labelled `METHOD <scrubbed path> -> <status>` | the framework ships it; installed from each story class's `@BeforeAll`, idempotent per service |
| `MockIdp.recordedRequests()` | `qits-projects -> qits-platform-idp` — the boot's discovery read and the JWKS fetch the first bearer drives | registered as a cumulative `NetworkCapture.source` in `TokenValidationBootstrapIT` |
| `GitHostFixture`'s access log | `qits-projects -> qits-githost` — the lifecycle `PUT`/`GET`, the smart-HTTP advertisement and pack, and the mirror fetches | `stories/support/StoryGitHost` |

The local `StoryNetworkFilter` this repo carried beside the IT is **deleted**: the framework ships
that tap now (`qits-userflows` 2026.829.201516), and a per-repo copy is exactly the thing that goes
out of step. The tap's default skip is any path with a `/q/` segment, which is right here —
`quarkus.http.non-application-root-path` is `/projects/q`, so the readiness probe is out of every
diagram and no route this service owns is.

**The launched process needs a git-host credential, and that is a real finding rather than test
plumbing.** `HttpGitHostRepositories` fails **closed**: every lifecycle call asks `IdpGitHostBearer`
for a machine token and throws `No machine bearer is available for qits-githost` rather than sending
one unauthenticated. Outside a deployment carrying the deployer's `idp:client` resource,
`quarkus.oidc-client.qits.client-enabled` is `true` (NORMAL mode has no `%dev`/`%test` override) but
`quarkus.oidc-client.qits.credentials.secret` is empty — the one named client every outbound identity
this service has (epic qits-540 dossier, 'Plan (as of 2026-09-13)', C4) — so a packaged process with
no idp configured still **cannot create a repository at all** — the token fetch against the derived
`dev-qits-idp` default fails rather than the client refusing outright — which is correct in
production and is why `PackagedWithMockIdp` now points that named client at the same `MockIdp` and
stubs `POST /idp/token` on it.

**One route is excluded from every diagram, and it is the cached-read exclusion.** That token fetch
is `client_credentials`, cached by quarkus-oidc-client for the token's whole hour, so it happens
exactly **once per run** — whichever story publishes first would draw an arrow the identical story
would not draw if it ran second, and the `networkHash` would move with nothing having changed. The
source filters `/idp/token` out and the dependency is stated here instead. The `GET /idp/jwks` fetch
stays: it happens once too — driven by the run's first bearer, which the first story presents — but
the story it lands in is *about* it.

**The git-host tap is a file, and it has a floor.** `GitHostFixture` appends one
`METHOD URI STATUS` line per answered request to `target/it-git-host-fixture-access.log` — outside
the bare root, which `start()` wipes — because the caller is a packaged process on the far side of a
socket and a `QuarkusTestResourceLifecycleManager` and a story method need not share a classloader.
`StoryGitHost.install()` takes the current end of that file as its floor, and the supplier it
registers is **cumulative and prefix-stable**: it returns every edge harvested so far, in arrival
order, so a later story's slice can never shift an earlier one's. It excludes no line on merit —
unlike qits-ci-service's namesake, which drops a cached listing — because the one throttled read this
service makes is handled at the other end instead, by the story waiting the window out (see below).

**Fixture setup must be invisible to both taps.** `stories/support/StoryPlatform` builds the one
shared project and component with a plain `java.net.http.HttpClient` — the RestAssured tap is
JVM-global once installed, so a fixture built through `given()` would draw arrows nobody walked —
and it seeds the bootstrap's already-existing bare straight onto the fixture's disk with
`git init --bare`, a plane neither tap can see. Its git-host traffic is bounded by **order**
instead: `provision()` runs before `StoryGitHost.install()`, and install is what takes the floor.

**Both of those go in `@BeforeEach`, not `@BeforeAll`.** `RestAssured.port` is set by the Quarkus
integration-test extension's *beforeEach* callback and cleared back to `-1` in afterEach, so a
`@BeforeAll` that builds a URL from it produces `http://localhost:-1`. Both calls are idempotent per
JVM, so the fixture is built once, before the first story of whichever class runs first.

**What the stories claim, and where the negatives are.** A presence check cannot say "and nothing
else happened", which is most of what is worth knowing about this service:

| category | story | the claim only a negative can make |
| --- | --- | --- |
| `authentication` | boot reads only the idp's discovery document and the first bearer fetches the keys; a stranger's token refused | the ready probe is answered with **no** `/idp/jwks` request recorded — the listener does not wait on another service |
| `authorization` | a browser session at the two `qits:system` doors; a machine bearer at the planning surface; an anonymous caller | `assertNoEdgesTo(qits-githost)` — a refusal is decided at the door, so no work is done for a caller about to be refused |
| `catalogue` | a project created and its wrapper published; a component joined; the bootstrap's adoption | `assertEdgeCount(3)` on the adoption — it asks the git host **once** and clones, pushes and mirrors nothing |
| `planning` | a plan proposed and frozen; a task marked implemented | `assertOnlyEdgesFrom(<one person>)` — the whole planning surface is rows in this service's own `epics` database |
| `operations` | an operator reviews the catalogue; opening a project's components | `assertEdgeCount(5)` on the reads — the overview, the single repository and the epics reach nothing, and the two reads that are not free each refresh a wrapper's mirror from the git host, because membership is a file rather than a column: the component list, and since qits-1695 the flat catalogue, which carries `declared` |

That last pair is the finding worth carrying: **`GET /projects/{id}/repositories` is a git fetch.**
It joins the project's rows to the wrapper's `.gitmodules`, which lives in a repository, so
`WrapperReconcileService.view` → `WrapperSubmoduleWriter.readGitmodules` → `RepoMirror.refresh` →
`git fetch` against the git host. It is throttled — `RepoMirror.refresh()` trusts a mirror fetched
inside `qits.projects.git.mirror-freshness-ms` (5s) — so it is *at most* one fetch per wrapper per
window, not one per request. That throttle is also why the story has to **wait the window out**
before its read (`StoryPlatform.awaitMirrorFreshnessLapse`): without it, whether the arrow appears
depends on how long the neighbouring story took, which is a `networkHash` that never settles.
Anything that puts this route behind a poll faster than the window is polling the git host.

**The flat catalogue `GET /repositories` is a git fetch too, since qits-1695** made it carry
`declared`: `RepositoryService.listCoordinates` asks `WrapperReconcileService.view` once per project,
the same path. So every story that reads it waits the window out first and asserts the fetch —
`CatalogueReviewIT`'s reads and `AccessRefusalIT`'s machine story (qits-1729). Without the wait the
arrow came and went with the neighbour's timing, and `AccessRefusalIT` failed release gates at random.

**`PackagedWithMockIdp` turns the git-host name reconcile timer off**
(`qits.projects.githost-names.reconcile-every=off`), as `%dev`/`%test` do. It is NORMAL mode, so the
timer would otherwise run 30s after boot and every 5m. No story causes its `PUT /git/{id}/names`, so
a pass landing in a story's window is an arrow nobody drew, and the 7s waits above made that likely
(qits-1729). Adoption's names PUT is synchronous and still drawn.

**Running them:**

    ./mvnw -pl service -am verify \
      -Dtest=SKIPNONE -Dsurefire.failIfNoSpecifiedTests=false

`-Dtest=SKIPNONE` keeps the unit suite out of an IT-only run (run it separately before committing).
Every `*IT` runs; there is no allow-list. The QA phase composed from the wrapper's
`release-archetypes/java-service.yml` runs the same verify with no `-Dit.test`, so the pom decides,
and publishes the bundle as the docs site `@userflows/qits-projects` — the site being spelled out in
`.config/qits/release.yml`, because it is not this repository's name. A new story class runs from
the commit that adds it.

**One IT is not a story: `agenthost/ProjectAgentDaemonPinIT`** is the gate that proves this repository's image pin —
`qits/project-agent`, which a project's agent container runs. It downloads the daemon at exactly the
version its pinned protocol dependency names (`ProjectAgentImage.VERSION` — the same string as the
image tag), runs it as a process against a stand-in host, round-trips a command over the real
control-socket protocol, asserts the version and the capability floor, and tears it down. A daemon
bump that breaks the wire therefore fails this repository's own release request instead of the next
live agent container. It derives the artifacts origin by cutting the Maven repository address at
`/artifacts/`: `QITS_MAVEN_REPOSITORY_URL` in a CI step, else the `qits.maven.repository.url` system
property the root pom passes to failsafe. With no origin it fails; it never skips. Unlike the other
ITs it boots **no** Quarkus application — plain
JUnit 5, no `@TestProfile` — deliberately, because nothing in its assertion needs the app and a
second profile is a second whole qits-projects at ~125 MB of retained metaspace inside a 4g step
container. Its refinement twin, `RefinementDaemonPinIT`, went with the refinement containers
(qits-1316).

## What is deliberately absent

Grep for `SEAM (migration-plan.md` to find every place this repo cut something rather than carrying
it. Each one names what was removed and where it belongs. Do not "restore" any of them here — they
are another context's code, and the monorepo still has every line.

**The metadata sidecar is gone, not migrated.** `MetadataService`, `RepositoryDiscoveryService` and
`RepositoryMetadata` used to write `<data-dir>/<repoId>/metadata/repository.json` beside every bare
origin and restore a row's `url`/`archetype` from it at every boot. `url` and `archetype` are
columns on `Repository`, in this service's own database, in the same transaction that writes them —
the sidecar could only ever undo a row change, which is why `attachBackupRemote` and
`ProjectService.adoptWrapperRepository`'s promotion arm used to have to rewrite it. Decoupling from
the shared `qits-repositories` volume (projects-volume-decoupling-plan.md §1.4, BQ) removed the one
scenario the sidecar served ("database wiped, volume kept") along with the volume itself. Do not
bring any of the three back.
