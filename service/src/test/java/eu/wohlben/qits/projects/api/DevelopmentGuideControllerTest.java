package eu.wohlben.qits.projects.api;

import static io.restassured.RestAssured.given;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import eu.wohlben.qits.projects.control.AgentSurfaceConfigurationService;
import eu.wohlben.qits.projects.control.AgentSurfaceDefaults;
import eu.wohlben.qits.projects.control.DevelopmentGuideDefaults;
import eu.wohlben.qits.projects.control.DevelopmentGuideService;
import eu.wohlben.qits.projects.dto.AgentSurfaceConfigurationDto;
import eu.wohlben.qits.projects.error.DomainException;
import eu.wohlben.qits.projects.persistence.AgentSurfaceConfigurationRepository;
import eu.wohlben.qits.projects.persistence.AgentSurfaceConfigurationRevisionRepository;
import eu.wohlben.qits.projects.persistence.AgentSurfaceExternalMcpAttachmentRepository;
import eu.wohlben.qits.projects.persistence.AgentSurfaceMcpAttachmentRepository;
import eu.wohlben.qits.projects.security.AgentTokens;
import eu.wohlben.qits.projects.startup.DevelopmentGuideSeed;
import io.quarkus.narayana.jta.QuarkusTransaction;
import io.quarkus.security.identity.SecurityIdentity;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.security.TestSecurity;
import io.restassured.path.json.JsonPath;
import jakarta.inject.Inject;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** The development guide (qits-1679): each variant, detection, storage and the rollout. */
@QuarkusTest
@TestSecurity(user = "dev", roles = "qits:admin")
public class DevelopmentGuideControllerTest {

  @Inject DevelopmentGuideSeed seed;

  @Inject DevelopmentGuideService guide;

  @Inject AgentSurfaceConfigurationService surfaces;

  @Inject AgentSurfaceConfigurationRepository surfaceRows;

  @Inject AgentSurfaceConfigurationRevisionRepository revisionRows;

  @Inject AgentSurfaceMcpAttachmentRepository attachmentRows;

  @Inject AgentSurfaceExternalMcpAttachmentRepository externalAttachmentRows;

  @BeforeEach
  void seeded() {
    seed.run();
  }

  @AfterEach
  void restored() {
    for (String key : DevelopmentGuideDefaults.KEYS) {
      surfaces.save(key, AgentSurfaceDefaults.shippedDefault(key), null);
    }
  }

  private static JsonPath read(String variant) {
    return given()
        .queryParam("for", variant)
        .when()
        .get("/projects/api/guide")
        .then()
        .statusCode(200)
        .extract()
        .jsonPath();
  }

  @Test
  public void theGuideHashIsSixteenLowercaseHexCharacters() {
    String hash = DevelopmentGuideService.hash("# A guide\n");
    assertTrue(hash.matches("[0-9a-f]{16}"), hash);
  }

  @Test
  public void theGuideHashIsStableForTheSameTextAndMovesWithIt() {
    assertEquals(DevelopmentGuideService.hash("# A guide\n"), DevelopmentGuideService.hash("# A guide\n"));
    assertFalse(
        DevelopmentGuideService.hash("# A guide\n").equals(DevelopmentGuideService.hash("# A guide.\n")));
    // The first sixteen hex characters of SHA-256("abc").
    assertEquals("ba7816bf8f01cfea", DevelopmentGuideService.hash("abc"));
  }

  @Test
  public void everyVariantAnswersTheHashOfTheMarkdownItReturns() {
    for (String variant : DevelopmentGuideDefaults.VARIANTS) {
      JsonPath answer = read(variant);
      String markdown = answer.getString("markdown");
      assertEquals(DevelopmentGuideService.hash(markdown), answer.getString("hash"), variant);
      assertEquals(guide.renderHash(variant), answer.getString("hash"), variant);
    }
  }

  @Test
  public void anEditedPartMovesTheHash() {
    String before = guide.renderHash("workstation");
    String key = DevelopmentGuideDefaults.key("workstation");
    surfaces.save(key, withText(surfaces.get(key), "# Development guide: workstation\n\nEdited."), null);
    String after = read("workstation").getString("hash");
    assertFalse(before.equals(after), "an edit moves the hash");
  }

  @Test
  public void theListingNamesTheFiveVariants() {
    JsonPath answer =
        given().when().get("/projects/api/guide/variants").then().statusCode(200).extract().jsonPath();
    assertEquals(
        List.of("workstation", "agent", "desk", "refinement", "project-agent"),
        answer.getList("variants.name", String.class));
  }

  /** qits-2599: the long-running project agent's part, no brief, then the flow. */
  @Test
  public void theProjectAgentVariantIsItsPartThenTheFlowWithNoBrief() {
    JsonPath answer = read("project-agent");
    assertEquals("project-agent", answer.getString("variant"));
    assertFalse(answer.getBoolean("detected"));
    String markdown = answer.getString("markdown");
    assertTrue(markdown.startsWith(DevelopmentGuideDefaults.PROJECT_AGENT_GUIDE), markdown);
    assertFalse(markdown.contains("## Your brief"), markdown);
    assertTrue(
        markdown.endsWith(DevelopmentGuideDefaults.DEVELOPMENT_FLOW.strip() + "\n"), markdown);
    assertEquals(
        DevelopmentGuideDefaults.PROJECT_AGENT_GUIDE.strip()
            + "\n\n"
            + DevelopmentGuideDefaults.DEVELOPMENT_FLOW.strip()
            + "\n",
        markdown);
    assertTrue(markdown.contains("qits work list --unassigned --by-priority --limit 10"));
    assertTrue(markdown.contains("qits work list --assigned-to-me"));
    assertTrue(markdown.contains("qits wait list --work <id>"));
    assertTrue(markdown.contains("qits wait cancel <wait id>"));
    assertEquals(
        List.of(DevelopmentGuideDefaults.QITS_3428_PREVIOUS_PROJECT_AGENT_GUIDE),
        DevelopmentGuideDefaults.PREVIOUS.get(DevelopmentGuideDefaults.key("project-agent")),
        "an unedited project-agent part rolls forward to the qits-3428 text");
  }

