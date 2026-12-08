package eu.wohlben.qits.projects.contracts;

import static org.junit.jupiter.api.Assertions.fail;

import au.com.dius.pact.core.model.Interaction;
import au.com.dius.pact.core.model.Pact;
import au.com.dius.pact.core.model.ProviderState;
import au.com.dius.pact.provider.VerificationFailureType;
import au.com.dius.pact.provider.VerificationResult;
import au.com.dius.pact.provider.junit5.HttpTestTarget;
import au.com.dius.pact.provider.junit5.PactVerificationContext;
import au.com.dius.pact.provider.junit5.PactVerificationInvocationContextProvider;
import au.com.dius.pact.provider.junitsupport.Provider;
import au.com.dius.pact.provider.junitsupport.State;
import au.com.dius.pact.provider.junitsupport.loader.PactSource;
import eu.wohlben.qits.projects.security.FakeSessionIntrospection;
import eu.wohlben.qits.projects.security.PersonCheck;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import java.io.IOException;
import java.net.URL;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.apache.hc.core5.http.ClassicHttpRequest;
import org.apache.hc.core5.http.ContentType;
import org.apache.hc.core5.http.HttpEntity;
import org.apache.hc.core5.http.io.entity.ByteArrayEntity;
import org.apache.hc.core5.http.io.entity.EntityUtils;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.TestTemplate;
import org.junit.jupiter.api.extension.ExtendWith;

/**
 * <b>Verifies every consumer's pact against the running provider</b> (epic qits-546).
 *
 * <p>The pacts come off the test classpath, never out of this tree: each consumer publishes its
 * pact against qits-projects as a jar ({@code pacts/<consumer>_qits-projects-service.json}, both
 * repository names), this repo pins that jar as a test dependency, and qits-maintenance bumps the
 * pin when the consumer releases a changed pact. {@link ClasspathPactLoader} finds them all; an
 * empty classpath fails rather than skipping.
 *
 * <p>Each interaction runs as one {@code @TestTemplate} invocation against this {@code @QuarkusTest}
 * application over real HTTP ({@link HttpTestTarget} at the test port), as {@link
 * ContractBearers#consumerCaller()} where the pact carries no credential, exactly as {@link
 * GoldenMasterRecordingTest}'s REST-assured calls run.
 *
 * <p><b>Ordering.</b> {@code PlatformStateReset} is a Quarkus before-each callback, so it runs in
 * JUnit's before-each phase; pact-jvm runs the {@code @State} methods in the before-TEST-EXECUTION
 * phase, after every before-each. So the reset truncates first and the state seeds after it, per
 * interaction. The states assume nothing about the database either way.
 *
 * <p><b>States.</b> Every {@code @State} method delegates to {@link ProviderStates} and returns its
 * parameter map, which is what pact-jvm feeds the pact's {@code ProviderState} generators — so
 * {@code ${repositoryId}} becomes the id this run created. pact-jvm cannot dispatch every name to
 * one generic handler (a {@code @State} names its states as compile-time constants and is not told
 * which one it is running), so there is one method per state, and an explicit check in {@link
 * #target} that fails an unknown state with its name and its consumer before pact-jvm gets to it.
 * Adding a state to the registry means adding its one-line method here.
 *
 * <p><b>The request, as the consumer's caller sends it</b> ({@link #asTheConsumerSendsIt}). Two
 * things pact-jvm cannot do for us are done to the prepared request, and nothing else is: neither
 * touches a response or a matching rule.
 *
 * <ul>
 *   <li><b>A browser rides a person's session.</b> An interaction whose {@code qits-trigger.kind} is
 *       {@code ui} is a click in a browser, which carries a session cookie — what lets a person's
 *       door (scheduling, qits-887) answer as it does for them, and
 *       exactly what {@link GoldenMasterRecordingTest} sends when it records the answer the consumer
 *       wrote against. Any other trigger (a CLI command, a service's schedule) calls as the plain
 *       consumer caller. A state that returns an {@code authorization} param
 *       grants it ({@link ContractBearers}), so the pact's {@code Authorization} header arrives as the machine identity the edge
 *       forwards.
 *   <li><b>State-param stand-ins in the body are this run's values</b> ({@link
 *       StateParamRequestBody}): a member name or value that is exactly a param's pinned example, or
 *       the golden masters' own {@code "{name}"} placeholder, becomes what the {@code @State}
 *       returned — the {@code ProviderState} generator a JSON key cannot carry ({@code
 *       transitionWork}'s body is keyed by qualified id).
 * </ul>
 *
 * <p><b>References.</b> {@link #target} also fails an interaction that lacks {@code
 * comments.references.qits-call} or {@code qits-trigger}; the verification itself ignores them.
 *
 * <p><b>A pact this provider cannot honour fails, it is never skipped</b> (qits-3241). That
 * holds for a pinned pact and for every deployed or rollback version the gate fetches alike: the
 * fix is the consumer's, never a provider bent to the pact, and never a skip list.
 *
 * <p><b>Integration.</b> Plain pact-jvm, not the Quarkiverse {@code quarkus-pact-provider}
 * extension: its newest release is built against Quarkus 3.14.1 and pins pact-jvm 4.6.17 (the
 * consumers write with 4.6.21), and it puts {@code quarkus-kotlin} into the test application. All
 * it adds is parent-first class loading for pact's classes.
 */
