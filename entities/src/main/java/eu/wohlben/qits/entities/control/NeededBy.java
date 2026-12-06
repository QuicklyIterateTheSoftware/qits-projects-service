package eu.wohlben.qits.entities.control;

import eu.wohlben.qits.entities.entity.WorkNeed;
import eu.wohlben.qits.entities.persistence.WorkNeedRepository;
import io.quarkus.narayana.jta.QuarkusTransaction;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import org.jboss.logging.Logger;

/**
 * <b>Who needs an item</b> (qits-3023): the roots ({@link WorkEntityService#auditRootOf}) of the
 * items whose needs name it, distinct, in the needs' order, the item itself left out — the {@code
 * neededBy} an event carries so qits-agents-service can tell the agents holding them. An epic task's
 * root is its epic, so the agent holding the epic is the one named.
 *
 * <p>Read by the announcers after their write committed, so in a transaction of its own. A
 * decoration, never a failure: empty when nothing needs the item or it could not be read.
 */
@ApplicationScoped
public class NeededBy {

  private static final Logger LOG = Logger.getLogger(NeededBy.class);

  @Inject WorkNeedRepository needRows;

  @Inject WorkEntityService entities;

  /** The roots needing {@code entityId}, read in a new transaction; empty on any failure. */
  public List<String> roots(String entityId) {
    if (entityId == null) {
      return List.of();
    }
    try {
      return QuarkusTransaction.requiringNew().call(() -> read(entityId));
    } catch (RuntimeException e) {
      LOG.debugf(e, "Could not read who needs %s", entityId);
      return List.of();
    }
  }

  /**
   * The roots needing {@code entityId}, read in the caller's transaction — for a writer that owes
   * the event inside its write, as {@code AssigneeWrites} does; empty on any failure.
   */
  public List<String> here(String entityId) {
    if (entityId == null) {
      return List.of();
    }
    try {
      return read(entityId);
    } catch (RuntimeException e) {
      LOG.debugf(e, "Could not read who needs %s", entityId);
      return List.of();
    }
  }

  private List<String> read(String entityId) {
    Set<String> roots = new LinkedHashSet<>();
    for (WorkNeed need : needRows.onNeeded(List.of(entityId))) {
      roots.add(entities.auditRootOf(entities.find(need.entityId)));
    }
    roots.remove(entityId);
    return List.copyOf(roots);
  }
}