  /**
   * qits-2599: the four variants that were there compose exactly as before, so their hashes stay
   * (live, the agent variant's is 0661ade29a72a06e; the suite's surfaces are not the live ones, so
   * the composition is pinned here and the hash is checked after deploy).
   */
  @Test
  public void theProjectAgentVariantMovesNoOtherVariant() {
    String flow = DevelopmentGuideDefaults.DEVELOPMENT_FLOW.strip();
    assertEquals(
        DevelopmentGuideDefaults.WORKSTATION_GUIDE.strip() + "\n",
        read("workstation").getString("markdown"));
    assertEquals(
        DevelopmentGuideDefaults.REFINEMENT_GUIDE.strip() + "\n\n" + flow + "\n",
        read("refinement").getString("markdown"));
    assertEquals(
        DevelopmentGuideDefaults.AGENT_GUIDE.strip()
            + "\n\n## Your brief\n\n"
            + briefOf(AgentSurfaceDefaults.TICKET_DISPATCH)
            + "\n\n"
            + flow
            + "\n",
        read("agent").getString("markdown"));
    assertEquals(
        DevelopmentGuideDefaults.DESK_GUIDE.strip()
            + "\n\n## Your brief\n\n"
            + briefOf(AgentSurfaceDefaults.PROJECT_DELIVERY)
            + "\n\n"
            + flow
            + "\n",
        read("desk").getString("markdown"));
  }

  /** A holder's brief as the guide reads it: the system prompt, else the initial prompt. */
  private String briefOf(String surface) {
    AgentSurfaceConfigurationDto holder = surfaces.get(surface);
    String system = holder.systemPrompt();
    return (system != null && !system.isBlank() ? system : holder.initialPrompt()).strip();
  }

  /** qits-2599: a running database that lacks the new row gets it on boot. */
  @Test
  public void aDatabaseLackingTheProjectAgentRowIsSeededOnBoot() {
    String key = DevelopmentGuideDefaults.key("project-agent");
    QuarkusTransaction.requiringNew()
        .run(
            () -> {
              attachmentRows.delete("surfaceKey", key);
              externalAttachmentRows.delete("surfaceKey", key);
              revisionRows.delete("surfaceKey", key);
              surfaceRows.deleteById(key);
            });
    assertFalse(hasRow(key), "the row is gone, as on a database from before qits-2599");
    seed.run();
    assertTrue(hasRow(key), "the boot seeds it");
    assertEquals(DevelopmentGuideDefaults.PROJECT_AGENT_GUIDE, surfaces.get(key).systemPrompt());
    assertTrue(
        read("project-agent")
            .getString("markdown")
            .startsWith(DevelopmentGuideDefaults.PROJECT_AGENT_GUIDE));
  }

  private boolean hasRow(String key) {
    return QuarkusTransaction.requiringNew()
        .call(() -> surfaceRows.findByIdOptional(key).isPresent());
  }

  @Test
  public void theWorkstationVariantIsTheWorkstationGuideAlone() {
    JsonPath answer = read("workstation");
    assertEquals("workstation", answer.getString("variant"));
    assertFalse(answer.getBoolean("detected"));
    String markdown = answer.getString("markdown");
    assertTrue(markdown.startsWith("# Development guide: workstation"), markdown);
    assertTrue(markdown.contains("qits registry-login --configure"));
    assertTrue(markdown.contains("--dry-run"));
    assertFalse(markdown.contains("# Development flow"), "a workstation gets no agent flow");
  }

  /** qits-3131: a Go service on Postgres uses sqlc on pgx; every variant says so. */
  @Test
  public void everyVariantNamesSqlcAsTheGoDataLayer() {
    for (String variant : DevelopmentGuideDefaults.VARIANTS) {
      String markdown = read(variant).getString("markdown");
      assertTrue(markdown.contains("## Go services on Postgres"), variant);
      assertTrue(markdown.contains("sqlc generate"), variant);
      assertTrue(markdown.contains("sql_package: pgx/v5"), variant);
      assertTrue(markdown.contains("`V0001__<name>.sql`"), variant);
    }
  }

  /** qits-3118: every variant says how to build, test and set up a Go repository. */
  @Test
  public void everyVariantCoversGoRepositories() {
    for (String variant : DevelopmentGuideDefaults.VARIANTS) {
      String markdown = read(variant).getString("markdown");
      assertTrue(markdown.contains("## Go repositories"), variant);
      assertTrue(markdown.contains("`go vet ./...`"), variant);
      assertTrue(markdown.contains("gotestsum --junitfile .qits-reports/go-<module>.xml"), variant);
      assertTrue(markdown.contains("GOPROXY"), variant);
      assertTrue(markdown.contains("qits registry-login --configure"), variant);
      assertTrue(markdown.contains("-golib"), variant);
      assertTrue(markdown.contains("`v0.20261204.81632`"), variant);
      assertTrue(markdown.contains("pact-go"), variant);
      assertTrue(markdown.contains("qits-integrations-golib `contracts` package"), variant);
      assertTrue(markdown.contains("`QITS_GOLDEN_UPDATE=true`"), variant);
      assertTrue(markdown.contains("`contracts.Verify` writes"), variant);
      assertFalse(markdown.contains("test writes `.qits-reports/pact-verification"), variant);
      assertFalse(markdown.contains("wohlben"), variant + ": the domain is never hardcoded");
    }
  }

  /** qits-3118: an unedited row of the text before Go rolls forward on boot. */
  @Test
  public void uneditedPartsRollForwardFromQits3118() {
    String flowKey = DevelopmentGuideDefaults.FLOW_KEY;
    surfaces.save(
        flowKey,
        withText(surfaces.get(flowKey), DevelopmentGuideDefaults.QITS_3118_PREVIOUS_DEVELOPMENT_FLOW),
        null);
    String stationKey = DevelopmentGuideDefaults.key("workstation");
    surfaces.save(
        stationKey,
        withText(
            surfaces.get(stationKey), DevelopmentGuideDefaults.QITS_3118_PREVIOUS_WORKSTATION_GUIDE),
        null);

    assertTrue(guide.rollForward() >= 2);

    assertTrue(read("agent").getString("markdown").contains("## Go repositories"));
    assertTrue(read("workstation").getString("markdown").contains("## Go repositories"));
  }