@QuarkusTest
@Provider(ConsumerPactVerificationTest.PROVIDER)
@PactSource(ClasspathPactLoader.class)
class ConsumerPactVerificationTest {

  /**
   * The provider as a consumer pact names it: the repository name. The golden-master index keeps
   * the application name ({@link GoldenMasterRecordingTest#PROVIDER}).
   */
  static final String PROVIDER = "qits-projects-service";

  static {
    // pact-jvm reports usage metrics over the network unless told not to; a test never should.
    System.setProperty("pact_do_not_track", "true");
  }

  @Inject ProviderStates states;

  @TestHTTPResource("/")
  URL base;

  @BeforeEach
  void target(PactVerificationContext context, Pact pact, Interaction interaction) {
    String consumer = pact.getConsumer().getName();
    for (ProviderState state : interaction.getProviderStates()) {
      if (!states.names().contains(state.getName())) {
        fail(
            "Consumer '"
                + consumer
                + "' needs the provider state '"
                + state.getName()
                + "' (interaction '"
                + interaction.getDescription()
                + "'), which qits-projects does not answer for — it answers for "
                + states.names());
      }
    }
    // THE REFERENCES. pact-jvm's verification ignores comments.references; this does not. Every
    // interaction must say which provider operation it calls (qits-call) and what on the consumer's
    // side triggers it (qits-trigger), so a consumer that drops them is caught at the provider too.
    var references = interaction.getComments().get("references");
    for (String key : List.of("qits-call", "qits-trigger")) {
      if (references == null || !references.isObject() || !references.asObject().has(key)) {
        fail(
            "Consumer '"
                + consumer
                + "' interaction '"
                + interaction.getDescription()
                + "' carries no comments.references."
                + key);
      }
    }
    context.setTarget(new HttpTestTarget(base.getHost(), base.getPort()));
  }

  @TestTemplate
  @ExtendWith(PactVerificationInvocationContextProvider.class)
  void consumerPactHolds(PactVerificationContext context, ClassicHttpRequest request)
      throws IOException {
    try {
      asTheConsumerSendsIt(context, request);
      context.verifyInteraction();
    } catch (AssertionError failed) {
      throw new AssertionError(failed.getMessage() + mismatches(context), failed);
    } finally {
      states.cleanUp();
    }
  }

  /**
   * What pact-jvm's own message leaves out (qits-2728): each failure of this interaction, so a red
   * run names the path and the two values in the test report rather than "enable the console
   * reporter". A CI run keeps the report, not the console.
   */
  private static String mismatches(PactVerificationContext context) {
    StringBuilder found = new StringBuilder();
    for (VerificationResult.Failed result : context.getTestExecutionResult()) {
      for (var entry : result.getFailures().entrySet()) {
        for (VerificationFailureType failure : entry.getValue()) {
          found.append(System.lineSeparator()).append("  - ").append(failure.description());
          if (failure.hasException() && failure.getException() != null) {
            found.append(" (").append(failure.getException()).append(')');
          }
        }
      }
    }
    return found.length() == 0 ? "" : System.lineSeparator() + "Mismatches:" + found;
  }

  /** The two things done to the prepared request — see the class comment. Nothing else. */
  private static void asTheConsumerSendsIt(
      PactVerificationContext context, ClassicHttpRequest request) throws IOException {
    Interaction interaction = context.getInteraction();
    var trigger = interaction.getComments().get("references").asObject().get("qits-trigger");
    var kind = trigger.isObject() ? trigger.asObject().get("kind") : null;
    if (kind != null && kind.isString() && "ui".equals(kind.asString())) {
      request.addHeader(
          "Cookie", PersonCheck.SESSION_COOKIE + "=" + FakeSessionIntrospection.admin("dev"));
    }
    if (!request.containsHeader("Authorization")) {
      // An interaction without a credential of its own is the consumer's caller, named rather than
      // left to a forward-auth dev user (epic qits-543).
      request.setHeader("Authorization", ContractBearers.consumerCaller());
    }

    HttpEntity entity = request.getEntity();
    if (entity == null) {
      return;
    }
    Map<String, Object> pinned = new HashMap<>();
    interaction.getProviderStates().forEach(state -> pinned.putAll(state.getParams()));
    Map<String, Object> executed = context.getExecutionContext();
    Object returned = executed == null ? null : executed.get("providerState");
    if (!(returned instanceof Map<?, ?> stateValues)) {
      return;
    }
    @SuppressWarnings("unchecked")
    Map<String, ?> values = (Map<String, ?>) stateValues;
    var rewritten = StateParamRequestBody.rewrite(EntityUtils.toByteArray(entity), pinned, values);
    if (rewritten != null) {
      request.setEntity(
          new ByteArrayEntity(
              rewritten.body(),
              entity.getContentType() == null
                  ? ContentType.APPLICATION_JSON
                  : ContentType.parse(entity.getContentType())));
    }
  }

  // --- the states: each one line into the registry -------------------------------------------

  @State(ProviderStates.A_TICKET_ITS_AGENT_IS_WAITING_ON)
  Map<String, String> aTicketItsAgentIsWaitingOn() {
    return states.params(ProviderStates.A_TICKET_ITS_AGENT_IS_WAITING_ON);
  }

