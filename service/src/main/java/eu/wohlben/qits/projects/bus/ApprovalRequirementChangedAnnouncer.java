package eu.wohlben.qits.projects.bus;

import eu.wohlben.qits.eventstream.QitsEventBus;
import eu.wohlben.qits.projects.control.ApprovalRequirementAnnouncer;
import io.quarkus.arc.DefaultBean;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.util.List;
import java.util.Objects;

/**
 * {@link ApprovalRequirementAnnouncer} onto the bus as {@link ApprovalRequirementChanged}. {@code
 * @DefaultBean}, so the suite's recording fake wins the injection and no test reaches the bus.
 * {@link QitsEventBus#publish} never throws for an undelivered event — it goes to the durable outbox.
 */
@ApplicationScoped
@DefaultBean
public class ApprovalRequirementChangedAnnouncer implements ApprovalRequirementAnnouncer {

  @Inject QitsEventBus bus;

  @Inject UserNames names;

  @Inject ProjectSlugs slugs;

  @Override
  public void onRequirementChanged(RequirementChange change) {
    bus.publish(event(change, names, slugs));
  }

  static ApprovalRequirementChanged event(RequirementChange change) {
    return event(change, UserNames.NONE);
  }

  /**
   * The event with {@code authorNames} (qits-2952): each author's readable name, in {@code authors}'
   * order; an author whose name could not be had is left out of it, and the field when none could.
   */
  static ApprovalRequirementChanged event(RequirementChange change, UserNames names) {
    return event(change, names, ProjectSlugs.NONE);
  }

  /** The event with {@code projectId} as the project's slug (qits-2952), where it can be read. */
  static ApprovalRequirementChanged event(
      RequirementChange change, UserNames names, ProjectSlugs slugs) {
    List<String> authorNames =
        change.authors() == null
            ? null
            : change.authors().stream().map(names::orNull).filter(Objects::nonNull).toList();
    if (authorNames != null && authorNames.isEmpty()) {
      authorNames = null;
    }
    return new ApprovalRequirementChanged(
        null,
        change.releaseRequestId(),
        change.releaseRequestQualifiedId(),
        slugs.orId(change.projectId()),
        change.repoId(),
        change.repoName(),
        change.mergedSha(),
        change.requirementId(),
        change.reason(),
        change.admits(),
        change.excludesAuthors(),
        change.authors(),
        authorNames,
        change.state(),
        change.changedAt());
  }
}