  /** qits-3177: an unedited row of the text before the Go contract tooling rolls forward on boot. */
  @Test
  public void uneditedPartsRollForwardFromQits3177() {
    String flowKey = DevelopmentGuideDefaults.FLOW_KEY;
    surfaces.save(
        flowKey,
        withText(surfaces.get(flowKey), DevelopmentGuideDefaults.QITS_3177_PREVIOUS_DEVELOPMENT_FLOW),
        null);
    String stationKey = DevelopmentGuideDefaults.key("workstation");
    surfaces.save(
        stationKey,
        withText(
            surfaces.get(stationKey), DevelopmentGuideDefaults.QITS_3177_PREVIOUS_WORKSTATION_GUIDE),
        null);

    assertTrue(guide.rollForward() >= 2);

    assertTrue(read("agent").getString("markdown").contains("`contracts` package"));
    assertTrue(read("workstation").getString("markdown").contains("`contracts` package"));
  }

  /** qits-3298: an unedited row of the text before `contracts.Verify` rolls forward on boot. */
  @Test
  public void uneditedPartsRollForwardFromQits3298() {
    String flowKey = DevelopmentGuideDefaults.FLOW_KEY;
    surfaces.save(
        flowKey,
        withText(surfaces.get(flowKey), DevelopmentGuideDefaults.QITS_3298_PREVIOUS_DEVELOPMENT_FLOW),
        null);
    String stationKey = DevelopmentGuideDefaults.key("workstation");
    surfaces.save(
        stationKey,
        withText(
            surfaces.get(stationKey), DevelopmentGuideDefaults.QITS_3298_PREVIOUS_WORKSTATION_GUIDE),
        null);

    assertTrue(guide.rollForward() >= 2);

    assertTrue(read("agent").getString("markdown").contains("`contracts.Verify` writes"));
    assertTrue(read("workstation").getString("markdown").contains("`contracts.Verify` writes"));
  }

  /** qits-3462: an unedited row of the text before the lease's addresses rule rolls forward. */
  @Test
  public void uneditedPartsRollForwardFromQits3462() {
    String flowKey = DevelopmentGuideDefaults.FLOW_KEY;
    surfaces.save(
        flowKey,
        withText(surfaces.get(flowKey), DevelopmentGuideDefaults.QITS_3462_PREVIOUS_DEVELOPMENT_FLOW),
        null);
    String stationKey = DevelopmentGuideDefaults.key("workstation");
    surfaces.save(
        stationKey,
        withText(
            surfaces.get(stationKey), DevelopmentGuideDefaults.QITS_3462_PREVIOUS_WORKSTATION_GUIDE),
        null);

    assertTrue(guide.rollForward() >= 2);

    for (String variant : List.of("agent", "workstation")) {
      String markdown = read(variant).getString("markdown");
      assertTrue(markdown.contains("the CI lease gives them"), variant);
      assertTrue(markdown.contains("`\"${QITS_MAVEN_CENTRAL_URL:-https://…}\"`"), variant);
    }
  }

  /**
   * qits-3428: unedited rows of the texts before the main agent kept every wait and started a fresh
   * subagent for each piece of work roll forward.
   */
  @Test
  public void uneditedPartsRollForwardFromQits3428() {
    String agentKey = DevelopmentGuideDefaults.key("project-agent");
    surfaces.save(
        agentKey,
        withText(
            surfaces.get(agentKey), DevelopmentGuideDefaults.QITS_3428_PREVIOUS_PROJECT_AGENT_GUIDE),
        null);
    String stationKey = DevelopmentGuideDefaults.key("workstation");
    surfaces.save(
        stationKey,
        withText(
            surfaces.get(stationKey), DevelopmentGuideDefaults.QITS_3428_PREVIOUS_WORKSTATION_GUIDE),
        null);

    assertTrue(guide.rollForward() >= 2);

    for (String variant : List.of("project-agent", "workstation")) {
      String text = read(variant).getString("markdown").replaceAll("\\s+", " ");
      assertTrue(text.contains("A subagent never runs `qits wait`"), variant);
      assertTrue(text.contains("a subagent's prompt cache expires early"), variant);
    }
  }

  @Test
  public void theAgentVariantIsItsBriefThenTheFlow() {
    String markdown = read("agent").getString("markdown");
    assertTrue(markdown.startsWith(DevelopmentGuideDefaults.AGENT_GUIDE));
    assertTrue(markdown.contains(AgentSurfaceDefaults.COMPOSED_RUN_PROMPT), "ticket.dispatch's brief");
    assertTrue(markdown.contains(DevelopmentGuideDefaults.DEVELOPMENT_FLOW));
    assertTrue(
        markdown.indexOf(AgentSurfaceDefaults.COMPOSED_RUN_PROMPT)
            < markdown.indexOf("# Development flow"));
  }

  @Test
  public void theDeskVariantIsTheDesksLiveBriefThenTheFlow() {
    String markdown = read("desk").getString("markdown");
    assertTrue(markdown.startsWith(DevelopmentGuideDefaults.DESK_GUIDE));
    assertTrue(markdown.contains(AgentSurfaceDefaults.DELIVERY_DESK_PROMPT));
    assertTrue(markdown.contains(DevelopmentGuideDefaults.DEVELOPMENT_FLOW));
  }

  @Test
  public void theRefinementVariantHasNoEmptyBriefSection() {
    String markdown = read("refinement").getString("markdown");
    assertTrue(markdown.startsWith(DevelopmentGuideDefaults.REFINEMENT_GUIDE));
    assertFalse(markdown.contains("## Your brief"), "project.work ships an empty prompt");
    assertTrue(markdown.contains(DevelopmentGuideDefaults.DEVELOPMENT_FLOW));
  }

  /**
   * qits-1679: live, {@code ticket.dispatch} keeps its brief in the initial prompt and an empty
   * system prompt. The agent variant falls back to it rather than print an intro and no brief.
   */
  @Test
  public void theAgentVariantFallsBackToTheHoldersInitialPrompt() {
    String key = AgentSurfaceDefaults.TICKET_DISPATCH;
    AgentSurfaceConfigurationDto holder = surfaces.get(key);
    try {
      surfaces.save(
          key, withPrompts(holder, "", "The dispatch brief lives in the initial prompt."), "owner");
      String markdown = read("agent").getString("markdown");
      assertTrue(markdown.contains("## Your brief"), markdown);
      assertTrue(markdown.contains("The dispatch brief lives in the initial prompt."), markdown);
      assertTrue(
          markdown.indexOf("## Your brief") < markdown.indexOf("# Development flow"), markdown);
    } finally {
      surfaces.save(key, AgentSurfaceDefaults.shippedDefault(key), null);
    }
  }

