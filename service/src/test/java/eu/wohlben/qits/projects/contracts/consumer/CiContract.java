package eu.wohlben.qits.projects.contracts.consumer;

import eu.wohlben.qits.projects.contracts.consumer.ConsumerRow.Trigger;
import eu.wohlben.qits.projects.control.ReleaseDecisions;
import eu.wohlben.qits.projects.releasehost.HttpActiveBuilds;
import eu.wohlben.qits.projects.releasehost.HttpCiRunLineage;
import eu.wohlben.qits.projects.releasehost.HttpPipelinePhaseReruns;
import eu.wohlben.qits.projects.releasehost.HttpPublishRuns;
import eu.wohlben.qits.projects.releasehost.HttpQaRunCancellations;
import eu.wohlben.qits.projects.releasehost.HttpReleaseDecisions;
import eu.wohlben.qits.projects.releasehost.IdpCiBearer;
import eu.wohlben.qits.projects.releasehost.TestCiBearers;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import static eu.wohlben.qits.projects.contracts.consumer.ConsumerRow.json;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * <b>What qits-projects asks qits-ci</b> (ticket qits-1149): the release record, the release
 * phase, the active runs, one run's lineage, and the two asks a release request makes of its runs.
 * Every client here calls with an {@link IdpCiBearer} that presents a fixed machine token — the only
 * credential these hops send (qits-1332); it is not part of the contract.
 *
 * <p>The {@code listRunReports} row (qits-1920) — a red run's stale outputs, read before its
 * rejection — stays pending until the pinned qits-ci golden masters record the state {@value
 * #STALE_OUTPUTS}; until then no pact interaction is written for it.
 */
final class CiContract {

  static final String PROVIDER = "qits-ci-service";
  static final String APP = "qits-ci";

  /** qits-ci's state for the stale-outputs read (qits-1920), pending its recording. */
  static final String STALE_OUTPUTS = "a failed qa run with stale outputs";

  /**
   * The qits-ci state the finalization sweep's missing-publish ask needs (qits-3655), not recorded
   * yet: a released request with a recorded release and a publish run (any status), so {@code POST
   * /ci/api/runs/rerun} with {@code phase RELEASE} and {@code onlyIfMissing: true} answers 409. Until
   * a golden-masters bump brings it in, {@code HttpPipelinePhaseReruns#askMissingPublish} is named in
   * {@code ConsumerCallCoverageTest.EXCLUDED} rather than given a row on invented data.
   */
  static final String MISSING_PUBLISH_RUN = "a released request that already has a publish run";

  private CiContract() {}

  private static <T> T ci(T client, String base) {
    return Fields.with(client, "ciUrl", Optional.of(base), "bearer", TestCiBearers.machine());
  }

  private static ConsumerRow row(
      String operationId,
      String state,
      String method,
      String path,
      Map<String, String> query,
      String body,
      List<String> consumes,
      int status,
      Trigger trigger,
      ConsumerRow.Call call,
      String needs) {
    return new ConsumerRow(
        PROVIDER, APP, operationId, state, method, path, query, body == null ? null : json(body),
        consumes, status, trigger, call, needs);
  }

  static final List<ConsumerRow> ROWS =
      List.of(
          row(
              "listReleaseArtifacts",
              "a released version with artifact decisions",
              "GET",
              "/ci/api/repositories/{repositoryId}/releases/{version}/artifacts",
              Map.of(),
              null,
              List.of(
                  "$.artifacts[*].type",
                  "$.artifacts[*].name",
                  "$.artifacts[*].decision",
                  "$.artifacts[*].unchangedSince"),
              200,
              Trigger.operation("getReleaseRequestArtifacts"),
              (base, p) -> {
                ReleaseDecisions.Answer answer =
                    ci(new HttpReleaseDecisions(RowClients.clients()), base).of(p.get("repositoryId"), p.get("version"));
                assertTrue(answer.ok(), answer.failure());
                assertFalse(answer.decisions().isEmpty());
              },
              "artifacts[] with type, name, decision and unchangedSince for a released version"),
          row(
              "cancelReleaseRequestRuns",
              "a release request with runs in flight",
              "POST",
              "/ci/api/runs/cancellations",
              Map.of(),
              "{\"repoId\":\"{repositoryId}\",\"releaseRequestId\":\"{releaseRequestId}\"}",
              List.of(),
              202,
              Trigger.operation("withdrawReleaseRequest"),
              (base, p) ->
                  ci(new HttpQaRunCancellations(RowClients.clients()), base)
                      .cancelRunsOf(p.get("repositoryId"), p.get("releaseRequestId")),
              "POST /ci/api/runs/cancellations answering 202"),
          row(
              "cancelReleaseRequestRuns",
              "a release request with runs in flight",
              "POST",
              "/ci/api/runs/cancellations",
              Map.of(),
              "{\"repoId\":\"{repositoryId}\",\"releaseRequestId\":\"{releaseRequestId}\","
                  + "\"phase\":\"RELEASE_REQUEST\"}",
              List.of(),
              202,
              Trigger.schedule("ReleaseRequests.remerge (a source moved during QA)"),
              (base, p) ->
                  ci(new HttpQaRunCancellations(RowClients.clients()), base)
                      .cancelQaRunsOf(p.get("repositoryId"), p.get("releaseRequestId")),
              "POST /ci/api/runs/cancellations with phase RELEASE_REQUEST answering 202"),
          row(
              "rerunReleaseRequestPhase",
              "a release request whose QA run failed",
              "POST",
              "/ci/api/runs/rerun",
              Map.of(),
              "{\"repoId\":\"{repositoryId}\",\"releaseRequestId\":\"{releaseRequestId}\","
                  + "\"phase\":\"RELEASE_REQUEST\"}",
              List.of("$.runId"),
              202,
              Trigger.operation("rerunReleasePipelinePhase"),
              (base, p) -> {
                String runId =
                    ci(new HttpPipelinePhaseReruns(RowClients.clients()), base)
                        .rerun(p.get("repositoryId"), p.get("releaseRequestId"), "RELEASE_REQUEST");
                assertFalse(runId.isBlank());
              },
              "POST /ci/api/runs/rerun answering 202 with runId"),
          row(
              "getRun",
              "a failed run that retries another",
              "GET",
              "/ci/api/runs/{runId}",
              Map.of(),
              null,
              List.of("$.retryOfRunId"),
              200,
              Trigger.event("BuildFailed"),
              (base, p) ->
                  assertTrue(
                      ci(new HttpCiRunLineage(RowClients.clients()), base).retryOfRunId(p.get("runId")).isPresent()),
              "GET /ci/api/runs/{runId} answering 200 with retryOfRunId set"),
          row(
              "listRunReports",
              STALE_OUTPUTS,
              "GET",
              "/ci/api/runs/{runId}/reports",
              Map.of(),
              null,
              List.of("$.reports[*].kind", "$.reports[*].highlights[*].text"),
              200,
              Trigger.event("BuildFailed"),
              (base, p) ->
                  assertTrue(
                      ci(new HttpCiRunLineage(RowClients.clients()), base)
                          .findings(p.get("runId"))
                          .staleKinds()
                          .contains("cli-tapes")),
              "GET /ci/api/runs/{runId}/reports answering 200 with a stale-outputs report whose"
                  + " highlights read stale outputs: cli-tapes"),
          row(
              "getReleasePhase",
              "a repository that declares a release phase",
              "GET",
              "/ci/api/repositories/{repositoryId}/release-phase",
              Map.of("rev", "{rev}"),
              null,
              List.of("$.declared"),
              200,
              Trigger.schedule("ReleaseFinalization.releasedTree"),
              (base, p) ->
                  assertTrue(
                      ci(new HttpPublishRuns(RowClients.clients()), base)
                          .declaredFor(p.get("repositoryId"), p.get("rev"))
                          .isPresent()),
              "GET .../release-phase?rev={rev} answering 200 with a boolean declared"),
          row(
              "listActiveRuns",
              "a commit with a run in flight",
              "GET",
              "/ci/api/runs/active",
              Map.of(),
              null,
              List.of("$.runs[*].repoId", "$.runs[*].commitSha"),
              200,
              Trigger.operation("getReleaseRequest"),
              (base, p) ->
                  assertTrue(
                      ci(new HttpActiveBuilds(RowClients.clients()), base)
                              .activeFor(p.get("repositoryId"), p.get("commitSha"))
                              .orElseThrow()
                          >= 1),
              "GET /ci/api/runs/active answering 200 with runs[] holding {repositoryId} at"
                  + " {commitSha}"));
}
