package eu.wohlben.qits.projects.contracts;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.ArrayList;
import java.util.Iterator;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;
import java.util.function.UnaryOperator;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** The recorder's machinery, without an application: freezing, rendering, comparing, filtering. */
class GoldenMasterMachineryTest {

  private static final ObjectMapper JSON = new ObjectMapper();

  private static JsonNode json(String text) throws Exception {
    return JSON.readTree(text);
  }

  // --- freezing --------------------------------------------------------------------------------

  @Test
  void idsAreNumberedByFirstAppearanceAfterTheSeededParams() throws Exception {
    String project = UUID.randomUUID().toString();
    String a = UUID.randomUUID().toString();
    String b = UUID.randomUUID().toString();
    JsonNode answer =
        json(
            "{\"entries\":[{\"id\":\""
                + a
                + "\",\"projectId\":\""
                + project
                + "\"},{\"id\":\""
                + b
                + "\",\"projectId\":\""
                + project
                + "\",\"url\":\"/git/"
                + a
                + ".git\"}]}");

    Freezer freezer = new Freezer().seed(List.of(project));
    JsonNode frozen = freezer.freeze(answer);

    assertEquals(
        "{\"entries\":[{\"id\":\"00000000-0000-4000-8000-000000000002\","
            + "\"projectId\":\"00000000-0000-4000-8000-000000000001\"},"
            + "{\"id\":\"00000000-0000-4000-8000-000000000003\","
            + "\"projectId\":\"00000000-0000-4000-8000-000000000001\","
            + "\"url\":\"/git/00000000-0000-4000-8000-000000000002.git\"}]}",
        frozen.toString());
    assertEquals("00000000-0000-4000-8000-000000000001", freezer.freezeParam(project));
    assertEquals(List.of("$.entries[*].id", "$.entries[*].projectId"), freezer.idPaths());
    assertEquals(List.of("$.entries[*].url"), freezer.stringPaths());
  }

  // --- sticky id numbers (qits-1915) ------------------------------------------------------------

  private static String id() {
    return UUID.randomUUID().toString();
  }

  private static String f(int n) {
    return Freezer.frozenId(n);
  }

  @Test
  void withoutPinsParamsNumberInKeyOrderAsBefore() throws Exception {
    Map<String, String> params = new TreeMap<>(Map.of("b", id(), "a", id(), "c", "4711"));
    String other = id();
    Freezer pinned = new Freezer().seed(params, Map.of());
    Freezer legacy = new Freezer().seed(params.values());
    JsonNode answer = json("{\"x\":\"" + other + "\",\"a\":\"" + params.get("a") + "\"}");

    assertEquals(f(1), pinned.freezeParam(params.get("a")));
    assertEquals(f(2), pinned.freezeParam(params.get("b")));
    assertEquals(legacy.freeze(answer), pinned.freeze(answer));
    assertEquals("{\"x\":\"" + f(3) + "\",\"a\":\"" + f(1) + "\"}", pinned.freeze(answer).toString());
  }

  @Test
  void aRemovedParamLeavesAGapAndTheOthersKeepTheirNumbers() throws Exception {
    // committed: a=1, campaignId=2, c=3; campaignId is gone now
    Map<String, String> committed = Map.of("a", f(1), "campaignId", f(2), "c", f(3));
    Map<String, String> params = Map.of("a", id(), "c", id());
    String answerOnly = id();
    Freezer freezer = new Freezer().seed(params, committed);

    assertEquals(f(1), freezer.freezeParam(params.get("a")));
    assertEquals(f(3), freezer.freezeParam(params.get("c")));
    assertEquals("\"" + f(4) + "\"", freezer.freeze(json("\"" + answerOnly + "\"")).toString());
  }

  @Test
  void anAddedParamTakesTheHighestNumberPlusOne() {
    // committed: b=1, d=2; "a" sorts first but is new
    Map<String, String> committed = Map.of("b", f(1), "d", f(2));
    Map<String, String> params = Map.of("a", id(), "b", id(), "d", id());
    Freezer freezer = new Freezer().seed(params, committed);

    assertEquals(f(3), freezer.freezeParam(params.get("a")));
    assertEquals(f(1), freezer.freezeParam(params.get("b")));
    assertEquals(f(2), freezer.freezeParam(params.get("d")));
  }

