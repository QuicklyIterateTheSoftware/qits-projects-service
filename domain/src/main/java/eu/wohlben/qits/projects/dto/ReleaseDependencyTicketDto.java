package eu.wohlben.qits.projects.dto;

/**
 * One work item an upstream release's changelog names (qits-2995).
 *
 * @param qualifiedId {@code <project slug>-<number>}, as the changelog spells it
 * @param title the item's title as it reads now, null where no such item is known here
 * @param projectSlug the item's project, for a link to it; null where no such item is known here
 */
public record ReleaseDependencyTicketDto(String qualifiedId, String title, String projectSlug) {}