  /** qits-1679: no brief renders for a refinement room, and its part promises none. */
  @Test
  public void theRefinementVariantPromisesNoBriefItLacks() {
    String markdown = read("refinement").getString("markdown");
    assertFalse(markdown.contains("## Your brief"), markdown);
    String part = DevelopmentGuideDefaults.REFINEMENT_GUIDE;
    assertFalse(part.toLowerCase().contains("brief"), part);
    assertTrue(part.contains("Your dispatched turn carries the refine instruction"), part);
    assertEquals(
        List.of(DevelopmentGuideDefaults.QITS_1679_REFINEMENT_GUIDE),
        DevelopmentGuideDefaults.PREVIOUS.get(DevelopmentGuideDefaults.key("refinement")),
        "an unedited refinement part rolls forward to the new text");
  }

  /** qits-1679: an unedited refinement row rolls forward on boot; an edited one stays. */
  @Test
  public void anUneditedRefinementPartRollsForward() {
    String key = DevelopmentGuideDefaults.key("refinement");
    AgentSurfaceConfigurationDto part = surfaces.get(key);
    surfaces.save(key, withText(part, DevelopmentGuideDefaults.QITS_1679_REFINEMENT_GUIDE), null);
    assertTrue(guide.rollForward() >= 1);
    assertTrue(
        read("refinement")
            .getString("markdown")
            .startsWith(DevelopmentGuideDefaults.REFINEMENT_GUIDE));

    surfaces.save(key, withText(part, "an owner's refinement part"), "owner");
    guide.rollForward();
    assertTrue(read("refinement").getString("markdown").startsWith("an owner's refinement part"));
  }

  /** qits-1679 follow-up: every variant says how to ask the delivery desk. */
  @Test
  public void everyVariantSaysHowToAskTheDesk() {
    for (String variant : DevelopmentGuideDefaults.VARIANTS) {
      String markdown = read(variant).getString("markdown");
      assertTrue(markdown.contains("`@desk`"), variant);
    }
    String workstation = read("workstation").getString("markdown");
    assertTrue(workstation.contains("qits projects desk prompt --project <project>"));
    assertTrue(workstation.contains("qits projects desk answer --project <project>"));
    String agent = read("agent").getString("markdown");
    assertTrue(agent.contains("## Ask the delivery desk"));
    assertTrue(agent.contains("Wait on your branch, never on a release request id or a fold's sha"));
    assertTrue(agent.contains("qits wait branch"), "qits-1724: the development flow names it");
    assertTrue(read("refinement").getString("markdown").contains("## Ask the delivery desk"));
    assertTrue(
        read("desk").getString("markdown").contains("declare a `qits wait` with a timeout for it"));
  }

  /** qits-1689: the desk variant says what to do with a failed or stalled request and a free slot. */
  @Test
  public void theDeskVariantSaysWhatToDoWithFailedAndStalledRequests() {
    String markdown = read("desk").getString("markdown");
    assertTrue(markdown.contains("only when no active agent was told of it"));
    assertTrue(markdown.contains("`qits ci retry`"));
    assertTrue(markdown.contains("withdraw a dependency bump of a repository that is retired"));
    assertTrue(markdown.contains("When it is unclear, file an issue"));
    assertTrue(markdown.contains("you are told a slot opened"));
    assertTrue(
        markdown.contains("reaches you only when no agent owns the branch"),
        "qits-1725: a conflict or a missing source ref reaches the desk only without an owner");
    assertTrue(
        markdown.contains("A request created right after a commit, before the\nbranch's push"),
        "qits-1751: a fresh source missing on the git host is waited for, not rejected");
    assertTrue(
        markdown.contains("Close finished work: an epic or feature whose children are all"),
        "qits-1757: the desk closes finished work straight to DONE; qits-1904 dropped the campaign");
    assertTrue(markdown.contains("Never\nschedule finished work to walk it."), markdown);
    assertTrue(
        markdown.contains(
            "An agent that has had no turn for 2h reaches you once per idle stretch"),
        "qits-1756: the desk is told of an idle agent");
    assertTrue(markdown.contains("leave a deliberate wait alone"), "qits-1756");
    assertTrue(
        markdown.contains("qits release-request move"),
        "qits-1755: the desk moves a source that alone holds a shared request back");
    assertFalse(
        DevelopmentGuideDefaults.QITS_1756_DESK_GUIDE.contains("qits release-request move"),
        "the qits-1756 text is the one before the desk moved a source itself");
    assertFalse(
        DevelopmentGuideDefaults.QITS_1755_DESK_GUIDE.contains("Close finished work"),
        "the qits-1755 text is the one before the desk closed finished work straight to DONE");
    assertEquals(
        List.of(
            DevelopmentGuideDefaults.QITS_1679_DESK_GUIDE,
            DevelopmentGuideDefaults.QITS_1689_DESK_GUIDE,
            DevelopmentGuideDefaults.QITS_1725_DESK_GUIDE,
            DevelopmentGuideDefaults.QITS_1751_DESK_GUIDE,
            DevelopmentGuideDefaults.QITS_1756_DESK_GUIDE,
            DevelopmentGuideDefaults.QITS_1755_DESK_GUIDE,
            DevelopmentGuideDefaults.QITS_1819_DESK_GUIDE,
            DevelopmentGuideDefaults.QITS_1899_DESK_GUIDE,
            DevelopmentGuideDefaults.QITS_2573_DESK_GUIDE),
        DevelopmentGuideDefaults.PREVIOUS.get(DevelopmentGuideDefaults.key("desk")),
        "an unedited desk part rolls forward to the new text");
  }