  @State(ProviderStates.A_TICKET_ITS_AGENT_WAITS_ON_A_DECLARED_WAIT)
  Map<String, String> aTicketItsAgentWaitsOnADeclaredWait() {
    return states.params(ProviderStates.A_TICKET_ITS_AGENT_WAITS_ON_A_DECLARED_WAIT);
  }

  @State(ProviderStates.A_TICKET_WITH_A_COMMENT)
  Map<String, String> aTicketWithAComment() {
    return states.params(ProviderStates.A_TICKET_WITH_A_COMMENT);
  }

  @State(ProviderStates.A_TICKET_THAT_NEEDS_ANOTHER)
  Map<String, String> aTicketThatNeedsAnother() {
    return states.params(ProviderStates.A_TICKET_THAT_NEEDS_ANOTHER);
  }

  @State(ProviderStates.AN_EPIC_WITH_A_SKETCH_TO_INLINE)
  Map<String, String> anEpicWithASketchToInline() {
    return states.params(ProviderStates.AN_EPIC_WITH_A_SKETCH_TO_INLINE);
  }

  @State(ProviderStates.A_TICKET_WITH_A_DESIGN)
  Map<String, String> aTicketWithADesign() {
    return states.params(ProviderStates.A_TICKET_WITH_A_DESIGN);
  }

  @State(ProviderStates.A_PROJECT_EXISTS)
  Map<String, String> aProjectExists() {
    return states.params(ProviderStates.A_PROJECT_EXISTS);
  }

  @State(ProviderStates.TWO_PROJECTS_EXIST)
  Map<String, String> twoProjectsExist() {
    return states.params(ProviderStates.TWO_PROJECTS_EXIST);
  }

  @State(ProviderStates.NO_PROJECTS_EXIST)
  Map<String, String> noProjectsExist() {
    return states.params(ProviderStates.NO_PROJECTS_EXIST);
  }

  @State(ProviderStates.A_PROJECT_WITH_ONE_REPOSITORY)
  Map<String, String> aProjectWithOneRepository() {
    return states.params(ProviderStates.A_PROJECT_WITH_ONE_REPOSITORY);
  }

  @State(ProviderStates.A_PROJECT_WITH_3_REPOSITORIES)
  Map<String, String> aProjectWith3Repositories() {
    return states.params(ProviderStates.A_PROJECT_WITH_3_REPOSITORIES);
  }

  @State(ProviderStates.A_PROJECT_WITH_REFINED_WORK)
  Map<String, String> aProjectWithRefinedWork() {
    return states.params(ProviderStates.A_PROJECT_WITH_REFINED_WORK);
  }

  @State(ProviderStates.A_PROJECT_WITH_WORK_TO_BRIEF)
  Map<String, String> aProjectWithWorkToBrief() {
    return states.params(ProviderStates.A_PROJECT_WITH_WORK_TO_BRIEF);
  }

  @State(ProviderStates.A_PROJECT_WITH_WORK_IN_EVERY_STATUS)
  Map<String, String> aProjectWithWorkInEveryStatus() {
    return states.params(ProviderStates.A_PROJECT_WITH_WORK_IN_EVERY_STATUS);
  }

  @State(ProviderStates.AN_EPIC_WITH_FEATURES_AND_TASKS)
  Map<String, String> anEpicWithFeaturesAndTasks() {
    return states.params(ProviderStates.AN_EPIC_WITH_FEATURES_AND_TASKS);
  }

  @State(ProviderStates.AN_EPIC_WITH_TASKS_IN_EVERY_STATUS)
  Map<String, String> anEpicWithTasksInEveryStatus() {
    return states.params(ProviderStates.AN_EPIC_WITH_TASKS_IN_EVERY_STATUS);
  }

  @State(ProviderStates.AN_EPIC_WITH_A_FEATURE_WHOSE_TASKS_ARE_ALL_VERIFIED)
  Map<String, String> anEpicWithAFeatureWhoseTasksAreAllVerified() {
    return states.params(ProviderStates.AN_EPIC_WITH_A_FEATURE_WHOSE_TASKS_ARE_ALL_VERIFIED);
  }

  @State(ProviderStates.AN_EPIC_WITH_A_VERIFIED_FEATURE_WHOSE_TASKS_ARE_ALL_VERIFIED)
  Map<String, String> anEpicWithAVerifiedFeatureWhoseTasksAreAllVerified() {
    return states.params(ProviderStates.AN_EPIC_WITH_A_VERIFIED_FEATURE_WHOSE_TASKS_ARE_ALL_VERIFIED);
  }

  @State(ProviderStates.AN_IMPLEMENTING_EPIC_WITH_FEATURES_IN_MIXED_STATUSES)
  Map<String, String> anImplementingEpicWithFeaturesInMixedStatuses() {
    return states.params(ProviderStates.AN_IMPLEMENTING_EPIC_WITH_FEATURES_IN_MIXED_STATUSES);
  }

  @State(ProviderStates.A_VERIFIED_EPIC)
  Map<String, String> aVerifiedEpic() {
    return states.params(ProviderStates.A_VERIFIED_EPIC);
  }

  @State(ProviderStates.A_VERIFIED_TICKET)
  Map<String, String> aVerifiedTicket() {
    return states.params(ProviderStates.A_VERIFIED_TICKET);
  }

  @State(ProviderStates.A_TICKET_OF_EVERY_TYPE)
  Map<String, String> aTicketOfEveryType() {
    return states.params(ProviderStates.A_TICKET_OF_EVERY_TYPE);
  }

