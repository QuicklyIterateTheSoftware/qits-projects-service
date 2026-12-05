package eu.wohlben.qits.projects.bus;

import eu.wohlben.qits.eventstream.control.EventEnvelope;
import eu.wohlben.qits.eventstream.control.EventFrame;
import eu.wohlben.qits.githost.events.SCMDeleteBranch;
import eu.wohlben.qits.githost.events.SCMDeleteTag;
import eu.wohlben.qits.githost.events.SCMPublishCommit;
import eu.wohlben.qits.githost.events.SCMPublishTag;
import eu.wohlben.qits.projects.desktriggers.CapacityOpenedSource;
import eu.wohlben.qits.projects.desktriggers.TargetOomKilledSource;
import eu.wohlben.qits.projects.desktriggers.WaitBrokenSource;
import eu.wohlben.qits.projects.desktriggers.WaitClosedSource;
import eu.wohlben.qits.projects.targethost.TargetLeaseChanged;
import io.quarkus.runtime.annotations.RegisterForReflection;

/**
 * What the event bus binds to and from JSON, told to native-image. No code, no bean, nothing at
 * runtime: the annotation is the entire content, and this class exists so that the annotation has
 * somewhere to live that can say why.
 *
 * <p><b>Why nothing registers these automatically.</b> Quarkus registers reflection for the classes
 * <em>it</em> knows are serialized — a REST resource's parameters and return types, a config
 * mapping, whatever the CDI {@code ObjectMapper} is handed. {@code CanonicalJson} builds its
 * <b>own</b> {@code ObjectMapper} by hand, deliberately and permanently, because the canonical form
 * is a wire contract another service compares byte-for-byte and must not be downstream of any
 * application's customizer. Correct, and this is the price: to the build step scanning for what
 * needs reflecting on, that mapper and everything it touches are invisible. Do not "fix" a
 * recurrence by injecting the CDI mapper.
 *
 * <p>qits-ci paid for this lesson on a deployed binary: every green build's publish died inside
 * {@code CanonicalJson} with Jackson's {@code No serializer found … native image, you may need to
 * configure reflection}, while its JVM suite was green and structurally had to be — on a JVM these
 * types reflect whether anyone registered them or not. This file is that fix applied here before it
 * can happen, which is why {@code EventWireReflectionTest} guards completeness rather than
 * behaviour.
 *
 * <p><b>Why these types.</b> {@link EventFrame} is what arrives on {@code /events/stream} and what
 * the catch-up sweep reads out of the log; {@link EventEnvelope} is the PUT body. The four SCM
 * records are what {@link ScmBackupTriggerListener} subscribes to. That listener reads its one field
 * with {@code readTree} rather than binding, so it would survive without them — but the registration
 * is about the <em>types on the wire</em>, not about this consumer's technique, and the technique is
 * free to change.
 *
 * <p>{@link RepositoryRenamed} is the seventh, and the first one this service <em>publishes</em>.
 * The envelope was already here for the day something did; the payload record is what turns "an
 * absent registration fails at the moment something first does" from a prediction into a line. This
 * is exactly qits-ci's measured failure — every publish dying inside {@code CanonicalJson} with "no
 * serializer found", green JVM suite and all — written down here before it can happen again.
 *
 * <p>{@link ReleaseRequestChanged} is the second <em>published</em> one, and the one the release
 * flow rests on: a request's backing branch is written by qits-githost's merge primitive, which
 * fires no post-receive, so this announcement is the only thing that tells qits-ci a fold exists to
 * build. An unregistered payload here is a release flow that silently never starts.
 *
 * <p>{@link SCMRelease} is the third, and it is the only one on this list this service did not
 * invent: qits-workspaces published it until 2026-09-03, when the release became a tag asked for
 * from here. The <em>wire</em> name is the simple class name, so a replica in another package is the
 * same event to every consumer — which is exactly why it needs a line of its own here, and why the
 * absence would look like the release flow working and nothing downstream ever hearing about it.
 *
 * <p>{@link ProjectCreated} and {@link ProjectDeleted} are the fourth and fifth published ones, and
 * the first pair: they are the two ends of one lifecycle and a consumer takes both or neither. What
 * rests on them is the platform edge's TLS — every host a project is served under is {@code
 * *.<slug>.<domain>}, and the slug these carry is the only place that derivation can come from. An
 * unregistered payload here is an edge that never learns a project exists, with the create itself
 * succeeding and nothing anywhere saying so.
 *
 * <p>{@link ProjectChanged} is the middle of that lifecycle and needs its own line for the ordinary
 * reason: it is a distinct record, invisible to the builder, published by the same announcer. It
 * carries the one fact about a project that can change after the create — whether its services are
 * deployed once per environment, declared in the wrapper's {@code .config/qits/project.yml} — and an
 * absent registration is a reconcile that reads the new declaration, stores it, and never tells
 * anybody.
 *
 * <p>{@link DeploymentActiveListener.DeploymentActivePayload} is the second bound consumption and
 * the same shape as the first: qits-deployments' vocabulary jar is not on this classpath (the
 * platform's Maven registry serves nothing under that coordinate), so the wire type this binary has
 * to deserialize is the local record and not {@code DeploymentActive} itself. An absent line here is
 * a native binary that subscribes to every deployment and cannot read one — and {@code main} would
 * never be finalized again, silently, with the JVM suite green.
 *
 * <p>{@link DeploymentFailedListener.DeploymentFailedPayload} (qits-1690) is its sibling on the
 * same terms: an absent line is a binary that never hears a deployment was rolled back.
 *
 * <p>{@link BuildStatusListener.BuildVerdictPayload} is the <em>first</em> of those bound
 * consumptions and the pattern the other one follows: {@code BuildStatusListener} reads qits-ci's
 * {@code BuildSuccessful}/{@code BuildFailed} through {@code CanonicalJson.payloadTo} rather than
 * {@code readTree}, so the record it binds is on the wire path exactly the way the qits-deployments
 * subscriber's payload record is in that service's own registration. <b>The rule that generalises:
 * a listener that BINDS registers its record; one that only walks the payload with {@code readTree}
 * still registers the type it consumes.</b>
 *
 * <p>{@link WaitClosedSource.DeskWaitClosedPayload} (qits-1618) is the third bound consumption,
 * qits-workspaces' {@code DeskWaitClosed} as the desk trigger source reads it: an absent line is a
 * native binary that never wakes a desk from its {@code qits wait}. {@link
 * CapacityOpenedSource.AgentLeftPayload} (qits-1689) is the fourth: qits-workspaces' {@code
 * AgentObsolete} and {@code AgentRemoved}, read to tell the desk a slot opened. {@link
 * TargetOomKilledSource.TargetOomKilledPayload} (qits-1818) is qits-system's {@code
 * TargetOomKilled}, read to tell the desk a target's node lost processes to an OOM killer. {@link
 * WaitBrokenSource.AgentWaitClosedPayload} (qits-1961) is the fifth: qits-workspaces' {@code
 * AgentWaitClosed}, read to tell the desk an agent's wait broke.
 *
 * <p>{@link TargetLeaseChanged} (epic qits-1481, qits-1551) is the fourth bound consumption:
 * qits-system's lease event, which {@code targethost/TargetLeaseEvents} receives bound to that local
 * record (a {@code QitsEventListener}, so the bus's own mapper binds it). An absent line is a native
 * binary whose desks never hear their lease granted, running or ended — the JVM suite green, and
 * qits-workspaces' cutover proved the point the same way.
 *
 * <p>{@link EntityTransitioned} is the sixth published one, and it is the first entry here that
 * needs <b>two</b> lines: its payload carries a list of {@link EntityTransitioned.Entity}, and a
 * nested record is as invisible to the builder as its enclosing one. A registration that named only
 * the outer record would fail at exactly the same place and in exactly the same words as no
 * registration at all — inside {@code CanonicalJson}, on the first publish, with the JVM suite
 * green.
 *
 * <p>{@link ReleaseRequestStateChanged} (qits-1153) is the seventh published one, one line: its
 * only nested value is a list of strings. {@link BranchDeliveryChanged} (qits-1719) is one line
 * too: every field is a flat scalar, by design, since a wait selection reads top-level paths.
 * {@link ReleaseRequestSourceMoved} (qits-1665) is one line for the same reason.
 *
 * <p>{@link WorkNeedMet} (qits-1903) is
 * published by {@link WorkNeedAnnouncer}, one line: every field is a flat scalar.
 *
 * <p>{@link NamedAgentStateChanged} (qits-2157) is published by {@link
 * NamedAgentStateEventAnnouncer}, one line: every field is a flat scalar.
 *
 * <p>{@link EntityBlockChanged} (qits-2674) is published by {@link EntityBlockAnnouncer}, one
 * line: every field is a flat scalar.
 *
 * <p>{@link EntityCreated} (qits-2976) is published by {@link EntityCreatedAnnouncer}, one line:
 * every field is a flat scalar.
 *
 * <p>{@link RefinementRoomChanged} (qits-3088) is published by {@link RefinementRoomAnnouncer}, one
 * line: every field is a flat scalar.
 *
 * <p><b>And why a mix-in by name.</b> {@code CanonicalJson$QitsEventMixin} keeps {@code QitsEvent}'s
 * declared methods — {@code eventId} above all — out of a payload, and Jackson finds its {@code
 * @JsonIgnore}s by calling {@code getDeclaredMethods()} on it, which is reflection like any other.
 * qits-ci measured what leaving it out costs: no crash, no log, {@code eventId} simply present in a
 * payload that is supposed to carry no identity at all — a wire contract violation that breaks
 * nothing visible, which is the worse of the two failure modes. It is a string because the class is
 * private and stays private; {@code EventWireReflectionTest} resolves the string so it cannot rot.
 *
 * <p>All of this is in {@code service/} because {@code service/} is the deployable, and the
 * deployable is what gets built into an image and therefore what tells the builder about itself.
 */
