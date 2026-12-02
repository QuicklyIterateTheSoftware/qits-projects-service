package eu.wohlben.qits.projects.control;

import static org.junit.jupiter.api.Assertions.assertEquals;

import org.junit.jupiter.api.Test;

/**
 * The exact absolute urls {@link ConfiguredGitHostAddress} builds — the contract every wire call in
 * {@code gitmirror} and {@code HttpGitHostRepositories} is pointed at. The discipline is to assert
 * the address itself, not the constant, because a path that stops matching
 * qits-githost's {@code /git/<repoId>} raises nothing anywhere — every mirror
 * clone, fetch and lifecycle call would simply 404.
 */
class ConfiguredGitHostAddressTest {

  private ConfiguredGitHostAddress address(String gitHostUrl) {
    ConfiguredGitHostAddress address = new ConfiguredGitHostAddress();
    address.gitHostUrl = gitHostUrl;
    return address;
  }

  @Test
  void fetchUrlIsTheGitHostSegment() {
    assertEquals(
        "https://githost.qits.example.test/git/repo-1",
        address("https://githost.qits.example.test").fetchUrl("repo-1"));
  }

  @Test
  void aTrailingSlashOnTheConfiguredBaseIsStripped() {
    assertEquals(
        "https://githost.qits.example.test/git/repo-1",
        address("https://githost.qits.example.test/").fetchUrl("repo-1"));
  }

  @Test
  void pushUrlIsTheSameAddressAsFetchUrl() {
    ConfiguredGitHostAddress address = address("https://githost.qits.example.test");

    assertEquals(address.fetchUrl("repo-1"), address.pushUrl("repo-1"), "one address, not two");
  }

  @Test
  void aDifferentHostAndSchemeAreHonoured() {
    assertEquals(
        "https://githost.example.internal/git/qits-qits",
        address("https://githost.example.internal").fetchUrl("qits-qits"));
  }

  @Test
  void namedPushUrlIsTheSlugAndNameRouteOnTheSameHost() {
    assertEquals(
        "https://githost.qits.example.test/git/qits/qits-ci-service",
        address("https://githost.qits.example.test/")
            .namedPushUrl("repo-1", "qits", "qits-ci-service"));
  }

  @Test
  void aMissingOrUnusableNameFallsBackToTheIdAddress() {
    ConfiguredGitHostAddress address = address("https://githost.qits.example.test");
    String byId = address.pushUrl("repo-1");

    assertEquals(byId, address.namedPushUrl("repo-1", null, "qits-ci-service"));
    assertEquals(byId, address.namedPushUrl("repo-1", "qits", null));
    assertEquals(byId, address.namedPushUrl("repo-1", "qits", " "));
    assertEquals(byId, address.namedPushUrl("repo-1", "qits", "a/b"));
    assertEquals(byId, address.namedPushUrl("repo-1", "..", "qits-ci-service"));
    assertEquals(byId, address.namedPushUrl("repo-1", "qits", "x..y"));
    assertEquals(byId, address.namedPushUrl("repo-1", "qits", "-n"));
  }
}
