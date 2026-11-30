package eu.wohlben.qits.projects.bus;

import eu.wohlben.qits.eventstream.QitsEvent;
import eu.wohlben.qits.id.Ids;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * A release request's backing branch has a new tip: this repository, this request, this is the sha
 * that is now the whole of what it would release.
 *
 * <p>The <b>second</b> event this service publishes, and the one the release flow turns on. A
 * request is an octopus merge of N sources folded onto {@code release/<id>} — a branch nobody
 * pushed, written by qits-githost's merge primitive. The git host announces that write as an {@code
 * SCMPublishCommit} like any ref move, but a ref and a sha are all it can say: it knows no request,
 * no sources and no priority. So without this event the fold would exist and <b>nothing would build
 * it</b>. qits-ci is the motivating consumer: it reads
 * {@code repoId} and {@code mergedSha} and runs the repository's pipeline against the fold, whose
 * verdict comes back here as the request's build gate.
 *
 * <p><b>Only a real change is announced.</b> A fold the git host answered {@code unchanged} — every
 * head already contained, same sha, no new commit — is not a change and publishes nothing: the
 * triggers that fire on a set that did not really move (a pending tag leaving the implicit set, a
 * duplicate delivery) are exactly the ones that produce it, and announcing them would ask for a
 * build of a sha already built. A fold that <b>conflicted</b> publishes nothing either: no ref moved
 * and there is no new sha to name.
 *
 * <p><b>It names things across a boundary the way the platform names them:</b> string ids, never a
 * reference into this context's tables. {@code repoId} is the git host's storage key and qits-ci's
 * own; {@code repoName} and {@code projectId} ride along for a consumer that shows a person what is
 * happening, and either may be null — a repository can have no alias and no project.
 *
 * <p><b>{@code backingBranch} is carried rather than derived.</b> It is stored on the request:
 * {@code release/<releaseRequestQualifiedId>} since qits-1158, {@code release/<releaseRequestId>}
 * on an older request. A consumer that composed it would now be wrong, which is why it never may.
 *
 * <p><b>{@code releaseRequestQualifiedId} is the id people read</b> (qits-1158): {@code
 * <repoName>-rr-<n>}, frozen at creation. {@code releaseRequestId} stays the key. Additive.
 *
 * <p><b>{@code changedAt} is when the announced change happened</b> — the merge landing for a
 * {@code PENDING} event, the pre-run passing for a {@code DONE} one — not the moment {@code
 * publish()} was called. It must never be an earlier write's time: the DONE event once carried the
 * fold's time, minutes in the past, and a consumer whose catch-up watermark had moved on never read
 * it (qits-1177).
 *
 * <p><b>{@code priority} is the request's effective priority at the moment of the fold</b> — the max
 * over its named branch sources ({@code LOWEST}, {@code LOW}, {@code MEDIUM}, {@code HIGH}, {@code
 * HIGHER}, {@code BLOCKING}), carried as a plain string because no consumer of it is meant to hold
 * a copy of this service's enum. <b>Additive and nullable</b>: {@code CanonicalJson} is {@code
 * NON_NULL}, so an absent priority is an absent key and is exactly the shape every event published
 * before this field has — a consumer that resolves it and finds nothing carries on as it did.
 * Nothing acts on it yet; it is inherited down the chain as data, and the queue-ordering feature is
 * what will read it.
 *
 * <p><b>{@code downstreamTechnicalComponents} is what is built on top of this repository</b> — the
 * downstream closure as qits-maintenance's dependency graph answered it at the moment of the fold,
 * traced to the end rather than one hop, and <b>ordered nearest-first</b> (depth ascending, then
 * name). The names are repositories as this service's catalogue spells them.
 *
 * <p><b>Additive and nullable, and null is not the empty list.</b> {@code CanonicalJson} is {@code
 * NON_NULL}, so an absent closure is an absent KEY — byte for byte the shape every event published
 * before this field has, which is what makes a replay and an older publisher indistinguishable from
 * a lookup that could not be made. {@code null} means <b>unknown</b>: no address configured, an
 * unreachable qits-maintenance, a route not shipped yet, an answer that would not parse. {@code []}
 * means <b>asked, and this repository is a leaf</b> — nothing is built on it. A consumer must read
 * an absent key as unknown and never as an error, and must not collapse the two.
 *
 * <p><b>It is advisory.</b> Its one reader is qits-ci's queue ordering, which uses it to run an
 * upstream repository's release request before a downstream one's; a missing, stale or wrong closure
 * costs an order, never a build. Nothing here may be read as permission or as a gate.
 *
 * <p><b>A priority-only change does not refire this event</b>, and that is accepted rather than
 * overlooked: this event says the backing branch has a new tip, and re-stating a source's urgency
 * moves no ref. What carries a late escalation is {@code SCMRelease}, which reads the sources live
 * at release time.
 *
 * <p><b>{@code preRun} says whether qits-ci may build this fold yet</b> (qits-1133): {@code PENDING}
 * when the fold has just landed and its release-request automations — the pre-run: dependency bumps,
 * estate pins, the entity diagram, screenshot baselines — are still being settled, so a commit of
 * theirs may re-fold the request at any moment; {@code DONE} once every automation that applies is
 * FRESH or waived at {@code mergedSha}, or none applies at all. qits-ci starts its QA run on
 * {@code DONE} only. A fold therefore announces {@code PENDING} and then {@code DONE} — or a single
 * {@code DONE} when the pre-run is already settled when it lands — and {@code DONE} is announced <b>at
 * most once per sha</b>, recorded in {@code release_request.qa_announced_sha}. <b>Additive and
 * nullable</b> like the two fields before it: an absent key is every announcement made before this
 * field, and a consumer reads it as {@code DONE}, which is what lets qits-ci ship its filter first.
 *
 * <p><b>{@code eventId} is a component, and that is safe.</b> It is generated when absent and final
 * once set, which gives the stability the idempotent {@code PUT} rests on, and the library keeps
 * everything {@link QitsEvent} declares out of the canonical payload — so identity travels in the
 * envelope and the payload is the fields below.
 *
 * <p><b>It lives here rather than in a published vocabulary module</b>, the ruling {@link
 * RepositoryRenamed} states and for the same reason: a jar this platform's Maven registry does not
 * serve is a build that resolves from a developer's {@code ~/.m2} and fails in a release pipeline's
 * step container. A consumer decodes it with {@code CanonicalJson.payloadTo} into a local record of
 * its own — the {@code qits-deployments} subscriber shape, which is also how {@code
 * BuildStatusListener} in this very package reads qits-ci's verdicts. The field list below is the
 * contract qits-ci builds its local record against.
 *
 * <p>Registered for reflection in {@link EventWireReflection} — {@code CanonicalJson} builds its own
 * {@code ObjectMapper}, so nothing else can see that this record crosses the wire, and a native
 * image without the registration loses every announcement to a "no serializer found" inside the
 * publish.
 */