  @Test
  void answerOnlyIdsNumberAboveEveryPinnedOne() throws Exception {
    // a pin above a gap: the answer's ids go above it, never into the gap
    Map<String, String> committed = Map.of("a", f(1), "z", f(7));
    Map<String, String> params = Map.of("a", id(), "z", id());
    String x = id();
    String y = id();
    Freezer freezer = new Freezer().seed(params, committed);

    assertEquals(
        "[\"" + f(8) + "\",\"" + f(9) + "\",\"" + f(7) + "\"]",
        freezer.freeze(json("[\"" + x + "\",\"" + y + "\",\"" + params.get("z") + "\"]")).toString());
  }

  @Test
  void aCommittedValueNotOfTheFrozenFormPinsNothing() {
    Map<String, String> params = Map.of("a", id(), "b", id());
    Map<String, String> committed = Map.of("a", id(), "b", "00000000-0000-4000-8000-00000000000g");
    Freezer freezer = new Freezer().seed(params, committed);

    assertEquals(f(1), freezer.freezeParam(params.get("a")));
    assertEquals(f(2), freezer.freezeParam(params.get("b")));
  }

  @Test
  void twoParamsNamingOneEntityShareTheFirstNumber() {
    String shared = id();
    // committed (inconsistently) gave them 2 and 5: the first in key order wins
    Map<String, String> committed = Map.of("a", f(2), "b", f(5), "c", f(1));
    Map<String, String> params = Map.of("a", shared, "b", shared.toUpperCase(), "c", id());
    Freezer freezer = new Freezer().seed(params, committed);

    assertEquals(f(2), freezer.freezeParam(params.get("a")));
    assertEquals(f(2), freezer.freezeParam(params.get("b")));
    assertEquals(f(1), freezer.freezeParam(params.get("c")));
  }

  @Test
  void aNumberPinnedTwiceToDifferentEntitiesPinsOnlyTheFirst() {
    Map<String, String> committed = Map.of("a", f(1), "b", f(1));
    Map<String, String> params = Map.of("a", id(), "b", id());
    Freezer freezer = new Freezer().seed(params, committed);

    assertEquals(f(1), freezer.freezeParam(params.get("a")));
    assertEquals(f(2), freezer.freezeParam(params.get("b")));
  }

  @Test
  void committedParamsAreReadPerSlugAndAbsentWithoutAnIndex(@TempDir Path dir) throws Exception {
    assertEquals(Map.of(), GoldenMasterRecordingTest.committedParams(dir.resolve("index.json")));
    Files.writeString(
        dir.resolve("index.json"),
        "{\"states\":[{\"slug\":\"s\",\"params\":{\"projectId\":\"" + f(1) + "\"}}]}");
    assertEquals(
        Map.of("s", Map.of("projectId", f(1))),
        GoldenMasterRecordingTest.committedParams(dir.resolve("index.json")));
  }

  @Test
  void aSequenceParamFreezesToItsOrdinalInTheParamAndInAnIdMemberOnly() throws Exception {
    Freezer freezer = new Freezer().sequences(List.of("4711"));
    JsonNode frozen =
        freezer.freeze(json("{\"refinement\":{\"id\":4711,\"ahead\":4711,\"roomId\":4711}}"));
    assertEquals("{\"refinement\":{\"id\":1,\"ahead\":4711,\"roomId\":1}}", frozen.toString());
    assertEquals("1", freezer.freezeParam("4711"));
    assertEquals("4712", freezer.freezeParam("4712"));
    assertEquals(List.of("$.refinement.id", "$.refinement.roomId"), freezer.numberPaths());
  }

  @Test
  void onlyAWholeUuidIsAnIdPathAndAStringContainingOneIsAStringPath() throws Exception {
    String missing = UUID.randomUUID().toString();
    Freezer freezer = new Freezer().seed(List.of(missing));
    JsonNode frozen =
        freezer.freeze(
            json(
                "{\"id\":\""
                    + missing
                    + "\",\"message\":\"Project not found: "
                    + missing
                    + "\"}"));
    assertEquals(
        "{\"id\":\"00000000-0000-4000-8000-000000000001\","
            + "\"message\":\"Project not found: 00000000-0000-4000-8000-000000000001\"}",
        frozen.toString());
    assertEquals(List.of("$.id"), freezer.idPaths());
    assertEquals(List.of("$.message"), freezer.stringPaths());
    assertEquals(List.of(), freezer.instantPaths());
  }

  @Test
  void anInstantInsideALongerStringIsFrozenInPlaceAndTheStringIsAStringPath() throws Exception {
    Freezer freezer = new Freezer();
    JsonNode frozen =
        freezer.freeze(
            json(
                "{\"snapshot\":\"{\\\"createdAt\\\":\\\"2026-10-06T16:22:27.123456Z\\\"}\"}"));
    assertEquals(
        "{\"snapshot\":\"{\\\"createdAt\\\":\\\"2026-01-01T00:00:00Z\\\"}\"}",
        frozen.toString());
    assertEquals(List.of("$.snapshot"), freezer.stringPaths());
    assertEquals(List.of(), freezer.instantPaths());
  }