  @State(ProviderStates.A_VERIFIED_EPIC_WITH_EVERY_TASK_IMPLEMENTED)
  Map<String, String> aVerifiedEpicWithEveryTaskImplemented() {
    return states.params(ProviderStates.A_VERIFIED_EPIC_WITH_EVERY_TASK_IMPLEMENTED);
  }

  @State(ProviderStates.A_DONE_EPIC_WITH_EVERY_TASK_IMPLEMENTED)
  Map<String, String> aDoneEpicWithEveryTaskImplemented() {
    return states.params(ProviderStates.A_DONE_EPIC_WITH_EVERY_TASK_IMPLEMENTED);
  }

  @State(ProviderStates.A_PROJECT_WITH_NO_WORK)
  Map<String, String> aProjectWithNoWork() {
    return states.params(ProviderStates.A_PROJECT_WITH_NO_WORK);
  }

  @State(ProviderStates.A_PROJECT_WITH_IDEAS)
  Map<String, String> aProjectWithIdeas() {
    return states.params(ProviderStates.A_PROJECT_WITH_IDEAS);
  }

  @State(ProviderStates.THREE_IDEAS)
  Map<String, String> threeIdeas() {
    return states.params(ProviderStates.THREE_IDEAS);
  }

  @State(ProviderStates.A_REPOSITORY_EXISTS)
  Map<String, String> aRepositoryExists() {
    return states.params(ProviderStates.A_REPOSITORY_EXISTS);
  }

  @State(ProviderStates.A_PROJECT_WITH_PENDING_RELEASE_REQUESTS)
  Map<String, String> aProjectWithPendingReleaseRequests() {
    return states.params(ProviderStates.A_PROJECT_WITH_PENDING_RELEASE_REQUESTS);
  }

  @State(ProviderStates.A_PROJECT_WITH_NO_RELEASE_REQUESTS)
  Map<String, String> aProjectWithNoReleaseRequests() {
    return states.params(ProviderStates.A_PROJECT_WITH_NO_RELEASE_REQUESTS);
  }

  @State(ProviderStates.A_RELEASE_REQUEST_AWAITING_APPROVAL)
  Map<String, String> aReleaseRequestAwaitingApproval() {
    return states.params(ProviderStates.A_RELEASE_REQUEST_AWAITING_APPROVAL);
  }

  @State(ProviderStates.A_RELEASE_REQUEST_AWAITING_APPROVAL_WHILE_ITS_BUILD_RUNS)
  Map<String, String> aReleaseRequestAwaitingApprovalWhileItsBuildRuns() {
    return states.params(ProviderStates.A_RELEASE_REQUEST_AWAITING_APPROVAL_WHILE_ITS_BUILD_RUNS);
  }

  @State(ProviderStates.AN_APPROVED_RELEASE_REQUEST)
  Map<String, String> anApprovedReleaseRequest() {
    return states.params(ProviderStates.AN_APPROVED_RELEASE_REQUEST);
  }

  @State(ProviderStates.A_DECLINED_RELEASE_REQUEST)
  Map<String, String> aDeclinedReleaseRequest() {
    return states.params(ProviderStates.A_DECLINED_RELEASE_REQUEST);
  }

  @State(ProviderStates.A_RELEASED_RELEASE_REQUEST)
  Map<String, String> aReleasedReleaseRequest() {
    return states.params(ProviderStates.A_RELEASED_RELEASE_REQUEST);
  }

  @State(ProviderStates.A_RELEASED_RELEASE_REQUEST_THAT_PUBLISHED_AN_IMAGE)
  Map<String, String> aReleasedReleaseRequestThatPublishedAnImage() {
    return states.params(ProviderStates.A_RELEASED_RELEASE_REQUEST_THAT_PUBLISHED_AN_IMAGE);
  }

  @State(ProviderStates.A_RELEASE_REQUEST_WHOSE_PUBLISH_FAILED)
  Map<String, String> aReleaseRequestWhosePublishFailed() {
    return states.params(ProviderStates.A_RELEASE_REQUEST_WHOSE_PUBLISH_FAILED);
  }

  @State(ProviderStates.A_RELEASE_REQUEST_REJECTED_BY_ITS_BUILD)
  Map<String, String> aReleaseRequestRejectedByItsBuild() {
    return states.params(ProviderStates.A_RELEASE_REQUEST_REJECTED_BY_ITS_BUILD);
  }

  @State(ProviderStates.A_RELEASE_REQUEST_HELD_BY_A_FAILED_AUTOMATION)
  Map<String, String> aReleaseRequestHeldByAFailedAutomation() {
    return states.params(ProviderStates.A_RELEASE_REQUEST_HELD_BY_A_FAILED_AUTOMATION);
  }

  @State(ProviderStates.A_RELEASE_REQUEST_WITH_AN_AUTOMATION_THAT_DOES_NOT_APPLY)
  Map<String, String> aReleaseRequestWithAnAutomationThatDoesNotApply() {
    return states.params(ProviderStates.A_RELEASE_REQUEST_WITH_AN_AUTOMATION_THAT_DOES_NOT_APPLY);
  }

  @State(ProviderStates.A_RELEASE_REQUEST_WHOSE_DEPLOY_IS_HELD)
  Map<String, String> aReleaseRequestWhoseDeployIsHeld() {
    return states.params(ProviderStates.A_RELEASE_REQUEST_WHOSE_DEPLOY_IS_HELD);
  }

