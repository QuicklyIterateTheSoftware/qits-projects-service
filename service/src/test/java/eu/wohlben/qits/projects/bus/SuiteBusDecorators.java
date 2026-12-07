package eu.wohlben.qits.projects.bus;

import eu.wohlben.qits.eventstream.QitsEventBus;
import eu.wohlben.qits.projects.control.ApprovalRequirementAnnouncer;
import eu.wohlben.qits.projects.control.BranchDeliveryAnnouncer;
import eu.wohlben.qits.projects.control.BranchDeliveryStep;
import eu.wohlben.qits.projects.control.ProjectAnnouncer;
import eu.wohlben.qits.projects.control.ReleaseAnnouncer;
import eu.wohlben.qits.projects.control.ReleaseRequestAnnouncer;
import eu.wohlben.qits.projects.control.ReleaseRequestSourceMoveAnnouncer;
import eu.wohlben.qits.projects.control.ReleaseRequestStateAnnouncer;
import eu.wohlben.qits.projects.control.RepositoryAnnouncer;
import eu.wohlben.qits.projects.entity.FrontDeskLifecycle;
import jakarta.annotation.Priority;
import jakarta.decorator.Decorator;
import jakarta.decorator.Delegate;
import jakarta.enterprise.inject.Any;
import jakarta.inject.Inject;
import java.time.Instant;
import java.util.List;

/**
 * Puts what the suite's recording doubles record on the bus as well (qits-3314), so a {@code
 * PublishObserver} — {@code GoldenMasterRecordingTest}'s {@code PublishedEvents} — sees what the
 * shipped adapter would have published.
 *
 * <p>Eight ports are recorded by doubles that implement the port rather than extend its adapter
 * ({@code releasehost/Recording*Announcer}, and the domain test-jar's {@code
 * RecordingProjectAnnouncer} and {@code RecordingRepositoryAnnouncer}), so nothing they do reaches
 * {@link QitsEventBus}. Each decorator here lets the double record first, then hands the same call
 * to an unmanaged copy of the shipped {@code @DefaultBean} adapter wired to the real bus, with the
 * no-lookup {@link ProjectSlugs#NONE} and {@link UserNames#NONE}: the event is the adapter's own
 * mapping, and no slug or name read is added to any test. The doubles that extend their adapter call
 * {@code super.publish} instead — all but the refinement-room and named-agent-state ones, whose
 * events are only ever published off the request's thread (see their javadoc). With {@code
 * %test.qits.eventstream.enabled=false} the bus tells its observers and returns, so no other test
 * changes: the doubles record exactly what they recorded before.
 */
final class SuiteBusDecorators {

  private SuiteBusDecorators() {}

  @Decorator
  @Priority(1)
  static class ReleaseRequestChanges implements ReleaseRequestAnnouncer {
    @Inject @Delegate @Any ReleaseRequestAnnouncer delegate;
    @Inject QitsEventBus bus;

    @Override
    public void onReleaseRequestChanged(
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
      delegate.onReleaseRequestChanged(
          projectId,
          repoId,
          repoName,
          releaseRequestId,
          releaseRequestQualifiedId,
          backingBranch,
          mergedSha,
          changedAt,
          priority,
          downstreamTechnicalComponents,
          preRun);
      ReleaseRequestChangedAnnouncer adapter = new ReleaseRequestChangedAnnouncer();
      adapter.bus = bus;
      adapter.slugs = ProjectSlugs.NONE;
      adapter.onReleaseRequestChanged(
          projectId,
          repoId,
          repoName,
          releaseRequestId,
          releaseRequestQualifiedId,
          backingBranch,
          mergedSha,
          changedAt,
          priority,
          downstreamTechnicalComponents,
          preRun);
    }
  }

  @Decorator
  @Priority(1)
  static class Releases implements ReleaseAnnouncer {
    @Inject @Delegate @Any ReleaseAnnouncer delegate;
    @Inject QitsEventBus bus;

    @Override
    public void onReleased(
        String projectId,
        String repoId,
        String repoName,
        String branch,
        String version,
        String commitSha,
        String releaseRequestId,
        String releaseRequestQualifiedId,
        Instant occurredAt,
        String priority) {
      delegate.onReleased(
          projectId,
          repoId,
          repoName,
          branch,
          version,
          commitSha,
          releaseRequestId,
          releaseRequestQualifiedId,
          occurredAt,
          priority);
      adapter()
          .onReleased(
              projectId,
              repoId,
              repoName,
              branch,
              version,
              commitSha,
              releaseRequestId,
              releaseRequestQualifiedId,
              occurredAt,
              priority);
    }

