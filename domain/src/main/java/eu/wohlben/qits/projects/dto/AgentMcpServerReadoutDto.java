package eu.wohlben.qits.projects.dto;

import java.util.List;

/**
 * An attached external MCP server as {@code GET /agent-configuration} answers it: everything a
 * container would be handed <b>except the credential's value</b>, which is replaced by whether one
 * is set (qits-3435).
 *
 * <p>The door admits {@code qits:agent}, so every agent token can read it. It used to answer {@link
 * AgentResolvedMcpServerDto}, header value included, which handed every agent every MCP credential.
 * Nothing calls the door for the value — this service builds its own container's document in
 * process — so the door keeps the shape an operator needs to check a configuration and loses the
 * secret. {@link AgentResolvedMcpServerDto} stays the one shape that carries a value, and it now
 * travels only into a container spec.
 *
 * @param key the key this server renders under
 * @param url the http(s) URL, verbatim from the catalog
 * @param headerName the header a container would send; empty when the server takes no credential
 * @param credentialSet whether the referenced credential is set in the store; false when the server
 *     takes no credential, and false when it is missing — which a container's document build would
 *     refuse, naming the key
 * @param allowedTools the tools pre-approved on this server
 */
public record AgentMcpServerReadoutDto(
    String key, String url, String headerName, boolean credentialSet, List<String> allowedTools) {}