  @State(ProviderStates.A_RELEASED_REQUEST_WHOSE_DEPLOY_IS_HELD_FOR_A_TICKET)
  Map<String, String> aReleasedRequestWhoseDeployIsHeldForATicket() {
    return states.params(ProviderStates.A_RELEASED_REQUEST_WHOSE_DEPLOY_IS_HELD_FOR_A_TICKET);
  }

  @State(ProviderStates.A_RELEASE_REQUEST_WITH_AN_AUTOMATION_CHECKED_BY_QA)
  Map<String, String> aReleaseRequestWithAnAutomationCheckedByQa() {
    return states.params(ProviderStates.A_RELEASE_REQUEST_WITH_AN_AUTOMATION_CHECKED_BY_QA);
  }

  @State(ProviderStates.A_RELEASE_REQUEST_HELD_BY_AN_UPSTREAM_RELEASE)
  Map<String, String> aReleaseRequestHeldByAnUpstreamRelease() {
    return states.params(ProviderStates.A_RELEASE_REQUEST_HELD_BY_AN_UPSTREAM_RELEASE);
  }

  @State(ProviderStates.A_RELEASE_REQUEST_WHOSE_FOLD_CARRIES_A_DEPENDENCY_BUMP)
  Map<String, String> aReleaseRequestWhoseFoldCarriesADependencyBump() {
    return states.params(ProviderStates.A_RELEASE_REQUEST_WHOSE_FOLD_CARRIES_A_DEPENDENCY_BUMP);
  }

  @State(ProviderStates.A_WITHDRAWN_RELEASE_REQUEST)
  Map<String, String> aWithdrawnReleaseRequest() {
    return states.params(ProviderStates.A_WITHDRAWN_RELEASE_REQUEST);
  }

  @State(ProviderStates.A_CONFLICTED_RELEASE_REQUEST)
  Map<String, String> aConflictedReleaseRequest() {
    return states.params(ProviderStates.A_CONFLICTED_RELEASE_REQUEST);
  }

  @State(ProviderStates.A_PROJECT_WITH_RELEASE_REQUESTS_IN_EVERY_STATE)
  Map<String, String> aProjectWithReleaseRequestsInEveryState() {
    return states.params(ProviderStates.A_PROJECT_WITH_RELEASE_REQUESTS_IN_EVERY_STATE);
  }

  @State(ProviderStates.A_REFOLDED_RELEASE_REQUEST)
  Map<String, String> aRefoldedReleaseRequest() {
    return states.params(ProviderStates.A_REFOLDED_RELEASE_REQUEST);
  }

  @State(ProviderStates.A_PROJECT_WITH_REPOSITORIES_IN_COMPONENTS)
  Map<String, String> aProjectWithRepositoriesInComponents() {
    return states.params(ProviderStates.A_PROJECT_WITH_REPOSITORIES_IN_COMPONENTS);
  }

  @State(ProviderStates.THE_ARCHETYPE_REGISTRY)
  Map<String, String> theArchetypeRegistry() {
    return states.params(ProviderStates.THE_ARCHETYPE_REGISTRY);
  }

  @State(ProviderStates.A_PROJECT_WHOSE_WORK_HAS_WORKSPACES)
  Map<String, String> aProjectWhoseWorkHasWorkspaces() {
    return states.params(ProviderStates.A_PROJECT_WHOSE_WORK_HAS_WORKSPACES);
  }

  @State(ProviderStates.A_REPORTED_TICKET)
  Map<String, String> aReportedTicket() {
    return states.params(ProviderStates.A_REPORTED_TICKET);
  }

  @State(ProviderStates.THREE_REPORTED_TICKETS)
  Map<String, String> threeReportedTickets() {
    return states.params(ProviderStates.THREE_REPORTED_TICKETS);
  }

  @State(ProviderStates.WORK_FOR_A_LONG_RUNNING_AGENT)
  Map<String, String> workForALongRunningAgent() {
    return states.params(ProviderStates.WORK_FOR_A_LONG_RUNNING_AGENT);
  }

  @State(ProviderStates.WORK_A_LONG_RUNNING_AGENT_HOLDS)
  Map<String, String> workALongRunningAgentHolds() {
    return states.params(ProviderStates.WORK_A_LONG_RUNNING_AGENT_HOLDS);
  }

  @State(ProviderStates.A_REFINED_TICKET)
  Map<String, String> aRefinedTicket() {
    return states.params(ProviderStates.A_REFINED_TICKET);
  }

  @State(ProviderStates.A_READY_FOR_DEV_TICKET)
  Map<String, String> aReadyForDevTicket() {
    return states.params(ProviderStates.A_READY_FOR_DEV_TICKET);
  }

  @State(ProviderStates.AN_IMPLEMENTING_TICKET)
  Map<String, String> anImplementingTicket() {
    return states.params(ProviderStates.AN_IMPLEMENTING_TICKET);
  }

  @State(ProviderStates.AN_IMPLEMENTED_TICKET)
  Map<String, String> anImplementedTicket() {
    return states.params(ProviderStates.AN_IMPLEMENTED_TICKET);
  }

  @State(ProviderStates.A_VERIFYING_TICKET)
  Map<String, String> aVerifyingTicket() {
    return states.params(ProviderStates.A_VERIFYING_TICKET);
  }

