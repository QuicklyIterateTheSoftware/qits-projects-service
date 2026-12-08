package eu.wohlben.qits.projects.dto;

import java.util.List;

/**
 * One surface of {@link AgentConfigurationReadoutDto}: its configuration exactly as the editor reads
 * it, and its attached external MCP servers <b>without their credential values</b> (qits-3435).
 *
 * @param configuration the surface's configuration
 * @param externalMcpServers the attached catalog entries in attachment order, each saying whether its
 *     credential is set and never what it is; empty when the surface attaches none
 */
public record AgentSurfaceReadoutDto(
    AgentSurfaceConfigurationDto configuration, List<AgentMcpServerReadoutDto> externalMcpServers) {}
