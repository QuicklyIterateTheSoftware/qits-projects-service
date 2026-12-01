package eu.wohlben.qits.projects.dto;

import java.util.List;

/**
 * What the dependency bumps in one release request's fold moved (qits-2995, epic qits-2913): one
 * entry per pin, beside {@link ReleaseRequestCommitsDto}'s commits and {@link
 * ReleaseRequestChangesDto}'s files, so a reader sees which upstream releases — and which requests
 * and tickets — a {@code bump(…): N dependencies} commit actually brings in.
 *
 * <p>The bump commits are the fold's own commits whose subject reads {@code bump(…): N
 * dependenc…} (behind a {@code chore(…): } prefix too); what each moved is qits-maintenance's
 * record of the bump that pushed it.
 *
 * @param mergedSha the fold this list is about, null on a request whose first fold has not landed
 * @param dependencies one entry per moved pin, in commit order (newest first, as the fold lists its
 *     commits) and then in the bump's own order. Empty is a real answer.
 * @param detail why the list is empty or partial, where that needs a sentence — nothing folded yet,
 *     a fold that carries no dependency bump, or qits-maintenance not answering. Null whenever the
 *     list stands on its own.
 */
public record ReleaseRequestDependencyChangesDto(
    String mergedSha, List<ReleaseDependencyChangeDto> dependencies, String detail) {}