@RegisterForReflection(
    targets = {
      SCMPublishCommit.class,
      SCMPublishTag.class,
      SCMDeleteBranch.class,
      SCMDeleteTag.class,
      RepositoryRenamed.class,
      ReleaseRequestChanged.class,
      ReleaseRequestStateChanged.class,
      BranchDeliveryChanged.class,
      ReleaseRequestSourceMoved.class,
      ApprovalRequirementChanged.class,
      SCMRelease.class,
      ProjectCreated.class,
      ProjectChanged.class,
      ProjectDeleted.class,
      EntityTransitioned.class,
      EntityTransitioned.Entity.class,
      EntityCommented.class,
      EntityAssigned.class,
      EntityBlockChanged.class,
      EntityCreated.class,
      WorkNeedMet.class,
      IdeaCreated.class,
      IdeaUpdated.class,
      IdeaArchived.class,
      IdeaUnarchived.class,
      PitchChanged.class,
      NamedAgentStateChanged.class,
      RefinementRoomChanged.class,
      BuildStatusListener.BuildVerdictPayload.class,
      ReleasePipelineRunListener.PipelineRunPayload.class,
      DeploymentActiveListener.DeploymentActivePayload.class,
      DeploymentFailedListener.DeploymentFailedPayload.class,
      DeploymentRequestDeclinedListener.DeploymentRequestDeclinedPayload.class,
      WaitClosedSource.DeskWaitClosedPayload.class,
      CapacityOpenedSource.AgentLeftPayload.class,
      TargetOomKilledSource.TargetOomKilledPayload.class,
      WaitBrokenSource.AgentWaitClosedPayload.class,
      TargetLeaseChanged.class,
      EventEnvelope.class,
      EventFrame.class
    },
    classNames = "eu.wohlben.qits.eventstream.control.CanonicalJson$QitsEventMixin")
public final class EventWireReflection {

  private EventWireReflection() {}
}
