package eu.wohlben.qits.projects.refinementhost;

import eu.wohlben.qits.entities.control.EntityDispatchService;
import eu.wohlben.qits.entities.error.NotFoundException;
import eu.wohlben.qits.entities.persistence.WorkEntityRepository;
import eu.wohlben.qits.projects.entity.Refinement;
import eu.wohlben.qits.projects.persistence.RefinementRepository;
import io.quarkus.narayana.jta.QuarkusTransaction;
import io.quarkus.runtime.LaunchMode;
import io.quarkus.runtime.StartupEvent;
import io.quarkus.scheduler.Scheduled;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.inject.Inject;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.jboss.logging.Logger;

/**
 * Discards the refinement rooms whose work entity no longer exists (qits-3219): at boot and every
 * {@code qits.projects.refinement-orphans.sweep-interval}, NORMAL launch mode only — the shape of
 * {@link RefinementTokenReconcile}.
 *
 * <p>A room is keyed by its entity's id with no foreign key ({@link Refinement} says why), and the
 * entity-addressed refinement doors resolve the entity first, so a room whose entity was deleted
 * answers 404 everywhere and can be neither stopped nor discarded. The delete door now discards
 * first ({@link EntityResolutions#beforeDelete}); this sweep clears what earlier deletes left, and
 * anything a delete's discard missed, through the same {@link RefinementService#discard}.
 *
 * <p><b>Only a definite absence counts.</b> A room is discarded when its entity read answers
 * not-found; any other failure leaves it for the next pass. And a project for which the entities
 * store holds no row at all is skipped whole: an empty or misrouted entities database would
 * otherwise read as every room being orphaned.
 */
@ApplicationScoped
public class OrphanedRefinementSweep {

  private static final Logger LOG = Logger.getLogger(OrphanedRefinementSweep.class);

  @Inject RefinementRepository refinements;

  @Inject RefinementService service;

  @Inject EntityDispatchService entities;

  @Inject WorkEntityRepository entityRows;

  void onStart(@Observes StartupEvent event) {
    if (LaunchMode.current() != LaunchMode.NORMAL) {
      return;
    }
    Thread.ofVirtual().name("qits-refinement-orphan-sweep").start(this::sweepQuietly);
  }

  @Scheduled(
      every = "${qits.projects.refinement-orphans.sweep-interval:1h}",
      concurrentExecution = Scheduled.ConcurrentExecution.SKIP)
  void onInterval() {
    if (LaunchMode.current() != LaunchMode.NORMAL) {
      return;
    }
    sweepQuietly();
  }

  void sweepQuietly() {
    try {
      sweep();
    } catch (RuntimeException e) {
      LOG.warn("The orphaned refinement sweep failed — retried on the next interval.", e);
    }
  }

  /** One pass; answers how many rooms it discarded. */
  public int sweep() {
    List<Refinement> rooms = QuarkusTransaction.requiringNew().call(() -> refinements.listAll());
    Map<String, Boolean> projectHasEntities = new HashMap<>();
    int discarded = 0;
    for (Refinement room : rooms) {
      if (!orphaned(room)) {
        continue;
      }
      boolean trusted =
          projectHasEntities.computeIfAbsent(
              room.projectId,
              project ->
                  QuarkusTransaction.requiringNew()
                          .call(() -> entityRows.count("projectId", project))
                      > 0);
      if (!trusted) {
        LOG.warnf(
            "Refinement %s names entity %s, which is not found, but project %s holds no entity at"
                + " all — left alone",
            room.id, room.entityId, room.projectId);
        continue;
      }
      try {
        service.discard(room.id);
        LOG.infof(
            "Discarded refinement %s (%s): its entity %s no longer exists",
            room.id, room.label, room.entityId);
        discarded++;
      } catch (eu.wohlben.qits.projects.error.NotFoundException gone) {
        // Discarded meanwhile by somebody else: nothing left to do.
      }
    }
    return discarded;
  }

  /** True only when the entity read answers a definite not-found. */
  private boolean orphaned(Refinement room) {
    try {
      entities.fresh(room.entityId);
      return false;
    } catch (NotFoundException absent) {
      return true;
    } catch (RuntimeException unreadable) {
      LOG.debugf(unreadable, "Could not read entity %s of refinement %s", room.entityId, room.id);
      return false;
    }
  }
}
