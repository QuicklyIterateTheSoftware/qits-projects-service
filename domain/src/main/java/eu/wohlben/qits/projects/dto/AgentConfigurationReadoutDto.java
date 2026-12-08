package eu.wohlben.qits.projects.dto;

import java.util.List;

/**
 * What {@code GET /agent-configuration} answers: the document a container is created with, every
 * surface, <b>with no credential value in it</b> (qits-3435).
 *
 * <p>The door admits {@code qits:agent}. It used to answer {@link AgentConfigurationDocumentDto}
 * itself, so every agent token could read every MCP credential. No caller needs the value over HTTP
 * — qits-projects builds its own container's document in process — so the door answers this
 * readout instead: the same version, timestamp and surfaces, with each external server's header
 * value replaced by whether its credential is set. {@link AgentConfigurationDocumentDto} is still
 * what a container is created with, and it leaves this service only inside a container spec.
 *
 * @param version the document shape's version ({@link AgentConfigurationDocumentDto#CURRENT_VERSION})
 * @param generatedAt when this readout was taken, as an ISO-8601 instant
 * @param surfaces every surface, in listing order
 */
public record AgentConfigurationReadoutDto(
    int version, String generatedAt, List<AgentSurfaceReadoutDto> surfaces) {}
