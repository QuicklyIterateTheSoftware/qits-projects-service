package eu.wohlben.qits.projects.dto;

import java.util.List;

/**
 * One upstream release a bump pulled in (qits-2995).
 *
 * @param version the released version
 * @param releaseRequestQualifiedId the release request that released it, null where none was
 *     recorded
 * @param releaseRequestProjectSlug the project of the repository that released it, for a link to
 *     that request; null where no repository by the upstream's name is known here
 * @param ticketsRead whether the release's changelog was read at all — false means the tickets are
 *     unknown, not that there were none
 * @param tickets the work items the changelog names
 */
public record ReleaseDependencyVersionDto(
    String version,
    String releaseRequestQualifiedId,
    String releaseRequestProjectSlug,
    boolean ticketsRead,
    List<ReleaseDependencyTicketDto> tickets) {}
