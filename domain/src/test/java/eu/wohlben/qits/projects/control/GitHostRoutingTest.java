package eu.wohlben.qits.projects.control;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/** The githost choice of qits-3142: the Go base only while its toggle is on (removed with qits-3168). */
class GitHostRoutingTest {

  private static final String JAVA = "https://githost.qits.example.test";
  private static final String GO = "https://githost-go.qits.example.test";

  private static GitHostRouting routing(String goUrl, GitHostToggles reader) {
    GitHostRouting routing = new GitHostRouting();
    routing.testReader = reader;
    routing.goUrl = Optional.ofNullable(goUrl);
    return routing;
  }

  private static GitHostToggles toggles(Map<String, Boolean> values) {
    return slug -> values.getOrDefault(slug, false);
  }

  @Test
  void toggleOffKeepsTodaysBase() {
    GitHostRouting routing = routing(GO + "/", toggles(Map.of()));

    assertEquals(JAVA, routing.base(GitHostRouting.Stage.API_READS, JAVA));
    assertEquals(JAVA, routing.base(GitHostRouting.Stage.WRITES, JAVA));
  }

  @Test
  void toggleOnAnswersTheGoBaseForItsStageOnly() {
    GitHostRouting routing = routing(GO + "/", toggles(Map.of("githost-go-writes", true)));

    assertEquals(GO, routing.base(GitHostRouting.Stage.WRITES, JAVA));
    assertEquals(JAVA, routing.base(GitHostRouting.Stage.API_READS, JAVA));
    assertEquals(JAVA, routing.base(GitHostRouting.Stage.AGENT_READS, JAVA));
  }

  @Test
  void noReaderOrNoGoUrlIsOff() {
    assertEquals(JAVA, routing(GO, null).base(GitHostRouting.Stage.WRITES, JAVA));
    GitHostToggles on = slug -> true;
    assertEquals(JAVA, routing(null, on).base(GitHostRouting.Stage.WRITES, JAVA));
    assertEquals(JAVA, routing(" ", on).base(GitHostRouting.Stage.WRITES, JAVA));
  }

  @Test
  void anUnconfiguredBaseStaysUnconfigured() {
    GitHostToggles on = slug -> true;
    assertEquals("", routing(GO, on).base(GitHostRouting.Stage.WRITES, ""));
    assertEquals(null, routing(GO, on).base(GitHostRouting.Stage.WRITES, null));
  }

  @Test
  void noRoutingBeanIsOff() {
    assertEquals(JAVA, GitHostRouting.base(null, GitHostRouting.Stage.WRITES, JAVA));
  }

  @Test
  void theAddressSplitsReadsFromWrites() {
    ConfiguredGitHostAddress address = new ConfiguredGitHostAddress();
    address.gitHostUrl = JAVA;
    address.routing = routing(GO, toggles(Map.of("githost-go-writes", true)));

    assertEquals(JAVA + "/git/repo-1", address.fetchUrl("repo-1"));
    assertEquals(GO + "/git/repo-1", address.pushUrl("repo-1"));
    assertEquals(GO + "/git/repo-1", address.writeUrl("repo-1"));
    assertEquals(GO + "/git/qits/a", address.namedPushUrl("repo-1", "qits", "a"));

    address.routing = routing(GO, toggles(Map.of("githost-go-api-reads", true)));
    assertEquals(GO + "/git/repo-1", address.fetchUrl("repo-1"));
    assertEquals(JAVA + "/git/repo-1", address.pushUrl("repo-1"));
  }
}