  @State(ProviderStates.AN_ITEM_THAT_OTHER_ITEMS_NAME_AS_THEIR_SUPERSEDED_BY)
  Map<String, String> anItemThatOtherItemsNameAsTheirSupersededBy() {
    return states.params(ProviderStates.AN_ITEM_THAT_OTHER_ITEMS_NAME_AS_THEIR_SUPERSEDED_BY);
  }

  @State(ProviderStates.A_DROPPED_TICKET)
  Map<String, String> aDroppedTicket() {
    return states.params(ProviderStates.A_DROPPED_TICKET);
  }

  @State(ProviderStates.A_REPORTED_EPIC)
  Map<String, String> aReportedEpic() {
    return states.params(ProviderStates.A_REPORTED_EPIC);
  }

  @State(ProviderStates.A_REFINED_EPIC)
  Map<String, String> aRefinedEpic() {
    return states.params(ProviderStates.A_REFINED_EPIC);
  }

  @State(ProviderStates.A_READY_FOR_DEV_EPIC)
  Map<String, String> aReadyForDevEpic() {
    return states.params(ProviderStates.A_READY_FOR_DEV_EPIC);
  }

  @State(ProviderStates.AN_IMPLEMENTING_EPIC)
  Map<String, String> anImplementingEpic() {
    return states.params(ProviderStates.AN_IMPLEMENTING_EPIC);
  }

  @State(ProviderStates.AN_IMPLEMENTED_EPIC)
  Map<String, String> anImplementedEpic() {
    return states.params(ProviderStates.AN_IMPLEMENTED_EPIC);
  }

  @State(ProviderStates.A_VERIFYING_EPIC)
  Map<String, String> aVerifyingEpic() {
    return states.params(ProviderStates.A_VERIFYING_EPIC);
  }

  @State(ProviderStates.A_DROPPED_EPIC)
  Map<String, String> aDroppedEpic() {
    return states.params(ProviderStates.A_DROPPED_EPIC);
  }

  @State(ProviderStates.AN_EPIC_IN_DETAIL)
  Map<String, String> anEpicInDetail() {
    return states.params(ProviderStates.AN_EPIC_IN_DETAIL);
  }

  @State(ProviderStates.A_FEATURE_IN_DETAIL)
  Map<String, String> aFeatureInDetail() {
    return states.params(ProviderStates.A_FEATURE_IN_DETAIL);
  }

  @State(ProviderStates.A_TASK_IN_DETAIL)
  Map<String, String> aTaskInDetail() {
    return states.params(ProviderStates.A_TASK_IN_DETAIL);
  }

  @State(ProviderStates.A_BUG_TICKET_IN_DETAIL)
  Map<String, String> aBugTicketInDetail() {
    return states.params(ProviderStates.A_BUG_TICKET_IN_DETAIL);
  }

  @State(ProviderStates.AN_IMPROVEMENT_TICKET_IN_DETAIL)
  Map<String, String> anImprovementTicketInDetail() {
    return states.params(ProviderStates.AN_IMPROVEMENT_TICKET_IN_DETAIL);
  }

  @State(ProviderStates.A_MAINTENANCE_TICKET_IN_DETAIL)
  Map<String, String> aMaintenanceTicketInDetail() {
    return states.params(ProviderStates.A_MAINTENANCE_TICKET_IN_DETAIL);
  }

  @State(ProviderStates.NO_PROJECT_WITH_THE_GIVEN_ID)
  Map<String, String> noProjectWithTheGivenId() {
    return states.params(ProviderStates.NO_PROJECT_WITH_THE_GIVEN_ID);
  }

  @State(ProviderStates.NO_REPOSITORY_WITH_THE_GIVEN_ID)
  Map<String, String> noRepositoryWithTheGivenId() {
    return states.params(ProviderStates.NO_REPOSITORY_WITH_THE_GIVEN_ID);
  }

  @State(ProviderStates.AN_AGENT_LAUNCH_IMAGE_IN_USE)
  Map<String, String> anAgentLaunchImageInUse() {
    return states.params(ProviderStates.AN_AGENT_LAUNCH_IMAGE_IN_USE);
  }

  @State(ProviderStates.A_PROJECT_AND_AN_UNADOPTED_REPOSITORY_ON_THE_GIT_HOST)
  Map<String, String> aProjectAndAnUnadoptedRepositoryOnTheGitHost() {
    return states.params(ProviderStates.A_PROJECT_AND_AN_UNADOPTED_REPOSITORY_ON_THE_GIT_HOST);
  }

  @State(ProviderStates.A_PROJECT_TO_CREATE_A_REPOSITORY_IN)
  Map<String, String> aProjectToCreateARepositoryIn() {
    return states.params(ProviderStates.A_PROJECT_TO_CREATE_A_REPOSITORY_IN);
  }

  @State(ProviderStates.A_REPOSITORY_WITH_A_BRANCH_TO_RELEASE)
  Map<String, String> aRepositoryWithABranchToRelease() {
    return states.params(ProviderStates.A_REPOSITORY_WITH_A_BRANCH_TO_RELEASE);
  }

  @State(ProviderStates.A_RELEASE_REQUEST_OPEN_TO_ANOTHER_BRANCH)
  Map<String, String> aReleaseRequestOpenToAnotherBranch() {
    return states.params(ProviderStates.A_RELEASE_REQUEST_OPEN_TO_ANOTHER_BRANCH);
  }