  @Test
  void numbersAreHexInATwelveDigitLastGroup() {
    assertEquals("00000000-0000-4000-8000-00000000000a", Freezer.frozenId(10));
    assertEquals("00000000-0000-4000-8000-000000000010", Freezer.frozenId(16));
  }

  @Test
  void freezingIsDeterministicAcrossFreshIds() throws Exception {
    String first = recordWithFreshIds();
    String second = recordWithFreshIds();
    assertEquals(first, second);
  }

  private static String recordWithFreshIds() throws Exception {
    String project = UUID.randomUUID().toString();
    String repo = UUID.randomUUID().toString();
    String token = UUID.randomUUID().toString().substring(0, 8);
    JsonNode answer =
        json(
            "{\"repository\":{\"id\":\""
                + repo
                + "\",\"name\":\"contract-"
                + token
                + "-contract-"
                + token
                + "\",\"projectId\":\""
                + project
                + "\",\"lastBackup\":{\"at\":\"2026-09-30T12:34:56.789123Z\"}}}");
    Freezer freezer = new Freezer().seed(List.of(project, repo)).uniqueTokens(List.of(token));
    return GoldenJson.render(freezer.freeze(answer))
        + freezer.idPaths()
        + freezer.instantPaths()
        + freezer.stringPaths();
  }

  @Test
  void instantsAndUniqueTokensAreFrozenAndRecorded() throws Exception {
    Freezer freezer = new Freezer().uniqueTokens(List.of("3fa9c2e1"));
    JsonNode frozen =
        freezer.freeze(
            json(
                "{\"slug\":\"contract-3fa9c2e1\",\"at\":\"2026-09-30T12:34:56+02:00\","
                    + "\"day\":\"2026-09-30\",\"name\":\"fixed\"}"));
    assertEquals(
        "{\"slug\":\"contract-00000001\",\"at\":\"2026-01-01T00:00:00Z\","
            + "\"day\":\"2026-09-30\",\"name\":\"fixed\"}",
        frozen.toString());
    assertEquals(List.of("$.at"), freezer.instantPaths());
    assertEquals(List.of("$.slug"), freezer.stringPaths());
    assertEquals(List.of(), freezer.idPaths());
  }

  /** qits-1185: a version bump that changes a token's length must not change the recording. */
  @Test
  void aUniqueTokenFreezesToTheSameWidthWhateverItsLength() throws Exception {
    for (String version : List.of("2026.1010.154418", "2026.1011.82728")) {
      Freezer freezer = new Freezer().uniqueTokens(List.of(version));
      assertEquals(
          "{\"version\":\"00000001\"}",
          freezer.freeze(json("{\"version\":\"" + version + "\"}")).toString());
    }
  }

  @Test
  void aKeyThatIsNotAPlainIdentifierIsBracketed() throws Exception {
    Freezer freezer = new Freezer();
    freezer.freeze(json("{\"odd-key\":\"" + UUID.randomUUID() + "\"}"));
    assertEquals(List.of("$['odd-key']"), freezer.idPaths());
  }

  /**
   * A map keyed by qualified id (qits-969, {@code POST /work/transition}): the key's token is frozen
   * as the param's is, the object is a {@code frozen.keys} path, and what lies beneath is {@code .*}.
   */
  @Test
  void aKeyHoldingAUniqueTokenIsFrozenAndRecorded() throws Exception {
    String id = UUID.randomUUID().toString();
    Freezer freezer = new Freezer().uniqueTokens(List.of("3fa9c2e1"));
    assertEquals("contract-00000001-1", freezer.freezeParam("contract-3fa9c2e1-1"));
    JsonNode frozen =
        freezer.freeze(
            json("{\"contract-3fa9c2e1-1\":{\"id\":\"" + id + "\",\"title\":\"fixed\"}}"));
    assertEquals(
        "{\"contract-00000001-1\":{\"id\":\"00000000-0000-4000-8000-000000000001\","
            + "\"title\":\"fixed\"}}",
        frozen.toString());
    assertEquals(List.of("$"), freezer.keyPaths());
    assertEquals(List.of("$.*.id"), freezer.idPaths());
  }

  // --- rendering -------------------------------------------------------------------------------

  @Test
  void filesAreTwoSpacePrettyPrintedWithATrailingNewline() throws Exception {
    assertEquals(
        "{\n  \"a\": 1,\n  \"b\": [\n    \"x\",\n    null\n  ],\n  \"c\": {},\n  \"d\": []\n}\n",
        GoldenJson.render(json("{\"a\":1,\"b\":[\"x\",null],\"c\":{},\"d\":[]}")));
  }