  /**
   * qits-1904: the desk variant closes an epic or feature alone, the campaign having never used
   * this bullet (qits-650's derived status); an unedited row holding the text qits-1909 shipped
   * rolls forward on boot.
   */
  @Test
  public void theDeskVariantClosesOnlyEpicsAndFeatures() {
    assertFalse(
        DevelopmentGuideDefaults.DESK_GUIDE.contains("a campaign, epic or feature"),
        DevelopmentGuideDefaults.DESK_GUIDE);
    assertTrue(
        DevelopmentGuideDefaults.QITS_1899_DESK_GUIDE.contains(
            "Close finished work: a campaign, epic or feature"),
        "a kept-only-for-migration part must never be edited");

    String key = DevelopmentGuideDefaults.key("desk");
    AgentSurfaceConfigurationDto part = surfaces.get(key);
    surfaces.save(key, withText(part, DevelopmentGuideDefaults.QITS_1899_DESK_GUIDE), null);

    assertTrue(guide.rollForward() >= 1);

    assertTrue(
        read("desk").getString("markdown").contains("Close finished work: an epic or feature"));
  }

  /**
   * qits-2573: the desk variant says a slot opens when a workspace lease can be granted and none of
   * the project's workspaces waits, not against max_running; an unedited row holding the text
   * before it rolls forward on boot.
   */
  @Test
  public void theDeskVariantSaysASlotOpensWhenALeaseCanBeGranted() {
    assertFalse(
        DevelopmentGuideDefaults.DESK_GUIDE.contains("max_running"),
        DevelopmentGuideDefaults.DESK_GUIDE);
    assertTrue(
        DevelopmentGuideDefaults.QITS_2573_DESK_GUIDE.contains(
            "When an agent leaves and fewer items run than `max_running`"),
        "a kept-only-for-migration part must never be edited");

    String key = DevelopmentGuideDefaults.key("desk");
    AgentSurfaceConfigurationDto part = surfaces.get(key);
    surfaces.save(key, withText(part, DevelopmentGuideDefaults.QITS_2573_DESK_GUIDE), null);

    assertTrue(guide.rollForward() >= 1);

    assertTrue(
        read("desk")
            .getString("markdown")
            .contains(
                "When a workspace lease can be granted and none of your project's workspaces"
                    + " waits,\nyou are told a slot opened"));
  }

  /**
   * qits-1755: the desk variant moves a source that alone holds a shared request back; an
   * unedited row holding the qits-1756 text rolls forward on boot.
   */
  @Test
  public void anUneditedDeskPartRollsForwardFromQits1756() {
    String key = DevelopmentGuideDefaults.key("desk");
    AgentSurfaceConfigurationDto part = surfaces.get(key);
    surfaces.save(key, withText(part, DevelopmentGuideDefaults.QITS_1756_DESK_GUIDE), null);

    assertTrue(guide.rollForward() >= 1);

    assertTrue(read("desk").getString("markdown").contains("qits release-request move"));
  }

  /**
   * qits-1757: the desk variant closes finished work straight to DONE; an unedited row holding the
   * qits-1755 text rolls forward on boot.
   */
  @Test
  public void anUneditedDeskPartRollsForwardFromQits1755() {
    String key = DevelopmentGuideDefaults.key("desk");
    AgentSurfaceConfigurationDto part = surfaces.get(key);
    surfaces.save(key, withText(part, DevelopmentGuideDefaults.QITS_1755_DESK_GUIDE), null);

    assertTrue(guide.rollForward() >= 1);

    assertTrue(read("desk").getString("markdown").contains("Close finished work"));
  }

  /** qits-1724: the flow waits on the branch, never on a release request id or a fold's sha. */
  @Test
  public void theFlowWaitsOnTheBranch() {
    assertTrue(
        DevelopmentGuideDefaults.DEVELOPMENT_FLOW.contains(
            "## Waiting for your branch or a run: declare it and end your turn"));
    assertTrue(
        DevelopmentGuideDefaults.DEVELOPMENT_FLOW.contains(
            "qits wait branch <your branch> --repository <repository> --until live"));
    assertTrue(
        DevelopmentGuideDefaults.DEVELOPMENT_FLOW.contains(
            "qits wait branch <your branch> --until live"));
    assertFalse(
        DevelopmentGuideDefaults.DEVELOPMENT_FLOW.contains(
            "qits wait release-request <request id>"));
    assertEquals(
        List.of(
            DevelopmentGuideDefaults.QITS_1679_DEVELOPMENT_FLOW,
            DevelopmentGuideDefaults.QITS_1724_PREVIOUS_DEVELOPMENT_FLOW,
            DevelopmentGuideDefaults.QITS_1665_PREVIOUS_DEVELOPMENT_FLOW,
            DevelopmentGuideDefaults.QITS_1774_PREVIOUS_DEVELOPMENT_FLOW,
            DevelopmentGuideDefaults.QITS_1790_PREVIOUS_DEVELOPMENT_FLOW,
            DevelopmentGuideDefaults.QITS_1816_PREVIOUS_DEVELOPMENT_FLOW,
            DevelopmentGuideDefaults.QITS_706_PREVIOUS_DEVELOPMENT_FLOW,
            DevelopmentGuideDefaults.QITS_1899_PREVIOUS_DEVELOPMENT_FLOW,
            DevelopmentGuideDefaults.QITS_1960_PREVIOUS_DEVELOPMENT_FLOW,
            DevelopmentGuideDefaults.QITS_3131_PREVIOUS_DEVELOPMENT_FLOW,
            DevelopmentGuideDefaults.QITS_3118_PREVIOUS_DEVELOPMENT_FLOW,
            DevelopmentGuideDefaults.QITS_3177_PREVIOUS_DEVELOPMENT_FLOW,
            DevelopmentGuideDefaults.QITS_3298_PREVIOUS_DEVELOPMENT_FLOW,
            DevelopmentGuideDefaults.QITS_3462_PREVIOUS_DEVELOPMENT_FLOW),
        DevelopmentGuideDefaults.PREVIOUS.get(DevelopmentGuideDefaults.FLOW_KEY),
        "an unedited flow part rolls forward to the new text");
    assertTrue(
        DevelopmentGuideDefaults.QITS_1724_PREVIOUS_DEVELOPMENT_FLOW.contains(
            "qits wait release-request <request id>"),
        "the qits-1724 text is the one before qits wait branch existed");
  }