  @State(ProviderStates.A_REPOSITORY_WITH_RELEASED_RELEASE_REQUESTS)
  Map<String, String> aRepositoryWithReleasedReleaseRequests() {
    return states.params(ProviderStates.A_REPOSITORY_WITH_RELEASED_RELEASE_REQUESTS);
  }

  @State(ProviderStates.A_REPOSITORY_WITH_A_TAGGED_RELEASE_WHOSE_REQUEST_WENT_OBSOLETE_MID_PUBLISH)
  Map<String, String> aTaggedReleaseObsoletedMidPublish() {
    return states.params(
        ProviderStates.A_REPOSITORY_WITH_A_TAGGED_RELEASE_WHOSE_REQUEST_WENT_OBSOLETE_MID_PUBLISH);
  }

  @State(ProviderStates.A_FROZEN_RELEASE_REQUEST_WITH_A_QUEUED_NEXT_REQUEST)
  Map<String, String> aFrozenReleaseRequestWithAQueuedNextRequest() {
    return states.params(ProviderStates.A_FROZEN_RELEASE_REQUEST_WITH_A_QUEUED_NEXT_REQUEST);
  }

  @State(ProviderStates.A_REPOSITORY_WITH_A_RELEASE_NOT_MERGED_TO_MAIN)
  Map<String, String> aRepositoryWithAReleaseNotMergedToMain() {
    return states.params(ProviderStates.A_REPOSITORY_WITH_A_RELEASE_NOT_MERGED_TO_MAIN);
  }

  @State(ProviderStates.THE_ARCHETYPE_REGISTRYS_UPDATE_SCHEMA)
  Map<String, String> theArchetypeRegistrysUpdateSchema() {
    return states.params(ProviderStates.THE_ARCHETYPE_REGISTRYS_UPDATE_SCHEMA);
  }

  @State(ProviderStates.THE_ARCHETYPE_REGISTRYS_TRANSITION_SCHEMA)
  Map<String, String> theArchetypeRegistrysTransitionSchema() {
    return states.params(ProviderStates.THE_ARCHETYPE_REGISTRYS_TRANSITION_SCHEMA);
  }

  @State(ProviderStates.A_TICKET_WITH_A_DISPATCHED_AGENT)
  Map<String, String> aTicketWithADispatchedAgent() {
    return states.params(ProviderStates.A_TICKET_WITH_A_DISPATCHED_AGENT);
  }

  @State(ProviderStates.REPOSITORIES_WITH_DECOMMISSIONABLE_TAGS)
  Map<String, String> repositoriesWithDecommissionableTags() {
    return states.params(ProviderStates.REPOSITORIES_WITH_DECOMMISSIONABLE_TAGS);
  }


  @State(ProviderStates.A_PROJECT_WHOSE_FRONT_DESK_IS_RUNNING)
  Map<String, String> aProjectWhoseFrontDeskIsRunning() {
    return states.params(ProviderStates.A_PROJECT_WHOSE_FRONT_DESK_IS_RUNNING);
  }

  @State(ProviderStates.A_PROJECT_WHOSE_NAMED_AGENT_IS_RUNNING)
  Map<String, String> aProjectWhoseNamedAgentIsRunning() {
    return states.params(ProviderStates.A_PROJECT_WHOSE_NAMED_AGENT_IS_RUNNING);
  }

  @State(ProviderStates.A_PROJECT_WITH_A_PITCH)
  Map<String, String> aProjectWithAPitch() {
    return states.params(ProviderStates.A_PROJECT_WITH_A_PITCH);
  }

  @State(ProviderStates.A_PROJECT_WHOSE_DESK_RECEIVED_A_TRIGGER_MESSAGE)
  Map<String, String> aProjectWhoseDeskReceivedATriggerMessage() {
    return states.params(ProviderStates.A_PROJECT_WHOSE_DESK_RECEIVED_A_TRIGGER_MESSAGE);
  }

  @State(ProviderStates.A_PROJECT_WHOSE_DESK_WAS_ADDRESSED_IN_A_COMMENT)
  Map<String, String> aProjectWhoseDeskWasAddressedInAComment() {
    return states.params(ProviderStates.A_PROJECT_WHOSE_DESK_WAS_ADDRESSED_IN_A_COMMENT);
  }

  @State(ProviderStates.A_PROJECT_WITH_AN_OPEN_ISSUE)
  Map<String, String> aProjectWithAnOpenIssue() {
    return states.params(ProviderStates.A_PROJECT_WITH_AN_OPEN_ISSUE);
  }

  @State(ProviderStates.A_TICKET_MADE_FROM_AN_ERROR_ISSUE)
  Map<String, String> aTicketMadeFromAnErrorIssue() {
    return states.params(ProviderStates.A_TICKET_MADE_FROM_AN_ERROR_ISSUE);
  }

  @State(ProviderStates.AN_IDEA_ENABLED_BY_ANOTHER_IDEA)
  Map<String, String> anIdeaEnabledByAnotherIdea() {
    return states.params(ProviderStates.AN_IDEA_ENABLED_BY_ANOTHER_IDEA);
  }

  @State(ProviderStates.BRANCH_TICKET_QITS_9001_IS_RELEASED_IN_QITS_DEMO_SERVICE)
  Map<String, String> branchTicketQits9001IsReleasedInQitsDemoService() {
    return states.params(ProviderStates.BRANCH_TICKET_QITS_9001_IS_RELEASED_IN_QITS_DEMO_SERVICE);
  }

