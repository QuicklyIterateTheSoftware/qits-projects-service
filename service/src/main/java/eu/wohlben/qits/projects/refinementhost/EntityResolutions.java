package eu.wohlben.qits.projects.refinementhost;

import eu.wohlben.qits.entities.control.DropOutcome;
import eu.wohlben.qits.entities.control.Mover;
import eu.wohlben.qits.entities.control.TransitionedEntity;
import eu.wohlben.qits.entities.control.WorkEntityService;
import eu.wohlben.qits.entities.entity.Archetype;
import eu.wohlben.qits.projects.entity.Refinement;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.util.Collection;
import java.util.Optional;
import org.jboss.logging.Logger;

/**
 * Resolving an entity tears its refinement down. The assembling layer's join between the two, and
 * the <b>only</b> way an epic's or a ticket's status should be moved from a door: {@code
 * WorkEntityService.transition} alone leaks whatever the entity was still holding. It was {@code EpicResolutions} until qits-395 let a ticket open a refinement too;
 * the rule did not change, only the set of archetypes that can own a room.
 *
 * <p>It lives here, beside the thing it tears down, rather than in the {@code entities} module: that
 * jar depends on {@code domain} nowhere and must keep not depending on it, and the direction is
 * already this way round — {@link RefinementService} depends on the entity services, not the
 * reverse. The seam a caller uses is the one method on this bean, taking the archetype as data like
 * the service under it (qits-399), so a door that moves an entity gets the cleanup by construction
 * and not by remembering.
 *
 * <p>Until 2026-09-08 the cleanup was in the browser instead — the refining page discarded before
 * transitioning, and only for what was then {@code ABANDONED} (now {@code DROPPED}). Every other
 * route to a resolved status (the epics board, the REST API, an agent) left the container, its
 * volume, its commissioned credential and the {@code refining/<slug>} branch allocated for good, and
 * the stranded row could not even be adopted back: {@link RefinementService#findOrCreate} refuses an
 * entity that is not {@code REPORTED}.
 *
 * <h2>Order, and why the check comes first</h2>
 *
 * <ol>
 *   <li><b>Plan</b> — {@code planTransition} refuses an illegal move, a target naming no status and
 *       an unknown entity, before anything is touched. A 409 that had already discarded a
 *       refinement would be a worse leak than the one this fixes.
 *   <li><b>Discard</b> — container, volume, credential, branch, row. A failure here throws and the
 *       entity stays where it was, which leaves a still-refining entity with a UI to retry from.
 *   <li><b>Transition</b> — last, so the entity is only made resolved once it owns nothing.
 * </ol>
 *
 * <p>Reversing steps 2 and 3 would leave a resolved entity owning a room nothing can reach. Only a
 * <em>resolving</em> move discards: {@code REPORTED→REFINED} is the scope freeze, and the entity
 * goes on being refined through it. The resolving statuses are IMPLEMENTED, VERIFIED, DONE and
 * DROPPED ({@code EntityLifecycle.resolves}), whichever direction the move comes from, and the rule
 * is the same word for word for both archetypes.
 *
 * <h2>The entity's agents are told about the move, and not from here (qits-617)</h2>
 *
 * <p>Until qits-617 this class told {@code AgentBlockSignals} {@code false} after a move off a
 * block, because every transition clears {@code blocked} and nothing else said so. That call is
 * gone: the agents now hear about <b>every</b> transition — status, title and flag together — from
 * {@code bus/EntityTransitionAnnouncer}, which {@code WorkEntityService.transition} calls after its
 * commit and therefore before this method returns. So the ordering this class used to guarantee
 * still holds — the far side has the move before any door reaches {@code
 * PhaseAdvance.afterTransition} — and a move signals once rather than twice. A move that resolves
 * the entity has already torn its refinement down, so that half finds no room and asks nothing; the
 * workspace is still told, because a resolved entity's workspace may well still stand.
 */
@ApplicationScoped
public class EntityResolutions {

  private static final Logger LOG = Logger.getLogger(EntityResolutions.class);

  @Inject WorkEntityService entities;

  @Inject RefinementService refinements;

  /**
   * A move of any lifecycle archetype, with its refinement torn down first when it resolves it. The
   * entity's agents are told by the transition's own announcement — see the class javadoc.
   */
  public WorkEntityService.Transition transition(
      Archetype archetype, String id, String target, Mover mover) {
    return transition(archetype, id, target, mover, DropOutcome.NONE);
  }

  /**
   * {@link #transition(Archetype, String, String, Mover)} stating why a drop closes the work
   * (qits-248). The preview judges the outcome's 400s too, so a drop refused for want of one has
   * discarded nothing.
   */
  public WorkEntityService.Transition transition(
      Archetype archetype, String id, String target, Mover mover, DropOutcome drop) {
    DropOutcome stated = drop == null ? DropOutcome.NONE : drop;
    WorkEntityService.PlannedTransition planned =
        entities.planTransition(archetype, id, target, mover, stated);
    if (planned.resolving()) {
      discardHeldBy(id, noun(archetype), "resolving to " + planned.target().name());
    }
    return entities.transition(archetype, id, target, mover, stated);
  }

  /**
   * The delete's half of the same rule (qits-3219): the room {@code entityId} holds is discarded
   * before the entity row goes. The room's row is keyed by the entity id with no foreign key across
   * the two persistence units, so nothing else removes it, and once the entity is gone every
   * entity-addressed refinement door 404s and the room can no longer be reached. The caller runs its
   * own refusals first, so a refused delete has discarded nothing; a failure here throws and the
   * entity stays, still reachable to retry from.
   */
  public void beforeDelete(Archetype archetype, String entityId) {
    discardHeldBy(entityId, noun(archetype), "deleted");
  }

  /**
   * The bulk transition's and the PUT's half of the same rule (qits-3441): every entity the write
   * moved into a resolving status has its room discarded. Those doors validate and write the whole
   * batch in one transaction, with no preview to act on beforehand, so the discard comes after the
   * commit rather than before it — a refused batch has discarded nothing, which is the order's
   * point. A failed discard is logged, never thrown: the write has landed, and the room stays
   * reachable through the entity's refinement doors to discard by hand.
   */
  public void afterWrite(Collection<TransitionedEntity> written) {
    for (TransitionedEntity entity : written) {
      if (entity.status() == null
          || entity.status().equals(entity.statusBefore())
          || !WorkEntityService.resolves(entity.status())) {
        continue;
      }
      try {
        discardHeldBy(entity.id(), noun(entity.archetype()), "resolved to " + entity.status());
      } catch (RuntimeException e) {
        LOG.warnf(
            e,
            "Could not discard the refinement of %s %s, resolved to %s",
            entity.archetype(),
            entity.id(),
            entity.status());
      }
    }
  }

  /** "Epic" / "Ticket", for the log line. */
  private static String noun(Archetype archetype) {
    String name = archetype.name();
    return name.charAt(0) + name.substring(1).toLowerCase(java.util.Locale.ROOT);
  }

  private void discardHeldBy(String entityId, String noun, String target) {
    Optional<Refinement> refinement = refinements.findByEntity(entityId);
    if (refinement.isPresent()) {
      LOG.infof(
          "%s %s is %s — discarding refinement %s first",
          noun, entityId, target, refinement.get().id);
      refinements.discard(refinement.get().id);
    }
  }
}