  /**
   * qits-1904: ordering is needs now that it exists (qits-1903) — dependsOn, campaign ordering and
   * milestones are gone. The flow gains a new paragraph under "A branch per work item", and a
   * block is for a ticket or an epic alike, a campaign never having blocked through this door. An
   * unedited row holding the text qits-1909 shipped rolls forward on boot.
   */
  @Test
  public void theFlowSpeaksNeedsForOrdering() {
    String flow = DevelopmentGuideDefaults.DEVELOPMENT_FLOW;
    assertTrue(flow.contains("**Ordering is needs.**"), flow);
    assertTrue(
        flow.contains(
            "needs: [{\"item\": \"<qualified id>\", \"status\": \"<STATUS>\"}]"),
        flow);
    assertTrue(flow.contains("a ticket tagged `condition`"), flow);
    assertTrue(flow.contains("for a ticket or an epic alike, and say what is in the way"), flow);
    assertFalse(flow.contains("for a ticket, an epic or a campaign alike"), flow);

    assertFalse(
        DevelopmentGuideDefaults.QITS_1899_PREVIOUS_DEVELOPMENT_FLOW.contains(
            "**Ordering is needs.**"),
        "a kept-only-for-migration part must never be edited");
    assertTrue(
        DevelopmentGuideDefaults.QITS_1899_PREVIOUS_DEVELOPMENT_FLOW.contains(
            "for a ticket, an epic or a campaign alike, and say what is in the way"),
        "a kept-only-for-migration part must never be edited");

    String key = DevelopmentGuideDefaults.FLOW_KEY;
    AgentSurfaceConfigurationDto part = surfaces.get(key);
    surfaces.save(
        key, withText(part, DevelopmentGuideDefaults.QITS_1899_PREVIOUS_DEVELOPMENT_FLOW), null);

    assertTrue(guide.rollForward() >= 1);

    assertTrue(read("agent").getString("markdown").contains("**Ordering is needs.**"));
  }

  /**
   * qits-1960: a change that lands through a maintenance bump has no branch to wait on, so the flow
   * names the ReleaseRequestStateChanged waits that do fire for one. An unedited row holding the
   * text before rolls forward on boot.
   */
  @Test
  public void theFlowTeachesWaitingOnABump() {
    String flow = DevelopmentGuideDefaults.DEVELOPMENT_FLOW;
    assertTrue(flow.contains("--when 'branches[]=<bump branch> state=REJECTED'"), flow);
    assertTrue(
        flow.contains("--when 'repoName=<repository> branches[]^=maintenance/ state=FINALIZED'"),
        flow);
    assertFalse(
        DevelopmentGuideDefaults.QITS_1960_PREVIOUS_DEVELOPMENT_FLOW.contains("machine bump"),
        "a kept-only-for-migration part must never be edited");

    String key = DevelopmentGuideDefaults.FLOW_KEY;
    AgentSurfaceConfigurationDto part = surfaces.get(key);
    surfaces.save(
        key, withText(part, DevelopmentGuideDefaults.QITS_1960_PREVIOUS_DEVELOPMENT_FLOW), null);

    assertTrue(guide.rollForward() >= 1);

    assertTrue(read("agent").getString("markdown").contains("only through a machine bump"));
  }

  /**
   * qits-1816: the flow sends a red automation to regenerate, not to ci retry, and an unedited flow
   * row holding the text before rolls forward on boot. The earlier texts in PREVIOUS keep their
   * exact shipped wording, or the rows still holding them would never match.
   */
  @Test
  public void anUneditedFlowPartRollsForwardFromQits1816() {
    assertTrue(
        DevelopmentGuideDefaults.DEVELOPMENT_FLOW.contains(
            "`qits release-request regenerate --kind <kind>`"));
    for (String previous : DevelopmentGuideDefaults.PREVIOUS.get(DevelopmentGuideDefaults.FLOW_KEY)) {
      if (previous.equals(DevelopmentGuideDefaults.QITS_706_PREVIOUS_DEVELOPMENT_FLOW)
          || previous.equals(DevelopmentGuideDefaults.QITS_1899_PREVIOUS_DEVELOPMENT_FLOW)
          || previous.equals(DevelopmentGuideDefaults.QITS_1960_PREVIOUS_DEVELOPMENT_FLOW)
          || previous.equals(DevelopmentGuideDefaults.QITS_3131_PREVIOUS_DEVELOPMENT_FLOW)
          || previous.equals(DevelopmentGuideDefaults.QITS_3118_PREVIOUS_DEVELOPMENT_FLOW)
          || previous.equals(DevelopmentGuideDefaults.QITS_3177_PREVIOUS_DEVELOPMENT_FLOW)
          || previous.equals(DevelopmentGuideDefaults.QITS_3298_PREVIOUS_DEVELOPMENT_FLOW)
          || previous.equals(DevelopmentGuideDefaults.QITS_3462_PREVIOUS_DEVELOPMENT_FLOW)) {
        continue; // shipped after qits-1816, so it carries qits-1816's paragraph by right
      }
      assertFalse(previous.contains("A red automation"), "a previous text was rewritten");
    }
    String key = DevelopmentGuideDefaults.FLOW_KEY;
    AgentSurfaceConfigurationDto flow = surfaces.get(key);
    surfaces.save(
        key, withText(flow, DevelopmentGuideDefaults.QITS_1816_PREVIOUS_DEVELOPMENT_FLOW), null);

    assertTrue(guide.rollForward() >= 1);

    assertTrue(
        read("agent").getString("markdown").contains("qits release-request regenerate --kind"));
  }