public record ReleaseRequestChanged(
    UUID eventId,
    String projectId,
    String repoId,
    String repoName,
    String releaseRequestId,
    String backingBranch,
    String mergedSha,
    Instant changedAt,
    String priority,
    List<String> downstreamTechnicalComponents,
    String preRun,
    String releaseRequestQualifiedId)
    implements QitsEvent {

  public ReleaseRequestChanged {
    if (eventId == null) {
      eventId = Ids.newId();
    }
  }

  /** The constructor a publisher uses: the facts, with the identity taken care of. */
  public ReleaseRequestChanged(
      String projectId,
      String repoId,
      String repoName,
      String releaseRequestId,
      String releaseRequestQualifiedId,
      String backingBranch,
      String mergedSha,
      Instant changedAt,
      String priority,
      List<String> downstreamTechnicalComponents,
      String preRun) {
    this(
        null,
        projectId,
        repoId,
        repoName,
        releaseRequestId,
        backingBranch,
        mergedSha,
        changedAt,
        priority,
        downstreamTechnicalComponents,
        preRun,
        releaseRequestQualifiedId);
  }

  /** The shape before {@code releaseRequestQualifiedId}: an absent key. */
  public ReleaseRequestChanged(
      String projectId,
      String repoId,
      String repoName,
      String releaseRequestId,
      String backingBranch,
      String mergedSha,
      Instant changedAt,
      String priority,
      List<String> downstreamTechnicalComponents,
      String preRun) {
    this(
        projectId,
        repoId,
        repoName,
        releaseRequestId,
        null,
        backingBranch,
        mergedSha,
        changedAt,
        priority,
        downstreamTechnicalComponents,
        preRun);
  }

  /** The shape before {@code preRun}: an absent key, which a consumer reads as {@code DONE}. */
  public ReleaseRequestChanged(
      String projectId,
      String repoId,
      String repoName,
      String releaseRequestId,
      String backingBranch,
      String mergedSha,
      Instant changedAt,
      String priority,
      List<String> downstreamTechnicalComponents) {
    this(
        projectId,
        repoId,
        repoName,
        releaseRequestId,
        backingBranch,
        mergedSha,
        changedAt,
        priority,
        downstreamTechnicalComponents,
        null);
  }

  @Override
  public Instant occurredAt() {
    return changedAt;
  }
}