    @Override
    public void onReleased(
        String projectId,
        String repoId,
        String repoName,
        String branch,
        String version,
        String commitSha,
        String releaseRequestId,
        String releaseRequestQualifiedId,
        Instant occurredAt,
        String priority,
        boolean deployHold) {
      delegate.onReleased(
          projectId,
          repoId,
          repoName,
          branch,
          version,
          commitSha,
          releaseRequestId,
          releaseRequestQualifiedId,
          occurredAt,
          priority,
          deployHold);
      adapter()
          .onReleased(
              projectId,
              repoId,
              repoName,
              branch,
              version,
              commitSha,
              releaseRequestId,
              releaseRequestQualifiedId,
              occurredAt,
              priority,
              deployHold);
    }

    private SCMReleaseAnnouncer adapter() {
      SCMReleaseAnnouncer adapter = new SCMReleaseAnnouncer();
      adapter.bus = bus;
      adapter.slugs = ProjectSlugs.NONE;
      return adapter;
    }
  }

  @Decorator
  @Priority(1)
  static class ApprovalRequirements implements ApprovalRequirementAnnouncer {
    @Inject @Delegate @Any ApprovalRequirementAnnouncer delegate;
    @Inject QitsEventBus bus;

    @Override
    public void onRequirementChanged(RequirementChange change) {
      delegate.onRequirementChanged(change);
      bus.publish(ApprovalRequirementChangedAnnouncer.event(change));
    }
  }

  @Decorator
  @Priority(1)
  static class SourceMoves implements ReleaseRequestSourceMoveAnnouncer {
    @Inject @Delegate @Any ReleaseRequestSourceMoveAnnouncer delegate;
    @Inject QitsEventBus bus;

    @Override
    public void onSourceMoved(SourceMove move) {
      delegate.onSourceMoved(move);
      bus.publish(ReleaseRequestSourceMovedAnnouncer.event(move));
    }
  }

  @Decorator
  @Priority(1)
  static class ReleaseRequestStates implements ReleaseRequestStateAnnouncer {
    @Inject @Delegate @Any ReleaseRequestStateAnnouncer delegate;
    @Inject QitsEventBus bus;

    @Override
    public void onStateChanged(StateChange change) {
      delegate.onStateChanged(change);
      bus.publish(ReleaseRequestStateChangedAnnouncer.event(change));
    }
  }

  @Decorator
  @Priority(1)
  static class BranchDeliveries implements BranchDeliveryAnnouncer {
    @Inject @Delegate @Any BranchDeliveryAnnouncer delegate;
    @Inject QitsEventBus bus;

    @Override
    public void onStep(BranchDeliveryStep step) {
      delegate.onStep(step);
      bus.publish(BranchDeliveryChangedAnnouncer.event(step));
    }
  }

  @Decorator
  @Priority(1)
  static class Projects implements ProjectAnnouncer {
    @Inject @Delegate @Any ProjectAnnouncer delegate;
    @Inject QitsEventBus bus;

    @Override
    public void onProjectCreated(
        String projectId,
        String slug,
        String name,
        boolean supportsEnvironments,
        Instant occurredAt) {
      delegate.onProjectCreated(projectId, slug, name, supportsEnvironments, occurredAt);
      adapter().onProjectCreated(projectId, slug, name, supportsEnvironments, occurredAt);
    }

    @Override
    public void onProjectChanged(
        String projectId,
        String slug,
        String name,
        boolean supportsEnvironments,
        FrontDeskLifecycle frontDeskLifecycle,
        Instant occurredAt) {
      delegate.onProjectChanged(
          projectId, slug, name, supportsEnvironments, frontDeskLifecycle, occurredAt);
      adapter()
          .onProjectChanged(
              projectId, slug, name, supportsEnvironments, frontDeskLifecycle, occurredAt);
    }

    @Override
    public void onProjectDeleted(String projectId, String slug, Instant occurredAt) {
      delegate.onProjectDeleted(projectId, slug, occurredAt);
      adapter().onProjectDeleted(projectId, slug, occurredAt);
    }

    private ProjectLifecycleAnnouncer adapter() {
      ProjectLifecycleAnnouncer adapter = new ProjectLifecycleAnnouncer();
      adapter.bus = bus;
      return adapter;
    }
  }

  @Decorator
  @Priority(1)
  static class Repositories implements RepositoryAnnouncer {
    @Inject @Delegate @Any RepositoryAnnouncer delegate;
    @Inject QitsEventBus bus;

    @Override
    public void onRepositoryRenamed(
        String projectId, String repositoryId, String oldName, String newName, Instant renamedAt) {
      delegate.onRepositoryRenamed(projectId, repositoryId, oldName, newName, renamedAt);
      RepositoryRenamedAnnouncer adapter = new RepositoryRenamedAnnouncer();
      adapter.bus = bus;
      adapter.slugs = ProjectSlugs.NONE;
      adapter.onRepositoryRenamed(projectId, repositoryId, oldName, newName, renamedAt);
    }
  }
}