  /**
   * qits-706: the flow says qits-githost refuses, on every repository, a commit fitting no
   * commit-message variant, names the five, and drops the opt-in file, the exemptions and the
   * break-glass; an unedited row of the text before rolls forward.
   */
  @Test
  public void anUneditedFlowPartRollsForwardFromQits706() {
    String current = DevelopmentGuideDefaults.DEVELOPMENT_FLOW;
    for (String variant :
        new String[] {
          "- SUBJECT `feat(qits-1337): ...`",
          "- BUMP `bump(<group>): <n> dependencies`",
          "- RELEASE `release(<version>): ...`",
          "- PLATFORM `chore(platform): ...`",
          "- MERGE: any merge commit"
        }) {
      assertTrue(current.contains(variant), variant);
    }
    assertTrue(current.contains("There is no opt-in file, no exemption and no break-glass"));
    assertTrue(current.contains("`GET /projects/api/repositories/{id}/commit-subjects`"));
    for (String gone :
        new String[] {"commit-subjects.yml", "enforce: true", "qits.subject-bypass", "are exempt"}) {
      assertFalse(current.contains(gone), gone);
    }
    assertTrue(
        DevelopmentGuideDefaults.QITS_706_PREVIOUS_DEVELOPMENT_FLOW.contains("qits.subject-bypass"),
        "the qits-706 text is the one with the opt-in guard and its break-glass");

    String key = DevelopmentGuideDefaults.FLOW_KEY;
    AgentSurfaceConfigurationDto flow = surfaces.get(key);
    surfaces.save(
        key, withText(flow, DevelopmentGuideDefaults.QITS_706_PREVIOUS_DEVELOPMENT_FLOW), null);

    assertTrue(guide.rollForward() >= 1);

    assertTrue(read("agent").getString("markdown").contains("- PLATFORM `chore(platform): ...`"));
  }

  /** qits-1724: an unedited flow row holding the qits-1724 text rolls forward on boot. */
  @Test
  public void anUneditedFlowPartRollsForwardFromQits1724() {
    String key = DevelopmentGuideDefaults.FLOW_KEY;
    AgentSurfaceConfigurationDto flow = surfaces.get(key);
    surfaces.save(
        key, withText(flow, DevelopmentGuideDefaults.QITS_1724_PREVIOUS_DEVELOPMENT_FLOW), null);

    assertTrue(guide.rollForward() >= 1);

    assertTrue(read("agent").getString("markdown").contains("qits wait branch"));
  }

  /**
   * qits-1665: the flow says to move a source that alone blocks a shared request to the next one,
   * never to force-push it out; an unedited row of the text before rolls forward. The desk's own
   * brief is left to a follow-up, for the owner to approve on its own.
   */
  @Test
  public void theFlowMovesABlockingSourceToTheNextRequest() {
    String flow = DevelopmentGuideDefaults.DEVELOPMENT_FLOW;
    assertTrue(flow.contains("`qits release-request move --project <project> --repository <repository>"));
    assertTrue(flow.contains("Never force-push a branch to take it out of a request"));
    assertTrue(flow.contains("If your own branch blocks a shared request,\nmove it yourself"));
    assertFalse(
        DevelopmentGuideDefaults.QITS_1665_PREVIOUS_DEVELOPMENT_FLOW.contains("release-request move"),
        "the qits-1665 text is the one before the move existed");

    String key = DevelopmentGuideDefaults.FLOW_KEY;
    surfaces.save(
        key,
        withText(surfaces.get(key), DevelopmentGuideDefaults.QITS_1665_PREVIOUS_DEVELOPMENT_FLOW),
        null);

    assertTrue(guide.rollForward() >= 1);

    assertTrue(read("agent").getString("markdown").contains(DevelopmentGuideDefaults.DEVELOPMENT_FLOW));
  }

  /**
   * qits-1790: the flow tells an agent to file tickets and epics, not ideas, which only the desk and
   * admins write; an unedited row of the text before rolls forward.
   */
  @Test
  public void theFlowFilesWorkNotIdeas() {
    String flow = DevelopmentGuideDefaults.DEVELOPMENT_FLOW;
    assertTrue(flow.contains("## File work, not ideas"));
    assertTrue(flow.contains("`qits work create`"));
    assertTrue(flow.contains("only the delivery desk and admins write"));
    assertTrue(flow.contains("`@desk` comment"));
    assertFalse(
        DevelopmentGuideDefaults.QITS_1790_PREVIOUS_DEVELOPMENT_FLOW.contains("File work, not ideas"),
        "the qits-1790 text is the one before the section existed");

    String key = DevelopmentGuideDefaults.FLOW_KEY;
    surfaces.save(
        key,
        withText(surfaces.get(key), DevelopmentGuideDefaults.QITS_1790_PREVIOUS_DEVELOPMENT_FLOW),
        null);

    assertTrue(guide.rollForward() >= 1);

    assertTrue(read("agent").getString("markdown").contains(DevelopmentGuideDefaults.DEVELOPMENT_FLOW));
  }

  /** qits-1724: the workstation guide waits on the branch too. */
  @Test
  public void theWorkstationGuideWaitsOnTheBranch() {
    assertTrue(
        DevelopmentGuideDefaults.WORKSTATION_GUIDE.contains(
            "Then wait for the outcome\non your branch (`qits wait branch <branch> --until"
                + " live`) or on the item's final state,\nnever on a request id or a fold."));
    assertEquals(
        List.of(
            DevelopmentGuideDefaults.QITS_1679_WORKSTATION_GUIDE,
            DevelopmentGuideDefaults.QITS_1724_PREVIOUS_WORKSTATION_GUIDE,
            DevelopmentGuideDefaults.QITS_2082_PREVIOUS_WORKSTATION_GUIDE,
            DevelopmentGuideDefaults.QITS_3131_PREVIOUS_WORKSTATION_GUIDE,
            DevelopmentGuideDefaults.QITS_3118_PREVIOUS_WORKSTATION_GUIDE,
            DevelopmentGuideDefaults.QITS_3177_PREVIOUS_WORKSTATION_GUIDE,
            DevelopmentGuideDefaults.QITS_3298_PREVIOUS_WORKSTATION_GUIDE,
            DevelopmentGuideDefaults.QITS_3462_PREVIOUS_WORKSTATION_GUIDE,
            DevelopmentGuideDefaults.QITS_3428_PREVIOUS_WORKSTATION_GUIDE),
        DevelopmentGuideDefaults.PREVIOUS.get(DevelopmentGuideDefaults.key("workstation")),
        "an unedited workstation part rolls forward to the new text");
  }

