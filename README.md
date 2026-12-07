# qits-projects-service

The **project, repository and planning** context of [qits](https://github.com/QuicklyIterateTheSoftware),
extracted from the monorepo with its history (see `migration-plan.md` §3.1 there).

## What it owns

A **project is its wrapper repository.** It starts as a single repository and grows into a
polyrepository, and the wrapper's `.gitmodules` is the project's configuration: every component is a
submodule under `components/<component>/`, its own name saying the role it plays, and a repository
the wrapper does not name is not part of the project — the reconcile reports such a row `UNDECLARED` and the listing marks it
`declared: false`, but nothing deletes it on its own, because deleting a repository now deletes it on
the git host too. Importing a wrapper url restores the whole project. Submodule urls are
**relative** (`../<name>.git`), so the same wrapper resolves its siblings at a forge and on this
platform's name-addressed git route with nothing to rewrite in between.

Its repositories are the parts of that one app — services, daemons, libraries, frontends — curated
by one maintainer, not an aggregation of arbitrary third-party repos. That framing is load-bearing
wherever this code treats a name collision as the maintainer's own choice, or `origin` as a backup
rather than an authority.

Concretely:

| | |
|---|---|
| `Project` | the aggregate root: name, an immutable and **unique** git-safe `slug`, its repositories |
| `Repository` | a git remote as an entity — a private mirror under `qits.projects.data-dir`, cloned/pulled/pushed/synced host-side against the git host and the row's own backup remote |
| `repository_name` | addressable `(project, name) → repository` aliases, which is what makes a committed relative submodule url (`../<name>.git`) resolve natively |
| the wrapper | every project owns exactly one `PROJECT`-archetype repository named `<slug>-<slug>`, seeded from `project-template/` |
| the project's domain | a `{domain, type, value}` dns record embedded on `Project` — required when a project is created, offered to a nameserver through a port nothing implements today, and a **declared placeholder**: when a service owns domain configuration the embeddable and its three columns go (`ProjectDnsRecord`, `main-environment-plan.md` §1) |
| `.qits-config.yml` | ingestion of the repository's own committed configuration, degrading loudly and never blocking |
| remote-login | an interactive PTY sign-in against a repository's backup remote, so a push can prompt for credentials — a `java.lang.foreign` pseudo-terminal (`ForeignPty`) with git launched onto it by `setsid --ctty`, which is the one thing this service needs from the host besides git itself |
| `front_desk` | a project's front desk — its agent container running the `project.work` session — run under a DESK lease on an execution target qits-system grants (`lease_id`, `target_id`; epic qits-1481), a desk a retired front-desk runner held adopted from `legacy_placement`; desired by the project's `front_desk.lifecycle` (`ALWAYS_ON` or `ON_DEMAND`) and by demand, and authenticated with its lease's own `qits_tok_`. The env a desk is composed with is the table in `CLAUDE.md` § "Front desks" |
| `entities/` | the planning module — epics → features → tasks, tickets → comments, and one audit log over both, on its own datasource, depending on nothing else here |

## What it deliberately does NOT own

Anything workspace-shaped: the `Workspace` entity, containers, in-container file access, framework
detection, prompt drafts, workspace history. That is
[qits-workspaces-service](https://github.com/QuicklyIterateTheSoftware/qits-workspaces-service).
Anything that runs *inside* a workspace container — commands, terminals, agents — is
[qits-workspace-daemon](https://github.com/QuicklyIterateTheSoftware/qits-workspace-daemon). The git
smart-HTTP host that serves these bare origins over the wire is
[qits-githost-service](https://github.com/QuicklyIterateTheSoftware/qits-githost-service).

## Layout

    domain/   the aggregate, persistence, control, and the ports out (a library jar, no JAX-RS)
    entities/ the planning module, own datasource + own Flyway lineage, no dependency on domain
    service/  the REST + websocket boundary over both — THE APPLICATION
    golden-masters/ the provider golden masters (JSON only), written by service's recorder test

`service/` carries `<packaging>quarkus</packaging>` and produces a process, as a JVM fast-jar or as
a native binary:

    ./mvnw verify
    java --enable-native-access=ALL-UNNAMED -jar service/target/quarkus-app/quarkus-run.jar   # :8080

    ./mvnw package -Dnative
    ./service/target/qits-projects                        # same routes, ~60ms to listening

**Native is the shipping form.** `.sdkmanrc` names a GraalVM (`25.0.2-graalce`) so `sdk env` alone
is enough toolchain — the build wants a `native-image` on `GRAALVM_HOME`, `JAVA_HOME` or `PATH`, and
if it finds none it does not fail, it quietly falls back to pulling a 1.8 GB Mandrel image and
running the compile under docker. That fallback still works and is what CI without a GraalVM gets;
it is just not the intended path, and it is worth recognising by name when a compile that normally
takes about a minute starts downloading a container image.

The `--enable-native-access` flag on the JVM line is for the sign-in terminal: it allocates a real
PTY through `java.lang.foreign`, and a runner jar cannot add its own JVM flags. The native binary
needs nothing — it resolved native access at build time.

**This service serves no web UI** — the platform's one UI is qits-landing-app, so the root of its
own host answers 404 — and every surface keeps the segment `/projects`:

| | |
|---|---|
| `/projects/api/…` | the REST surface (`quarkus.rest.path`) |
| `/projects/api/projects/{projectId}/repositories/by-name/{repoName}` | `(project, name) → repositoryId`, what the git host resolves its name-addressed route `/git/<projectId>/<repoName>` through. Requires `qits:system` — the only route the git host calls, now that the post-receive intake has become a domain event |
| `/projects/api/pins` | the images a container launch by this process would pull — `{generatedAt, pins:[{image, version, launches}]}`, one row per configured pair (`agent`, `refinement`), the image registry-relative and a blank version omitted. A pin source for qits-artifacts' registry GC, read by qits-platform-orchestrator; `qits:admin` \| `qits:system`. It answers the **effective** version — what this process resolved at boot — where qits-configuration answers the configured one, and the two differ until this service is deployed again; a launch pulls cold, so the lagging value is the one the GC must keep. Read from the container factories themselves, dialling nobody — the agent row's version is the pom pin `eu.wohlben.qits:qits-projects-daemon-protocol` carries into the process, the refinement row's is still a configuration key |
| `POST /projects/api/gc/tags` | the GC's `tags.sweep`, called by qits-platform-orchestrator with `{dryRun, pins:{deployments, ciDaemon, dependencies, workspaceLaunches, projectLaunches}}` — each member the verbatim answer of that source's pins door, any other member ignored; `qits:admin` \| `qits:system`. Deletes old calver release tags on the git host and on every backup twin and answers `{dryRun, repositories, examined, deleted:[{repository, tag, host, twin}], kept:{newest, pinnedVersion, gitlink, inFlight, young}, errors}`. A missing or non-document pin member is a 400 that judges nothing. See "The backup twin" |
| `/projects/api/repositories/{repoId}/remote-login` | the sign-in websocket — a literal `@WebSocket` path, which does **not** follow `quarkus.rest.path` |
| `/projects/q/openapi`, `/projects/q/swagger-ui` | the API document and its UI (`quarkus.http.non-application-root-path`) |

The edge path-routes `/projects/*` here from **every** vhost, verbatim and with no rewriting, so a
same-origin API call works from any application's host.

This service serves no MCP server (qits-1174). Agents reach it through the central `qits` MCP server
(qits-platform-access-mcp-service), which calls the REST doors with the agent's own bearer.

It was extracted as a library jar, on the reasoning that packaging it would need an auth variant, a
web UI and a main class. All three have lapsed: authentication terminates at `qits-gateway` and this
service reads a header, Quarkus supplies the main class, and the platform's one UI is
qits-landing-app, so this process serves none.

Coordinates are namespaced (`eu.wohlben.qits:qits-projects-*`) because the directories are the
generic `domain`/`service`/`entities` and installing `eu.wohlben:domain` would clobber the monorepo jar
in the shared `~/.m2` every workspace container mounts.

## The ports out

This jar depends on no other qits context. Everything it needs from one is an interface declared in
`domain/…/projects/control/` and implemented by the application that assembles the jars. All are
injected as `Instance<T>` and **all are optional** — absent is a supported, documented configuration,
because a deployment that serves repositories, the git host and epics without ever provisioning a
container is a real one.

| Port | Implemented by | Absent behaviour |
|---|---|---|
| `WorkspaceLookup` | qits-workspaces | no branch is workspace-backed: commit logs compare against the repository's main branch, the branch list reports nothing cleanupable, the "branch has child workspaces" delete guard stands down |
| `WorkspaceLifecycle` | qits-workspaces | a cloned repository gets no default workspace; deleting one removes its origin, rows and aliases but reaps no containers or volumes — there are none |
| `ReleasedBranchWorkspaces` | qits-workspaces (`workspacehost/HttpReleasedBranchWorkspaces` is the shipped adapter) | the agents that own a released branch — or whose work item reached VERIFIED with nothing left to release (qits-1218) — are never marked OBSOLETE, so they are never cleaned up and keep their worktrees and credentials until somebody discards them by hand |
| `WorkspaceAgentDispatch` | qits-workspaces (`workspacehost/HttpWorkspaceAgentDispatch` is the shipped adapter) | neither a ticket nor an epic can be handed to an agent: `POST /projects/api/work/{qualifiedId}/dispatch` answers **503** naming what is missing, and the row is left exactly as it was — the ticket keeps its thread unstamped and the epic stays `REPORTED`. The one port here whose absence a caller sees, because a dispatch is a request somebody is waiting on rather than a fact announced afterwards |
| `WorkspaceAgentTurns` | qits-workspaces (`workspacehost/HttpWorkspaceAgentTurns` is the shipped adapter) | nothing is ever said to a work item's agent, so a ticket's next phase starts when somebody presses Dispatch instead of at the transition that ended the last one. Nothing is stranded: the status moved, the thread is stamped and the agent is still there — this port is a hand-off, never a transition, which is why absent is one WARN and no failure anywhere |
| `WorkspaceAgentEntities` | qits-workspaces (`workspacehost/HttpWorkspaceAgentEntities` is the shipped adapter) | an agent's sessions are never told their ticket's or epic's title, status or block flag after the dispatch, so their names — `<status square> <id> <title>`, the square pale while blocked — keep what the dispatch seeded (qits-614, qits-617). The entity is written, said on the thread and shown on every board regardless — this port renames a session and nothing else, which is why absent, unreachable and a 404 from a qits-workspaces older than both the `/entity` and the `/blocked` door are all one WARN and no failure anywhere |
| `WorkspaceAgentLookup` | qits-workspaces (`workspacehost/HttpWorkspaceAgentLookup` is the shipped adapter) | an agent's comment names no work item of its author (`authorAgentOf` is null), so the thread shows the agent id alone (qits-1448). The comment is written and authored by the agent regardless, which is why absent, unreachable and an unknown agent are all an empty answer and no failure anywhere |
| `UnattendedGateTickets` | this deployable's own entities module (`entitieshost/TicketUnattendedGateTickets` is the shipped adapter) | a red gate on a release request **nobody is waiting on** — a maintenance bump's — is written on the request and logged, and nothing puts it in front of a person; the repository stops moving until somebody notices, which is what this platform did until 2026-09-10 |
| `TechnicalProcessRegistry` (+ `TechnicalProcess`, `RepoProcessLease`, `RepoReservation`, `TechnicalProcessFrame`) | qits-workspace-daemon | pull/push/sync still run, on the same worker thread, against the same origins — unnarrated, returning a null process id, with no single-flight guard |
| `ProjectDomainRegistrar` | **nothing, today** — qits-platform-dns implemented it and was removed from the platform | a created project's domain is stored and registered nowhere, which is what a project whose dns lives at a registrar's control panel wants — and is the state every deployment is in |
| `CommandOutputSink` | the service module's websocket | — (an SPI this context calls, not one it looks up) |

**What a dispatched agent may push.** A ticket or epic dispatch names the agent's wrapper branch,
`ticket/<qualified id>` or `epic/<qualified id>` (`entities/control/WorkBranches`, qits-1152), and
qits-workspaces derives the agent's refs from it: `refs/heads/<branch>` and
`refs/heads/<branch>-*`, the second for the branches the agent names in submodules. This service's
own idp commissions state refs too: an
front desk's token states `gitRefs: []` (it pushes nothing), and a refinement container states
`gitRefs: ["refs/heads/refining/<epicSlug>"]`, the one branch it pushes. If the idp refuses a stated
list (400), this service never commissions without `gitRefs`: a refinement is commissioned again
with `gitRefs: []`, and an ERROR names the context and the idp's reason. See AGENTS.md, "Git refs an
agent may push".

`ProjectDomainRegistrar` is the hook where a project's domain would be registered in DNS, and
**nothing implements it right now**: qits-platform-dns was the implementation and the platform no
longer runs it, so dns records are configured by hand at the external provider. The port stays as the
documented place a replacement plugs into, and the two behaviours to expect until one does:

- **Creation registers nothing, silently.** The hook is **fire-and-forget** — `ProjectService.create`
  calls it after its transaction commits and swallows every failure, because a project must never
  fail to exist because a sibling service was down — so with no implementation the loop simply runs
  zero times. The record is stored on the project either way.
- **`POST /projects/api/projects/{projectId}/reconcile` answers `FAILED`**, saying no registrar is
  wired, rather than a cheerful `REGISTERED`. The endpoint stays: it re-asserts the record
  **synchronously** through the same port and reports the outcome
  (`REGISTERED`/`NO_MATCHING_ZONE`/`NOT_CONFIGURED`/`FAILED`), which is what makes it the remedy the
  moment an implementation exists (`ProjectReconcileService`, `main-environment-plan.md` §5). A
  project storing no record at all still answers `NOT_CONFIGURED`.

**A project no longer announces a deployment environment.** It used to `POST /cd/api/environments`
per project, through a `ProjectEnvironmentNotifier` port. qits-cd owns environments now: they are
deliberate tiers (`dev`, and later `preprod`/`prod`) created over qits-cd's own REST surface, one per
tier and not one per project. Nothing here creates, names or reconciles one.

Reached the other way: qits-workspaces-service's `RepositoryLookup` and `RepositoryAddressResolver`,
and qits-githost-service's `githost.RepositoryNameResolver`, are ports **those** repos declare and
this one satisfies. This jar does not implement them — the assembling application does, by adapting
`RepositoryRepository` / `RepositoryNameRepository` (which live here) to their interfaces, or, for
a service that runs apart, by calling the by-name route in the table above. Note the name collision:
qits-githost-service's `githost.RepositoryNameResolver` (a port) and this context's
`control.RepositoryNameResolver` (the alias resolver) are unrelated types.

## The startup self-seed

A packaged run reconciles a `qits` project (slug `qits`) on every boot — `StartupSelfSeed` gates it to `LaunchMode.NORMAL`, `SelfSeedService`
is the reconcile. It is additive and per-item idempotent: nothing is deleted, nothing already there
is modified, and one failing item never denies the rest.

The in-code manifest is **one entry**: the wrapper repository (`qits-qits`), which is the one thing
the wrapper's own `.gitmodules` cannot name. Everything else comes from it — the project is created
from the wrapper url so its `.gitmodules` actually arrives, and `WrapperReconcileService` then
registers one repository per entry. The entry is also re-asserted onto its row on every boot, which
is how a wrapper pointed at the wrong forge namespace healed itself.

It used to carry a second, hand-maintained list naming every platform repository the git host serves
with its archetype spelled out beside it. That list is gone. The superproject's own `.gitmodules` is
that list, it is committed where the repositories live, and a repository joins qits by being added
to the wrapper rather than to a Java file that has to be deployed to take effect.

Adoption is still how the platform's own repositories get their rows, and it takes **two
coordinates**: the storage id the git host already holds the bare under, and the addressable name.
Those repositories reach the git host without passing through this service — the bootstrap creates
the bare and records its id — and then accumulate pushes, ci runs and deployments while no
`Repository` row names them. The row therefore keeps the host's id rather than minting a new one (a
fresh id would be attached to nothing), and registers the name in `repository_name`, which is the
only thing that resolves `/git/<projectId>/<name>`.
`RepositoryService.adoptExistingOrigin` is the seam, and its javadoc carries what it deliberately
does not do — no clone, no `origin` remote (so pull and push are not wired for an adopted
repository), no workspace. A wrapper entry with no origin on this host and no reachable backend is
skipped, with a warning, on every boot until the day that origin appears.

Two keys, both defaulted so a deployed platform sets neither:

    qits.startup-seed.enabled=true                 # the kill switch — off, the seed does not run at all
    qits.startup-seed.reconcile-repositories=true  # off, the seed stops after the project and its wrapper
    qits.startup-seed.wrapper-url=                 # redirect the wrapper clone source (a mirror, a fork, a fixture)
    qits.startup-seed.dns-domain=                  # all three or none — the domain the seeded project resolves through
    qits.startup-seed.dns-type=
    qits.startup-seed.dns-value=

**`reconcile-repositories` is for a first bootstrap and nothing else** (env
`QITS_STARTUP_SEED_RECONCILE_REPOSITORIES`). At seed time the git host is empty and the bares are
keyed by **minted storage ids**, so the adopt arm's `GET /git/<name>` can never match and every
wrapper entry would fall through to the clone arm — mirroring all of qits in from GitHub before the
bootstrap has seeded a single bare. Off, the seed creates the project and its wrapper origin exactly
as always and stops there; the bootstrap then adopts the repositories itself, and the next boot's
reconcile matches every entry by its alias.

## The backup twin

Every repository this platform serves has a **forge twin**: the GitHub repository its project's
wrapper implies. `Repository.url` is that twin's address and has never been anything else — the
platform clones through its own git host, always, so nothing has ever cloned from this column.
`RepositoryDto` says `backupUrl` now; `url` is the same value under its old, misleading name and
goes next release.

The address is **derived, not configured**: the wrapper's own forge url folded with the component's
`../<name>.git`, which is by construction the sibling a clone of the superproject resolves. The
reconcile applies that on every run, so a row with a stale twin or none at all is corrected
(`SYNC_TARGET_UPDATED`), and a derivation that would point back at a qits git host is refused with a
warning rather than written — a repository cannot be its own backup.

Two triggers keep the twin current, and they are not redundant:

| | |
|---|---|
| the git host's SCM events | `SCMPublishCommit`, `SCMPublishTag`, `SCMDeleteBranch` and `SCMDeleteTag` on the platform bus, consumed **durably** by `bus/ScmBackupTriggerListener`, so the twin is current within seconds of real work and a push that landed while this service was restarting is caught up rather than lost. All four map to one backup of the repository they name — a deletion and a tag change the refs a twin should hold exactly as a commit does, which the old HTTP hook never told us. A ref moved through one of the git host's write doors (the release flow's folds, version commits, tags and branch deletions) is announced like a push and backed up the same way. Debounced per repository, because one `git push` is several events |
| the hourly sweep | `ScheduledBackupSweep`, packaged runs only. The safety net for what no event can announce: a forge that was down for a minute, a credential that expired between pushes, a backup that failed for its own reasons |
| `POST /projects/api/repositories/{repoId}/backup-sync` | ask for one now — the button beside a red status. 202, debounced like the rest |
| `POST /projects/api/projects/{projectId}/repositories/backup-sync` | ask for all of them now, `{scheduled: <n>}` — what you press after a sign-in |

Every attempt, whichever trigger made it, is recorded on the row and surfaced as `RepositoryDto`'s
`lastBackup: {outcome, at, detail}` — absent meaning never attempted, which is deliberately not the
same as failing. The outcome is one of `SUCCEEDED`, `AUTH_REQUIRED`, `UNREACHABLE`, `FAILED`,
because those four ask different things of a person: a credential wall is a sign-in away, an
unreachable forge usually fixes itself, and the rest is worth reading `detail` for. A success clears
`detail`.

**`AUTH_REQUIRED` is fixed in the browser, once.** The sign-in terminal
(`/projects/api/repositories/{repoId}/remote-login`) runs an interactive `git push` in a host-side
PTY; git prompts, and on success `git credential-store` writes the shared file at
`qits.repositories.credentials-file`. That store is keyed by host, not by repository, and every
remote git verb here goes through it — so one sign-in against a forge restores the backups of every
repository on it.

Both go through `BackupPushService`, which swallows every failure — there is no caller left to hand
one to — and logs an auth wall by name through the same classifier the sign-in terminal uses. The
drift a failed backup leaves is what `syncStatus` already reports on the repository's own screen.

    qits.projects.backup.enabled=true     # the kill switch, honoured by BOTH triggers
    qits.projects.backup.interval=1h      # how often the sweep runs
    qits.projects.backup.debounce-ms=2000 # how long a push-triggered backup waits to collect its siblings

**The backup never pushes a deletion**, whatever event scheduled it: it pushes `refs/heads/*` and
`refs/tags/*` without `--prune`, because a twin that mirrored every deletion would mirror a mistaken
one too. So a deleted branch stays on the twin, and release tags are decommissioned on both sides by
the GC's `tags.sweep` instead — `POST /projects/api/gc/tags`, `control/TagCollector` over the rule in
`control/TagKeepRule`. Only calver tags (`YYYY.MDD.HHMMSS`, ordered numerically per segment) are
judged, per catalogued repository, and one is **kept** when any of these holds:

1. it is among the repository's newest `qits.projects.gc.tags.keep-newest` (5) calver tags on the host;
2. its name is a version some pin source names — every calver string anywhere in the five embedded
   answers, across all repositories;
3. its commit is a gitlink in a kept tree: any repository's `main`, or any kept tag (transitively —
   a pinned wrapper release keeps the service release it mounts, which keeps its frontend's);
4. it is in flight: a `released_tag_pending_merge` row not merged yet, or a `RELEASED` request;
5. it is younger than `qits.projects.gc.tags.min-age` (`PT24H`).

Everything else goes: on the host as a receive-pack delete (`SCMDeleteTag` fires), then on the twin
as a `git push --force-with-lease=refs/tags/<tag>:<sha seen> :refs/tags/<tag>` after an `ls-remote`.
A twin tag the host still holds stays; a tag only the twin holds (a release from before the platform,
or an earlier twin deletion that failed) is kept only by rules 2–4. Each repository is swept under its
backup lock. A repository whose tags or gitlinks cannot be read sweeps **nothing anywhere** and is named in
`errors`, because gitlink keeps are global: a wrapper's keep the estate it names, and a service's
`main` keeps the frontend release it mounts. A twin that cannot be read or pushed to is only an
error line for that repository. A
dry run judges identically and deletes nothing.

    qits.projects.gc.tags.keep-newest=5   # newest calver tags per repository always kept
    qits.projects.gc.tags.min-age=PT24H   # younger tags always kept

## Persistence

Its own named datasource `projects`, its own persistence unit, its own Flyway lineage at
`classpath:db/projects/migration` — a **PostgreSQL** database of its own. `V1__init.sql` is the whole
schema as it stood: the H2 lineage's V1–V6 arrived at and translated, not replayed, because the move
onto postgres was an unwrap and a re-bootstrap rather than a data migration. V2 adds the platform's
causation column, V3 the agent-container credential table (dropped by V38).

Those three tables live in **one** database and keep **real foreign keys** between them; that is
where the split was cut, and it is why `Repository.project` is still a JPA relation. Everything
outside them is another context's database and is referenced by string id through a port — never a
join, because a foreign key cannot span two databases.

`agent_credential` (V3) held the direct agent path's per-container idp client; V38 dropped it with
that path (qits-767). A project's front desk is `front_desk` (V37), which references `project` with
`on delete cascade` and holds the desk's own token. See AGENTS.md, "Front desks".

`entities/` keeps its own separate `epics` datasource, its own `db/epics/migration` lineage and its own
physical database — which is what makes it liftable without moving anybody else's tables.

**Both databases are asked for, not configured.** `.config/qits/deployments.yml` carries

    resources: postgresql:db, postgresql:epics:qits_epics

so qits-platform-deployments creates a login role and a database for each before this container
starts (`qits_projects` — the default derived from the application name — and `qits_epics`) and
injects `QITS_RESOURCE_DB_URL`/`_USERNAME`/`_PASSWORD` and the `EPICS` triple beside it. The two
library jars map those onto `quarkus.datasource.*` themselves; a deployment names no JDBC url. There
is no fallback: an unset variable stops the process at Flyway with the missing name in the message,
rather than opening a store nobody meant.

## Direct ingress (qits-3260)

`projects.qits.<domain>` is served by the private edge today. With `qits-ingress-core` the service
takes its callers itself, so the edge can leave. Two switches, one release each:

| `deployments.yml` | What happens |
| --- | --- |
| no `tls` key | Plain HTTP on 8080 behind the edge, no gate. |
| `tls: wildcard` (now) | The deployer hands over the platform certificate. At run time the library turns on TLS on 443 (`certificate_reload: restart`), the gate on 8080 and 443, CORS, 421 for a TLS request to another name, and a 5 s shutdown delay. The edge still owns the name and proxies to 8080 with a bearer, which the gate accepts. |
| `tls: wildcard` and `ingress: direct` | The cutover: qits-dns points the name at the service. Nothing changes inside it. |

**The gate** accepts a `qits-platform` JWT, a `qits_tok_` (as a bearer or a Basic password,
introspected at idp with this service's own idp client), `Basic oauth2:<JWT>` and a Basic client id
and secret. The routes always see `Authorization: Bearer <JWT>`, so `@RolesAllowed` judges as
before. Without a credential only `/projects/q/health/*` answers, and the paths below; anything else is
401. If idp cannot be reached, the answer is 503. Inbound `X-Qits-*` headers are dropped unless the
caller holds a `qits:system` JWT.

**No anonymous path; session paths for swagger-ui.** `/projects/q/swagger-ui` and
`/projects/q/openapi` open with the `qits-session` cookie alone, as the edge let them. The
daemons' dial-back stream needs a bearer since qits-767, so it is not anonymous either.

**The sign-in terminal and the container proxy at the cutover.** The terminal offers `qits.bearer,
<JWT>` when it dials this service directly; `quarkus.websockets-next.server.supported-subprotocols`
lets the handshake select the marker. The container proxy forwards WebSockets to project
containers as they are: a browser that dials it directly would carry the marker through, which
the edge strips today. That is a cutover question, not one for this release.

**Blast radius.** A wrong 401 here stops the desks and agents' control sockets, release request
approvals, the landing app's project pages and every peer that reads repositories or pins (CI,
maintenance, orchestrator, artifacts' gc). qits-deployments reads it only for the projects' egress
grants, not to deploy or roll back, so a platform rollback of this service still works.

**What the native image resolves.** A native image reads `application.properties` (and
`META-INF/microprofile-config.properties`) at ordinal 0; the JVM build at 250. A line there for one
of the library's keys could hold in every test and not ship. `NativeConfigResolutionTest` resolves
the configuration the way the native image does and fails on such a line.

**Every caller, proven on 8080 and 443** (`ingress/IngressCallersTest`), in the credential form its
code sends:

| Caller | Credential | What the test does |
| --- | --- | --- |
| Every project container's qits-projects-daemon: control socket `/projects/daemon/{projectId}` | a minted `qits:system` JWT; a runner-placed desk's project `qits_tok_` | 101; the desk's token reaches the socket's own bound-desk check (101 or 403), never 401 |
| The daemon's dial-back stream `/projects/daemon/stream/{nonce}` | the same bearer, plus the nonce | the route's own 404 for an unknown nonce |
| A person's sign-in terminal `/projects/api/repositories/{id}/remote-login` | behind the edge: `Authorization`; directly: subprotocols `qits.bearer, <JWT>` | 101 both ways, the marker selected; a machine 403; none 401 |
| The landing app | a person's JWT from the landing origin | CORS preflight, the project list, the event stream (SSE), the container proxy |
| qits-workspaces, qits-ci, qits-maintenance, qits-orchestrator, qits-artifacts' gc, qits-agents, qits-deployments, qits-system, qits-mirror's nodes, qits-bootstrap | their client-credentials JWT (`qits:system`); the bootstrap's junk bearer | projects, repositories and pins answer 200; the junk bearer gets 401 |
| The `qits` CLI and its MCP service | a person's JWT; a `qits_tok_` | the project list |
| A signed-in browser (`api-docs`) | `qits-session` cookie | swagger-ui and the API document; the API stays refused |
| The deployer's and the bootstrap's probe | none | `/projects/q/health/ready`; everything else is 401 |

The gate's idp calls are in the idp pact, made by the library's own `IdpCalls` in
`IngressIdpPactTest`.

**Revert:** delete `tls: wildcard`, or set `QITS_INGRESS_TLS_ENABLED=false` with `qits deployments
settings set` and deploy again.

## Build

    ./mvnw verify              # JVM: tests + the fast-jar
    ./mvnw verify -Dnative     # the binary, and the ITs against it

Green from a clone of this repo alone — no monorepo, no docker, no credentials, no prior
`mvn install`. Integration tests run in every `verify`; a `-Dnative` build runs them against the
binary. `ProjectAgentDaemonPinIT` reads qits-artifacts, so export `QITS_TOKEN` (the bearer your
Maven settings send). The git fixtures the suite clones from are built at test time by `GitFixtures`,
not committed as submodules.

The native build needs a `native-image`, which `sdk env` provides from `.sdkmanrc`. Do **not** set
`GRAALVM_HOME` to something else: Quarkus does not fail when it cannot find one, it logs `Cannot
find the native-image … Attempting to fall back to container build` and shells docker. Green either
way, which is why it is worth grepping the log rather than trusting the exit code.

Released through the new release-request flow on 2026-09-04, verifying the deploy path end to end.

## What a release publishes

`.config/qits/release.yml` declares what the repository has and nothing about how it is published:
there is no `release:` slot, so the release is java-service's archetype step plus qits-ci's composed
postlude, which runs the `qits` CLI's publishers (epic qits-620).

| artifact | when | from |
| --- | --- | --- |
| `qits/qits-projects` (docker, + SBOM) | every release | the archetype's release step (node-docker-base, buildctl) |
| `@apidocs/qits-projects` (docs) | every release | `docs/openapi.yml`, the docs entry's `path:` |
| `eu.wohlben.qits:qits-projects-golden-masters` (maven) | only when its content changed | `contracts:` `golden-masters: { from: golden-masters/ }` |
| `@qits/projects-golden-masters` (npm) | only when its content changed | the same declaration |
| `@contracts/qits-projects` (docs) | with the contract packages | the same declaration |

**The golden masters** are the repository-root `golden-masters/` tree, packaged by the platform under
`golden-masters/` in the jar and the npm package, so a consumer's pact test reads
`golden-masters/index.json` off its classpath, or through
`require.resolve('@qits/projects-golden-masters/golden-masters/index.json')`. Each package is
published at the release version only when its content hash differs from the newest published
version's; otherwise the release step prints `unchanged since <v>` and qits-ci records that decision
and announces nothing. Keep anything that is not a golden master out of `golden-masters/`: every file
there is in every package, and any byte change publishes a new version.