  // --- comparing -------------------------------------------------------------------------------

  @Test
  void aRecordedFileThatDiffersFromTheCommittedOneFails(@TempDir Path dir) throws Exception {
    Path golden = dir.resolve("getProject.json");
    Files.writeString(golden, "{\n  \"name\": \"before\"\n}\n");

    AssertionError failure =
        assertThrows(
            AssertionError.class,
            () ->
                GoldenFiles.compareOrWrite(
                    golden, "{\n  \"name\": \"after\"\n}\n", false, UnaryOperator.identity()));

    assertTrue(failure.getMessage().contains("-  \"name\": \"before\""), failure.getMessage());
    assertTrue(failure.getMessage().contains("+  \"name\": \"after\""), failure.getMessage());
    assertTrue(failure.getMessage().contains("@@ -1,3 +1,3 @@"), failure.getMessage());
    assertTrue(
        failure.getMessage().indexOf("-  \"name\"") < failure.getMessage().indexOf("+  \"name\""),
        "the removed line reads before the added one");
    assertEquals("{\n  \"name\": \"before\"\n}\n", Files.readString(golden), "compare never writes");
  }

  @Test
  void anIdenticalFilePassesAndUpdateRewrites(@TempDir Path dir) throws Exception {
    Path golden = dir.resolve("nested").resolve("index.json");
    assertTrue(
        GoldenFiles.check(golden, "x\n", false, UnaryOperator.identity()).contains("No golden at"));
    assertNull(GoldenFiles.check(golden, "x\n", true, UnaryOperator.identity()));
    assertNull(GoldenFiles.check(golden, "x\n", false, UnaryOperator.identity()));
  }

  // --- the list filter -------------------------------------------------------------------------

  @Test
  void theListKeepsOnlyTheEntriesTheStateCreated() throws Exception {
    String mine = UUID.randomUUID().toString();
    String theirs = UUID.randomUUID().toString();
    JsonNode answer =
        json(
            "{\"entries\":[{\"project\":{\"id\":\""
                + theirs
                + "\"}},{\"project\":{\"id\":\""
                + mine
                + "\"}}]}");
    GoldenMasterRecordingTest.Interaction listing =
        new GoldenMasterRecordingTest.Interaction(
            "a project exists", "listProjects", "GET", "/x", 200, "$.entries", null);

    JsonNode kept = GoldenMasterRecordingTest.recordable(answer, listing, List.of(mine), List.of());

    assertEquals("{\"entries\":[{\"project\":{\"id\":\"" + mine + "\"}}]}", kept.toString());
  }

  @Test
  void aSortedListIgnoresTheRandomTokenInItsKey() throws Exception {
    GoldenMasterRecordingTest.Interaction listing =
        new GoldenMasterRecordingTest.Interaction(
            "s", "op", "GET", "/x", 200, null, "$.entries:repository.name");
    for (String token : List.of("00aa11bb", "ffee9988")) {
      JsonNode answer =
          json(
              "{\"entries\":[{\"repository\":{\"name\":\"contract-service\"}},"
                  + "{\"repository\":{\"name\":\"contract-"
                  + token
                  + "-contract-"
                  + token
                  + "\"}},{\"repository\":{\"name\":\"contract-daemon\"}}]}");
      JsonNode sorted =
          GoldenMasterRecordingTest.recordable(answer, listing, List.of(), List.of(token));
      assertEquals(
          "contract-" + token + "-contract-" + token,
          sorted.at("/entries/0/repository/name").asText());
      assertEquals("contract-daemon", sorted.at("/entries/1/repository/name").asText());
      assertEquals("contract-service", sorted.at("/entries/2/repository/name").asText());
    }
  }

  // --- which operation an interaction calls (qits-1934) -----------------------------------------

  private static final List<String> OPERATIONS =
      List.of(
          "GET /projects/api/work/{qualifiedId}",
          "GET /projects/api/work/{qualifiedId}/dossier",
          "GET /projects/api/work/{qualifiedId}/dossier/{pageId}",
          "GET /projects/api/work/{qualifiedId}/{page}",
          "PUT /projects/api/work/{qualifiedId}",
          "POST /projects/api/projects/{projectId}/repositories/backup-sync");