  /** qits-1724: an unedited workstation row holding the qits-1724 text rolls forward on boot. */
  @Test
  public void anUneditedWorkstationPartRollsForwardFromQits1724() {
    String key = DevelopmentGuideDefaults.key("workstation");
    AgentSurfaceConfigurationDto part = surfaces.get(key);
    surfaces.save(
        key, withText(part, DevelopmentGuideDefaults.QITS_1724_PREVIOUS_WORKSTATION_GUIDE), null);

    assertTrue(guide.rollForward() >= 1);

    assertTrue(
        read("workstation")
            .getString("markdown")
            .contains("qits wait branch <branch> --until live"));
  }

  @Test
  public void theProjectAgentVariantIsSelectableByName() {
    given()
        .queryParam("for", "project-agent")
        .when()
        .get("/projects/api/guide")
        .then()
        .statusCode(200);
    assertEquals("project-agent", read(" Project-Agent ").getString("variant"));
  }

  @Test
  public void anUnknownVariantIsA400() {
    given().queryParam("for", "kiosk").when().get("/projects/api/guide").then().statusCode(400);
  }

  @Test
  public void noVariantNamedDetectsItFromTheCredential() {
    String project = "11111111-2222-3333-4444-555555555555";
    assertEquals("agent", detect(AgentTokens.token(Map.of("project", project), "qits:agent")));
    assertEquals(
        "agent", detect(AgentTokens.token(Map.of(), "qits:agent", "qits:admin-agent")));
    assertEquals(
        "desk",
        detect(
            AgentTokens.token(
                Map.of("project", project), "qits:agent", "qits:desk", "qits:desk-admin")));
    assertEquals(
        "refinement",
        detect(
            AgentTokens.token(
                Map.of("project", project, "entity", "e-1"), "qits:agent")));
    assertEquals("workstation", detect(AgentTokens.token(Map.of(), "qits:admin")));
    // qits-2599: a long-running project agent's token names its context kind.
    assertEquals(
        "project-agent",
        detect(
            AgentTokens.token(
                Map.of("project", project, "context_kind", "project-agent"), "qits:agent")));
    assertEquals(
        "agent",
        detect(
            AgentTokens.token(
                Map.of("project", project, "context_kind", "agent-container"), "qits:agent")));
    assertEquals(
        "desk",
        detect(
            AgentTokens.token(
                Map.of("project", project, "context_kind", "desk-delivery"),
                "qits:agent",
                "qits:desk")));
  }

  private String detect(SecurityIdentity caller) {
    DevelopmentGuideController door = new DevelopmentGuideController();
    door.guide = guide;
    door.identity = caller;
    DevelopmentGuideController.GuideResponse answer = door.get(null);
    assertTrue(answer.detected());
    assertTrue(answer.markdown().startsWith("# Development guide: " + headingOf(answer.variant())));
    return answer.variant();
  }

  private static String headingOf(String variant) {
    return switch (variant) {
      case "agent" -> "workspace agent";
      case "desk" -> "delivery desk";
      case "refinement" -> "refinement room";
      case "project-agent" -> "long-running project agent";
      default -> "workstation";
    };
  }

  @Test
  public void anEditedPartIsServedAndStaysOutOfTheSurfaceListing() {
    AgentSurfaceConfigurationDto flow = surfaces.get(DevelopmentGuideDefaults.FLOW_KEY);
    surfaces.save(DevelopmentGuideDefaults.FLOW_KEY, withText(flow, "# Edited flow"), "tester");

    assertTrue(read("agent").getString("markdown").contains("# Edited flow"));
    assertFalse(surfaces.history(DevelopmentGuideDefaults.FLOW_KEY).isEmpty(), "versioned");
    assertTrue(
        surfaces.listAll().stream()
            .noneMatch(s -> DevelopmentGuideDefaults.isGuideKey(s.surface())),
        "no guide row reaches the agent configuration document");
  }

  @Test
  public void theRolloutRewritesAnUneditedPreviousTextAndKeepsAnEdit() {
    String key = DevelopmentGuideDefaults.FLOW_KEY;
    AgentSurfaceConfigurationDto flow = surfaces.get(key);
    surfaces.save(key, withText(flow, "old shipped flow"), null);

    // Read back over HTTP: this method's own session would answer its first read again.
    assertTrue(read("agent").getString("markdown").contains("old shipped flow"));
    assertEquals(1, guide.rollForward(Map.of(key, List.of("older flow", "old shipped flow"))));
    assertTrue(
        read("agent").getString("markdown").contains(DevelopmentGuideDefaults.DEVELOPMENT_FLOW));

    surfaces.save(key, withText(flow, "an owner's edit"), "owner");
    assertEquals(0, guide.rollForward(Map.of(key, List.of("old shipped flow"))));
    assertTrue(read("agent").getString("markdown").contains("an owner's edit"));
  }

  @Test
  public void theDeskNeverEditsTheGuide() {
    AgentSurfaceConfigurationController door = new AgentSurfaceConfigurationController();
    door.surfaces = surfaces;
    door.identity =
        AgentTokens.token(Map.of(), "qits:agent", "qits:desk", "qits:desk-admin");
    DomainException refusal =
        assertThrows(
            DomainException.class,
            () ->
                door.update(
                    "guide.desk",
                    new AgentSurfaceConfigurationController.SurfaceUpdateRequest(
                        "CLAUDE", "", "", false, "SKIP_PERMISSIONS", false, "x", "", List.of(),
                        List.of())));
    assertEquals(403, refusal.statusCode());
  }

  private static AgentSurfaceConfigurationDto withPrompts(
      AgentSurfaceConfigurationDto row, String systemPrompt, String initialPrompt) {
    return new AgentSurfaceConfigurationDto(
        row.surface(),
        row.harness(),
        row.model(),
        row.effort(),
        row.remoteControl(),
        row.permissionMode(),
        row.activityTracking(),
        systemPrompt,
        initialPrompt,
        row.mcpServers(),
        row.externalMcpServers(),
        false);
  }

  private static AgentSurfaceConfigurationDto withText(AgentSurfaceConfigurationDto row, String text) {
    return new AgentSurfaceConfigurationDto(
        row.surface(),
        row.harness(),
        row.model(),
        row.effort(),
        row.remoteControl(),
        row.permissionMode(),
        row.activityTracking(),
        text,
        row.initialPrompt(),
        row.mcpServers(),
        row.externalMcpServers(),
        false);
  }
}
