package eu.wohlben.qits.projects.contracts.consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import eu.wohlben.qits.projects.agenthost.ContainerProxyPath;
import eu.wohlben.qits.projects.api.AgentCapabilityController.CapabilityReportRequest;
import eu.wohlben.qits.projects.api.ProjectFrontDeskController.LastAnswerResponse;
import eu.wohlben.qits.projects.api.ProjectFrontDeskController.PromptResponse;
import eu.wohlben.qits.projects.contracts.consumer.ConsumerRow.Trigger;
import java.net.URI;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.List;
import java.util.Map;

/**
 * <b>What qits-projects asks the project agent's qits-projects-daemon</b> (ticket qits-1149): its
 * harness capability report, read by {@code AgentCapabilityRelay} through the reverse tunnel once
 * the daemon has said hello; and, since qits-1572, the front desk's prompt and last answer, which
 * {@code ProjectFrontDeskController} proxies to it down the same tunnel. Every other request to the
 * daemon is a browser's, passed through verbatim by {@code ContainerProxyRoute}, and has no row here.
 *
 * <p>Since qits-2154 three more, the named agents' routes {@code ProjectAgentsController} and
 * {@code NamedAgentHost} ask through the same tunnel — {@code GET named-agents}, {@code POST
 * named-agents/{name}/prompt} and {@code GET named-agents/{name}/last-answer} — under the daemon's
 * state {@value #NAMED_AGENT_RUNNING}, which qits-projects-daemon's golden masters record from
 * 2026.1113.34426 (capability 4) on. The listing's paths are {@code $.agents[*].…}: {@code
 * NamedAgentHost} reads every entry, and the row machinery reads {@code [*]} only, never an index.
 *
 * <p>Since qits-2839 two more under the same state, {@code POST front-desk/turn} and {@code POST
 * front-desk/submit}, which the desk trigger sweep asks to confirm a typed window reached the desk's
 * transcript and to press its one lone Enter; pending until the daemon records them.
 *
 * <p>The two front-desk rows are pending until qits-projects-daemon records the state {@value
 * #FRONT_DESK_RUNNING} for {@code promptFrontDesk} and {@code getFrontDeskLastAnswer}. Their bodies
 * pass through this service verbatim, so what they consume is what this service's own OpenAPI
 * document promises its callers in turn — the non-null members of its typed records.
 *
 * <p>The relay speaks Vert.x over a loopback tunnel, which a test cannot stand up without a daemon;
 * the row's call makes the same GET with the JDK client and decodes the body exactly as {@code
 * AgentCapabilityRelay.ingest} does. The relay presents the daemon's own api token as a bearer,
 * so the row does too.
 */
final class ProjectsDaemonContract {

  static final String PROVIDER = "qits-projects-daemon";
  static final String APP = "qits-projects-daemon";

  /** The daemon's state for the front desk's two routes (qits-1572), pending its recording. */
  static final String FRONT_DESK_RUNNING = "a daemon whose front desk is running";

  /**
   * What makes the two confirmation calls (qits-2839): the desk trigger sweep's confirm step, which
   * asks whether a typed window reached the desk's transcript and sends its one lone Enter.
   */
  static final String CONFIRM_TRIGGER = "DeskTriggerSweep.confirm (each sweep pass)";

  /** The daemon's state for the named agents' three routes (qits-2154). */
  static final String NAMED_AGENT_RUNNING = "a daemon whose named agent is running";

  private ProjectsDaemonContract() {}

