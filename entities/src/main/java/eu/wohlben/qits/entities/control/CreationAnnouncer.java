package eu.wohlben.qits.entities.control;

import eu.wohlben.qits.entities.entity.WorkEntity;

/**
 * Tells the rest of the platform that a work item was created (qits-2976) — once per create, after
 * the write committed.
 *
 * <p><b>A port, for {@link TransitionAnnouncer}'s reason</b>: this module publishes nothing and
 * knows of no bus, so the announcement leaves through a seam declared here and implemented in
 * {@code service/…/bus/} ({@code EntityCreatedAnnouncer}). {@link WorkEntityService#create} is the
 * one layer every create door shares — the REST door, the MCP tools, the gate's ticket filer — so
 * it is told there, once, rather than remembered by each door.
 *
 * <p><b>Absent is a supported configuration</b> (this module's own suite runs so): injected as an
 * {@code Instance<T>}, and with no implementation a create simply announces nothing.
 *
 * <p><b>Nothing here may throw</b>, and nothing here is called inside the transaction the write ran
 * in: the write seam is {@code WritePatience}, whose body re-runs on a retry, so the caller announces
 * after the hold has returned. The caller also guards the call, so a failing implementation still
 * never fails a create.
 */
public interface CreationAnnouncer {

  /**
   * {@code entity} was created by a write that has committed.
   *
   * @param entity the row as the create left it — every archetype; an implementation filters
   * @param rootEntityId the row's root work item ({@link WorkEntityService#auditRootOf}'s key): the
   *     row itself for an epic, a ticket or an issue, its epic for a feature or a task
   * @param changedBy the principal that created it
   */
  void onCreated(WorkEntity entity, String rootEntityId, String changedBy);
}
