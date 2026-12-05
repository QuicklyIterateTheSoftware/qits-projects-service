package eu.wohlben.qits.projects.contracts.consumer;

import static org.junit.jupiter.api.Assertions.assertFalse;

import eu.wohlben.qits.projects.contracts.consumer.ConsumerRow.Trigger;
import eu.wohlben.qits.projects.control.GitHostBearer;
import eu.wohlben.qits.projects.wiring.HttpGitHostToggles;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * <b>What qits-projects asks qits-toggles</b> (qits-3142): the three githost toggles it follows,
 * read through {@link HttpGitHostToggles}. One row per slug, so each slug stands in the pact's
 * request path and qits-toggles' retirement run sees it used. Removed with the toggles, qits-3168.
 *
 * <ul>
 *   <li>{@code githost-go-agent-reads} — a desk's clone base, read when its spec is composed;
 *   <li>{@code githost-go-api-reads} — the REST reads of the git host and the mirror's fetches;
 *   <li>{@code githost-go-writes} — pushes, repository-changing calls and a desk's push base.
 * </ul>
 *
 * <p>The client sends {@code Bearer <token>}: the state's {@code authorization} names the token.
 * The answer is a bare JSON boolean, bound by consuming {@code $}: a boolean by type, the recorded
 * {@code false} as its example (qits-3173); the client reads anything but {@code true} as off.
 */
final class TogglesContract {

  static final String PROVIDER = "qits-toggles-service";
  static final String APP = "qits-toggles";

  private TogglesContract() {}

  private static HttpGitHostToggles toggles(String base, Map<String, String> p) {
    String token = p.get("authorization").substring("Bearer ".length());
    GitHostBearer bearer = () -> Optional.of(token);
    return Fields.with(
        new HttpGitHostToggles(RowClients.clients()),
        "togglesUrl",
        Optional.of(base),
        "bearer",
        bearer);
  }

  private static ConsumerRow row(String slug, Trigger trigger) {
    return new ConsumerRow(
            PROVIDER,
            APP,
            "getToggleBoolean",
            "toggle " + slug + " is declared",
            "GET",
            "/toggles/api/toggle/{slug}/boolean",
            Map.of(),
            null,
            List.of("$"),
            200,
            trigger,
            (base, p) -> assertFalse(toggles(base, p).on(p.get("slug"))),
            "GET /toggles/api/toggle/" + slug + "/boolean answering 200")
        .withHeaders(Map.of("Authorization", "{authorization}"));
  }

  static final List<ConsumerRow> ROWS =
      List.of(
          row("githost-go-agent-reads", Trigger.schedule("DeskLeases.start")),
          row("githost-go-api-reads", Trigger.schedule("ReleaseRequests.fold")),
          row("githost-go-writes", Trigger.schedule("GitHostReleaseExecutor.release")));
}