  @Test
  void anInteractionMatchesItsOperationByMethodAndPathWhateverItsParamsAreNamed() {
    assertEquals(
        "PUT /projects/api/work/{qualifiedId}",
        GoldenMasterRecordingTest.operation(OPERATIONS, "PUT", "/projects/api/work/{id}"));
    assertEquals(
        "POST /projects/api/projects/{projectId}/repositories/backup-sync",
        GoldenMasterRecordingTest.operation(
            OPERATIONS, "POST", "/projects/api/projects/{projectId}/repositories/backup-sync"));
  }

  @Test
  void aParamIsExactlyOneSegmentAndTheQueryIsDropped() {
    assertEquals(
        "GET /projects/api/work/{qualifiedId}/dossier/{pageId}",
        GoldenMasterRecordingTest.operation(
            OPERATIONS, "GET", "/projects/api/work/{qualifiedId}/dossier/data-flow?x=1"));
    assertNull(
        GoldenMasterRecordingTest.operation(
            OPERATIONS, "GET", "/projects/api/work/{qualifiedId}/dossier/data/flow"));
    assertNull(GoldenMasterRecordingTest.operation(OPERATIONS, "DELETE", "/projects/api/work/x"));
  }

  @Test
  void theTemplateWithTheMostLiteralSegmentsWins() {
    assertEquals(
        "GET /projects/api/work/{qualifiedId}/dossier",
        GoldenMasterRecordingTest.operation(
            OPERATIONS, "GET", "/projects/api/work/{qualifiedId}/dossier"));
    assertEquals(
        "GET /projects/api/work/{qualifiedId}/{page}",
        GoldenMasterRecordingTest.operation(
            OPERATIONS, "GET", "/projects/api/work/{qualifiedId}/comments"));
  }

  @Test
  void aBytesInteractionIsBodylessAndTheOthersAreNot() {
    GoldenMasterRecordingTest.Interaction bytes =
        GoldenMasterRecordingTest.Interaction.bytes(
            "s", "getContent", "/x/{id}/content", 200, "Content-Type", "Cache-Control");
    assertTrue(bytes.bodyless());
    assertEquals("GET", bytes.method());
    assertEquals(List.of("Content-Type", "Cache-Control"), bytes.responseHeaders());
    assertFalse(
        new GoldenMasterRecordingTest.Interaction("s", "op", "GET", "/x", 200, null, null)
            .bodyless());
  }

  @Test
  void slugsFollowTheFormat() {
    assertEquals(
        "a-project-with-3-repositories", ProviderStates.slug("a project with 3 repositories"));
    assertEquals("no-project-with-the-given-id", ProviderStates.slug("No project, with the given id"));
  }

  // --- publishes (qits-3314) -------------------------------------------------------------------

  @Test
  void anOperationThatPublishedNothingHasNoPublishesKey() {
    ObjectNode operation = JsonNodeFactory.instance.objectNode();
    GoldenMasterRecordingTest.putPublishes(operation, List.of());
    assertFalse(operation.has("publishes"));
  }

  @Test
  void publishesAreTheSortedDistinctNames() throws Exception {
    ObjectNode operation = JsonNodeFactory.instance.objectNode();
    GoldenMasterRecordingTest.putPublishes(
        operation, List.of("EntityTransitioned", "EntityCommented", "EntityTransitioned"));
    assertEquals(json("[\"EntityCommented\",\"EntityTransitioned\"]"), operation.get("publishes"));
  }

  @Test
  void theCommittedIndexSaysPublishesAreRecordedAndEveryListIsSortedAndNonEmpty() throws Exception {
    JsonNode index =
        JSON.readTree(
            GoldenFiles.repositoryRoot().resolve("golden-masters").resolve("index.json").toFile());
    List<String> keys = new ArrayList<>();
    index.fieldNames().forEachRemaining(keys::add);
    assertEquals(List.of("formatVersion", "provider", "publishesRecorded", "states"), keys);
    assertEquals(1, index.get("formatVersion").asInt());
    assertTrue(index.get("publishesRecorded").booleanValue());
    for (JsonNode state : index.get("states")) {
      for (JsonNode operation : state.get("operations")) {
        if (!operation.has("publishes")) {
          continue;
        }
        String where = state.get("slug").asText() + "/" + operation.get("operationId").asText();
        JsonNode publishes = operation.get("publishes");
        assertTrue(publishes.isArray() && !publishes.isEmpty(), where + ": empty publishes");
        List<String> names = new ArrayList<>();
        for (Iterator<JsonNode> it = publishes.elements(); it.hasNext(); ) {
          JsonNode name = it.next();
          assertTrue(name.isTextual() && !name.asText().isBlank(), where + ": " + name);
          names.add(name.asText());
        }
        assertEquals(names.stream().distinct().sorted().toList(), names, where);
      }
    }
  }
}
