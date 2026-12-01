package eu.wohlben.qits.projects.dto;

import java.util.List;

/**
 * One pin a bump commit in a release request's fold moved (qits-2995).
 *
 * @param commitSha the bump commit that moved it
 * @param ecosystem {@code maven}, {@code npm}, …
 * @param manifestPath the manifest the pin is written in, relative to the repository root
 * @param name the pinned coordinate
 * @param from the version the pin moved away from
 * @param to the version it moved to
 * @param upstreamRepository the repository that releases {@code name}, null for an outside package
 * @param versions the releases of that repository the move pulled in, oldest first; empty for an
 *     outside package
 */
public record ReleaseDependencyChangeDto(
    String commitSha,
    String ecosystem,
    String manifestPath,
    String name,
    String from,
    String to,
    String upstreamRepository,
    List<ReleaseDependencyVersionDto> versions) {}