  static final List<ConsumerRow> ROWS =
      List.of(
          new ConsumerRow(
              PROVIDER,
              APP,
              "listAvailableAgents",
              "a daemon whose harnesses were probed",
              "GET",
              ContainerProxyPath.PREFIX + "{projectId}/agents/available",
              Map.of(),
              null,
              List.of("$.reportedBy", "$.imageVersion", "$.capabilities"),
              200,
              Trigger.schedule("AgentCapabilityRelay.relay (on the daemon's Hello)"),
              (base, p) -> {
                HttpResponse<String> response =
                    RowClients.HTTP
                        .send(
                            HttpRequest.newBuilder(
                                    URI.create(
                                        base
                                            + ContainerProxyPath.base(p.get("projectId"))
                                            + "agents/available"))
                                .header("Authorization", "Bearer " + p.get("apiToken"))
                                .GET()
                                .build(),
                            HttpResponse.BodyHandlers.ofString());
                assertEquals(200, response.statusCode());
                CapabilityReportRequest report =
                    new ObjectMapper().readValue(response.body(), CapabilityReportRequest.class);
                assertFalse(report.capabilities().isEmpty());
              },
              "GET {base}/agents/available answering 200 with reportedBy, imageVersion and"
                  + " capabilities[]")
              .withHeaders(Map.of("Authorization", "Bearer {apiToken}")),
          new ConsumerRow(
              PROVIDER,
              APP,
              "promptFrontDesk",
              FRONT_DESK_RUNNING,
              "POST",
              ContainerProxyPath.PREFIX + "{projectId}/front-desk/prompt",
              Map.of(),
              ConsumerRow.json("{\"text\":\"What is ready for dev?\"}"),
              List.of("$.commandId", "$.state", "$.delivered", "$.queued"),
              200,
              Trigger.operation("promptFrontDesk"),
              (base, p) -> {
                HttpResponse<String> response =
                    RowClients.HTTP
                        .send(
                            HttpRequest.newBuilder(
                                    URI.create(
                                        base
                                            + ContainerProxyPath.base(p.get("projectId"))
                                            + "front-desk/prompt"))
                                .header("Authorization", "Bearer " + p.get("apiToken"))
                                .header("Content-Type", "application/json")
                                .POST(
                                    HttpRequest.BodyPublishers.ofString(
                                        "{\"text\":\"What is ready for dev?\"}"))
                                .build(),
                            HttpResponse.BodyHandlers.ofString());
                assertEquals(200, response.statusCode());
                PromptResponse prompted =
                    new ObjectMapper().readValue(response.body(), PromptResponse.class);
                assertNotNull(prompted.commandId());
              },
              "POST {base}/front-desk/prompt {text} answering 200 with commandId, state, delivered,"
                  + " queued and position")
              .withHeaders(Map.of("Authorization", "Bearer {apiToken}")),
          new ConsumerRow(
              PROVIDER,
              APP,
              "getFrontDeskLastAnswer",
              FRONT_DESK_RUNNING,
              "GET",
              ContainerProxyPath.PREFIX + "{projectId}/front-desk/last-answer",
              Map.of(),
              null,
              List.of("$.commandId", "$.sessionId", "$.state"),
              200,
              Trigger.operation("getFrontDeskLastAnswer"),
              (base, p) -> {
                HttpResponse<String> response =
                    RowClients.HTTP
                        .send(
                            HttpRequest.newBuilder(
                                    URI.create(
                                        base
                                            + ContainerProxyPath.base(p.get("projectId"))
                                            + "front-desk/last-answer"))
                                .header("Authorization", "Bearer " + p.get("apiToken"))
                                .GET()
                                .build(),
                            HttpResponse.BodyHandlers.ofString());
                assertEquals(200, response.statusCode());
                LastAnswerResponse answer =
                    new ObjectMapper().readValue(response.body(), LastAnswerResponse.class);
                assertNotNull(answer.commandId());
              },
              "GET {base}/front-desk/last-answer answering 200 with commandId, sessionId, state,"
                  + " text and at")
              .withHeaders(Map.of("Authorization", "Bearer {apiToken}")),
          new ConsumerRow(
              PROVIDER,
              APP,
              "getFrontDeskTurn",
              FRONT_DESK_RUNNING,
              "POST",
              ContainerProxyPath.PREFIX + "{projectId}/front-desk/turn",
              Map.of(),
              ConsumerRow.json(
                  "{\"marker\":\"desk trigger 00000000-0000-4000-8000-00000000fd03\"}"),
              List.of("$.commandId", "$.keptCommandId", "$.takenAt", "$.queued", "$.lastPromptAt"),
              200,
              Trigger.schedule(CONFIRM_TRIGGER),
              (base, p) -> {
                HttpResponse<String> response =
                    RowClients.HTTP
                        .send(
                            HttpRequest.newBuilder(
                                    URI.create(
                                        base
                                            + ContainerProxyPath.base(p.get("projectId"))
                                            + "front-desk/turn"))
                                .header("Authorization", "Bearer " + p.get("apiToken"))
                                .header("Content-Type", "application/json")
                                .POST(
                                    HttpRequest.BodyPublishers.ofString(
                                        "{\"marker\":\"desk trigger"
                                            + " 00000000-0000-4000-8000-00000000fd03\"}"))
                                .build(),
                            HttpResponse.BodyHandlers.ofString());
                assertEquals(200, response.statusCode());
                JsonNode turn = new ObjectMapper().readTree(response.body());
                assertNotNull(turn.get("commandId"));
                assertNotNull(turn.get("takenAt"));
              },
              "POST {base}/front-desk/turn {marker} answering 200 with commandId, keptCommandId,"
                  + " takenAt, queued and lastPromptAt")
              .withHeaders(Map.of("Authorization", "Bearer {apiToken}")),
          new ConsumerRow(
              PROVIDER,
              APP,
              "submitFrontDesk",
              FRONT_DESK_RUNNING,
              "POST",
              ContainerProxyPath.PREFIX + "{projectId}/front-desk/submit",
              Map.of(),
              ConsumerRow.json("{}"),
              List.of("$.submitted"),
              200,
              Trigger.schedule(CONFIRM_TRIGGER),
              (base, p) -> {
                HttpResponse<String> response =
                    RowClients.HTTP
                        .send(
                            HttpRequest.newBuilder(
                                    URI.create(
                                        base
                                            + ContainerProxyPath.base(p.get("projectId"))
                                            + "front-desk/submit"))
                                .header("Authorization", "Bearer " + p.get("apiToken"))
                                .header("Content-Type", "application/json")
                                .POST(HttpRequest.BodyPublishers.ofString("{}"))
                                .build(),
                            HttpResponse.BodyHandlers.ofString());
                assertEquals(200, response.statusCode());
                assertNotNull(new ObjectMapper().readTree(response.body()).get("submitted"));
              },
              "POST {base}/front-desk/submit answering 200 with commandId and submitted")
              .withHeaders(Map.of("Authorization", "Bearer {apiToken}")),
          new ConsumerRow(
              PROVIDER,
              APP,
              "listNamedAgents",
              NAMED_AGENT_RUNNING,
              "GET",
              ContainerProxyPath.PREFIX + "{projectId}/named-agents",
              Map.of(),
              null,
              List.of(
                  "$.agents[*].name",
                  "$.agents[*].state",
                  "$.agents[*].commandId",
                  "$.agents[*].sessionId"),
              200,
              Trigger.operation("listAgents"),
              (base, p) -> {
                HttpResponse<String> response =
                    RowClients.HTTP
                        .send(
                            HttpRequest.newBuilder(
                                    URI.create(
                                        base
                                            + ContainerProxyPath.base(p.get("projectId"))
                                            + "named-agents"))
                                .header("Authorization", "Bearer " + p.get("apiToken"))
                                .GET()
                                .build(),
                            HttpResponse.BodyHandlers.ofString());
                assertEquals(200, response.statusCode());
                JsonNode agents = new ObjectMapper().readTree(response.body()).path("agents");
                assertFalse(agents.isEmpty());
                assertNotNull(agents.get(0).path("name").asText(null));
              },
              "GET {base}/named-agents answering 200 with agents[] of name, key, surface, state,"
                  + " commandId and sessionId")
              .withHeaders(Map.of("Authorization", "Bearer {apiToken}")),
          new ConsumerRow(
              PROVIDER,
              APP,
              "promptNamedAgent",
              NAMED_AGENT_RUNNING,
              "POST",
              ContainerProxyPath.PREFIX + "{projectId}/named-agents/{name}/prompt",
              Map.of(),
              ConsumerRow.json("{\"text\":\"Pitch a calmer header.\"}"),
              List.of("$.commandId", "$.state", "$.delivered", "$.queued"),
              200,
              Trigger.operation("promptAgent"),
              (base, p) -> {
                HttpResponse<String> response =
                    RowClients.HTTP
                        .send(
                            HttpRequest.newBuilder(
                                    URI.create(
                                        base
                                            + ContainerProxyPath.base(p.get("projectId"))
                                            + "named-agents/"
                                            + p.get("name")
                                            + "/prompt"))
                                .header("Authorization", "Bearer " + p.get("apiToken"))
                                .header("Content-Type", "application/json")
                                .POST(
                                    HttpRequest.BodyPublishers.ofString(
                                        "{\"text\":\"Pitch a calmer header.\"}"))
                                .build(),
                            HttpResponse.BodyHandlers.ofString());
                assertEquals(200, response.statusCode());
                assertNotNull(
                    new ObjectMapper().readTree(response.body()).path("commandId").asText(null));
              },
              "POST {base}/named-agents/{name}/prompt {text} answering 200 with commandId, state,"
                  + " delivered, queued and position")
              .withHeaders(Map.of("Authorization", "Bearer {apiToken}")),
          new ConsumerRow(
              PROVIDER,
              APP,
              "getNamedAgentLastAnswer",
              NAMED_AGENT_RUNNING,
              "GET",
              ContainerProxyPath.PREFIX + "{projectId}/named-agents/{name}/last-answer",
              Map.of(),
              null,
              List.of("$.commandId", "$.sessionId", "$.state"),
              200,
              Trigger.operation("getAgentLastAnswer"),
              (base, p) -> {
                HttpResponse<String> response =
                    RowClients.HTTP
                        .send(
                            HttpRequest.newBuilder(
                                    URI.create(
                                        base
                                            + ContainerProxyPath.base(p.get("projectId"))
                                            + "named-agents/"
                                            + p.get("name")
                                            + "/last-answer"))
                                .header("Authorization", "Bearer " + p.get("apiToken"))
                                .GET()
                                .build(),
                            HttpResponse.BodyHandlers.ofString());
                assertEquals(200, response.statusCode());
                assertNotNull(
                    new ObjectMapper().readTree(response.body()).path("commandId").asText(null));
              },
              "GET {base}/named-agents/{name}/last-answer answering 200 with commandId, sessionId,"
                  + " state, text and at")
              .withHeaders(Map.of("Authorization", "Bearer {apiToken}")));
}
