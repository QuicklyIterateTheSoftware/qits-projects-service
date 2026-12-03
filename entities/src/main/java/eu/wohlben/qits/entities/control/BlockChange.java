package eu.wohlben.qits.entities.control;

import eu.wohlben.qits.entities.entity.Archetype;
import java.time.Instant;
import java.util.List;

/**
 * <b>A committed change of a row's explicit block flag</b> (qits-2674), as {@link BlockAnnouncer}
 * is told it: the row's post-state, what was said about it and who wrote it.
 *
 * @param entityId the row
 * @param projectId its project
 * @param archetype its archetype — an epic or a ticket, the two kinds a block stands on
 * @param number its per-project number
 * @param qualifiedId {@code <project-slug>-<number>}, or null when the slug could not be read
 * @param status its status as the transaction left it
 * @param blocked the flag now
 * @param reason the stated blocker of a block, the stated reason of an unblock (null when none was
 *     given), or {@code cleared by transition to <STATUS>} for a transition's clear
 * @param changedBy the principal of the (last) write
 * @param changedAt when the transaction committed
 * @param createdBy the principal that filed the row (qits-3085), null when unrecorded
 * @param neededBy the root items ({@code auditRootOf}) of every item whose needs name the row,
 *     distinct and in the needs' order (qits-3085) — who is waiting on it; empty when none
 */
public record BlockChange(
    String entityId,
    String projectId,
    Archetype archetype,
    long number,
    String qualifiedId,
    String status,
    boolean blocked,
    String reason,
    String changedBy,
    Instant changedAt,
    String createdBy,
    List<String> neededBy) {

  public BlockChange {
    neededBy = neededBy == null ? List.of() : List.copyOf(neededBy);
  }
}
