package eu.wohlben.qits.projects.refinementhost;

import eu.wohlben.qits.entities.control.EntityDispatchService;
import eu.wohlben.qits.entities.entity.WorkEntity;
import eu.wohlben.qits.projects.bus.RefinementRoomAnnouncer;
import eu.wohlben.qits.projects.entity.Refinement;
import eu.wohlben.qits.projects.persistence.RefinementRepository;
import io.quarkus.narayana.jta.QuarkusTransaction;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;
import java.util.Optional;
import org.jboss.logging.Logger;

/**
 * A refinement room's changes on qits-events (qits-3088): each becomes one {@code
 * RefinementRoomChanged}, so a page that may hold only the one shared domain-event subscription can
 * follow a room without reading the room's own stream.
 *
 * <p><b>Two ways in.</b> {@link #onHint} is called by {@link RefinementEventBroadcaster} for every
 * hint its debounce lets through — whether or not anybody watches the room's stream — so the event
 * goes out at every place the room's stream emits, at the same rate: a burst of draft saves is one
 * event a second at most. {@link #announce(Refinement, Kind)} is called directly for what that
 * stream never carried: the room opened or discarded ({@link Kind#ROOM}) and its session's command
 * moving ({@link Kind#CHAT}).
 *
 * <p><b>Never throws and never blocks its caller</b>: the row read and the publish run on a virtual
 * thread of their own, so neither the debounce scheduler nor a request waits on the database or the
 * bus, and a failure is a debug line. The event is a courtesy like the hint: a page re-reads on
 * (re)connect anyway.
 */
@ApplicationScoped
public class RefinementRoomEvents {

  private static final Logger LOG = Logger.getLogger(RefinementRoomEvents.class);

  /** What moved, as the event's {@code kind} spells it. */
  public enum Kind {
    /** The room was opened or discarded: re-read whether the item has a room. */
    ROOM,
    /** Its session's state, detail or demand moved: re-read the room. */
    SESSION,
    /** The command its conversation runs on moved: re-attach the chat. */
    CHAT,
    /** The prompt draft was saved or thrown away. */
    DRAFT,
    /** The prompt attachments (the room's images) changed. */
    IMAGES,
    /** The designs changed. */
    DESIGNS
  }

  @Inject RefinementRepository store;

  @Inject EntityDispatchService entities;

  @Inject Instance<RefinementRoomAnnouncer> announcer;

  /**
   * The kind a hint topic announces, or null for a topic that is not a room change of its own —
   * {@code GIT_STATUS} and {@code FILES}, which nothing on a session room fires.
   */
  static Kind kindOf(RefinementChangeHint.Topic topic) {
    return switch (topic) {
      case PROCESS -> Kind.SESSION;
      case AGENT_ACTIVITY, COMMANDS -> Kind.CHAT;
      case PROMPT_DRAFT -> Kind.DRAFT;
      case PROMPT_ATTACHMENTS -> Kind.IMAGES;
      case DESIGNS -> Kind.DESIGNS;
      case GIT_STATUS, FILES -> null;
    };
  }

  /** The room's stream emitted {@code topic} for {@code refinementId}: announce it. */
  void onHint(Long refinementId, RefinementChangeHint.Topic topic) {
    Kind kind = topic == null ? null : kindOf(topic);
    if (refinementId == null || kind == null || announcer.isUnsatisfied()) {
      return;
    }
    run(
        () -> {
          Optional<Refinement> room =
              QuarkusTransaction.requiringNew().call(() -> store.findByIdOptional(refinementId));
          room.ifPresent(found -> publish(found, kind));
        },
        refinementId,
        kind);
  }

  /**
   * {@code room} changed in a way its stream does not carry. The row is taken as handed in, so a
   * discard announces the row it has just deleted.
   */
  public void announce(Refinement room, Kind kind) {
    if (room == null || room.id == null || kind == null || announcer.isUnsatisfied()) {
      return;
    }
    run(() -> publish(room, kind), room.id, kind);
  }

  private void publish(Refinement room, Kind kind) {
    announcer
        .get()
        .onRoomChanged(room.projectId, room.entityId, entityOf(room.entityId), room.id, kind.name());
  }

  /** The refined item, or null: only the qualified id is read off it, and that is a decoration. */
  private WorkEntity entityOf(String entityId) {
    try {
      return entityId == null ? null : entities.fresh(entityId);
    } catch (RuntimeException e) {
      LOG.debugf(e, "Could not read refined item %s", entityId);
      return null;
    }
  }

  private static void run(Runnable body, Long refinementId, Kind kind) {
    Thread.ofVirtual()
        .name("qits-refinement-room-event")
        .start(
            () -> {
              try {
                body.run();
              } catch (RuntimeException e) {
                LOG.debugf(
                    e, "Could not announce refinement %s's %s change", refinementId, kind);
              }
            });
  }
}