  @State(ProviderStates.A_PROJECT_WITH_VERIFIED_TICKETS_IN_EVERY_WRAPPER_VERDICT)
  Map<String, String> aProjectWithVerifiedTicketsInEveryWrapperVerdict() {
    return states.params(ProviderStates.A_PROJECT_WITH_VERIFIED_TICKETS_IN_EVERY_WRAPPER_VERDICT);
  }

  @State(ProviderStates.A_REPOSITORY_WHOSE_BACKUP_TWIN_HOLDS_UNRELATED_HISTORY)
  Map<String, String> aRepositoryWhoseBackupTwinHoldsUnrelatedHistory() {
    return states.params(ProviderStates.A_REPOSITORY_WHOSE_BACKUP_TWIN_HOLDS_UNRELATED_HISTORY);
  }

  @State(ProviderStates.THE_DEVELOPMENT_GUIDE_SHIPS)
  Map<String, String> theDevelopmentGuideShips() {
    return states.params(ProviderStates.THE_DEVELOPMENT_GUIDE_SHIPS);
  }

  // qits-1934: the states every remaining operation is recorded on.
  @State(ProviderStates.A_PROJECT_SLUG_THAT_NAMES_NO_PROJECT)
  Map<String, String> aProjectSlugThatNamesNoProject() {
    return states.params(ProviderStates.A_PROJECT_SLUG_THAT_NAMES_NO_PROJECT);
  }

  @State(ProviderStates.A_PROJECT_WHOSE_FRONT_DESK_CAN_BE_LEASED)
  Map<String, String> aProjectWhoseFrontDeskCanBeLeased() {
    return states.params(ProviderStates.A_PROJECT_WHOSE_FRONT_DESK_CAN_BE_LEASED);
  }

  @State(ProviderStates.NO_REFINEMENT_WITH_THE_GIVEN_ID)
  Map<String, String> noRefinementWithTheGivenId() {
    return states.params(ProviderStates.NO_REFINEMENT_WITH_THE_GIVEN_ID);
  }

  @State(ProviderStates.A_REFINEMENT_ROOM_WITH_A_PROMPT_DRAFT)
  Map<String, String> aRefinementRoomWithAPromptDraft() {
    return states.params(ProviderStates.A_REFINEMENT_ROOM_WITH_A_PROMPT_DRAFT);
  }

  @State(ProviderStates.A_REPOSITORY_WHOSE_MAIN_ALREADY_SAYS_IT_IS_ARCHIVED)
  Map<String, String> aRepositoryWhoseMainAlreadySaysItIsArchived() {
    return states.params(ProviderStates.A_REPOSITORY_WHOSE_MAIN_ALREADY_SAYS_IT_IS_ARCHIVED);
  }

  @State(ProviderStates.A_REPOSITORY_WHOSE_BACKUP_TWIN_WAS_RESET)
  Map<String, String> aRepositoryWhoseBackupTwinWasReset() {
    return states.params(ProviderStates.A_REPOSITORY_WHOSE_BACKUP_TWIN_WAS_RESET);
  }

  @State(ProviderStates.A_REPOSITORY_WITH_A_SECOND_BRANCH)
  Map<String, String> aRepositoryWithASecondBranch() {
    return states.params(ProviderStates.A_REPOSITORY_WITH_A_SECOND_BRANCH);
  }

  @State(ProviderStates.NO_TECHNICAL_PROCESS_WITH_THE_GIVEN_ID)
  Map<String, String> noTechnicalProcessWithTheGivenId() {
    return states.params(ProviderStates.NO_TECHNICAL_PROCESS_WITH_THE_GIVEN_ID);
  }

  @State(ProviderStates.A_CONTAINER_REPORTED_ITS_HARNESS_CAPABILITIES)
  Map<String, String> aContainerReportedItsHarnessCapabilities() {
    return states.params(ProviderStates.A_CONTAINER_REPORTED_ITS_HARNESS_CAPABILITIES);
  }

  @State(ProviderStates.EVERY_AGENT_SURFACE_AT_ITS_SHIPPED_DEFAULT)
  Map<String, String> everyAgentSurfaceAtItsShippedDefault() {
    return states.params(ProviderStates.EVERY_AGENT_SURFACE_AT_ITS_SHIPPED_DEFAULT);
  }

  @State(ProviderStates.AN_AGENT_SURFACE_WITH_A_SAVED_REVISION)
  Map<String, String> anAgentSurfaceWithASavedRevision() {
    return states.params(ProviderStates.AN_AGENT_SURFACE_WITH_A_SAVED_REVISION);
  }

  @State(ProviderStates.AN_EXTERNAL_MCP_SERVER_IN_THE_CATALOG)
  Map<String, String> anExternalMcpServerInTheCatalog() {
    return states.params(ProviderStates.AN_EXTERNAL_MCP_SERVER_IN_THE_CATALOG);
  }

  @State(ProviderStates.AN_MCP_CREDENTIAL_A_CATALOG_ENTRY_NAMES)
  Map<String, String> anMcpCredentialACatalogEntryNames() {
    return states.params(ProviderStates.AN_MCP_CREDENTIAL_A_CATALOG_ENTRY_NAMES);
  }
}
