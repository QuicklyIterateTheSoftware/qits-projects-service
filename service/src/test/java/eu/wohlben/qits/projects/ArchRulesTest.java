package eu.wohlben.qits.projects;

import com.tngtech.archunit.core.importer.ImportOption;
import com.tngtech.archunit.core.importer.Location;
import com.tngtech.archunit.junit.AnalyzeClasses;
import com.tngtech.archunit.junit.ArchTest;
import com.tngtech.archunit.junit.ArchTests;
import eu.wohlben.qits.archrules.HttpClientRules;
import eu.wohlben.qits.archrules.IdRules;

/**
 * The platform's shared ArchUnit rules over this module's classes. {@code service} is where every
 * host adapter that builds a {@code java.net.http.HttpClient} lives, so this is the completeness
 * guard for traced service-to-service HTTP: a class that calls {@code HttpClient.newBuilder()} or
 * {@code HttpClient.newHttpClient()} must also touch {@link
 * eu.wohlben.qits.http.QitsHttpClients} (inject it and {@code wrap(...)} the client) or declare
 * {@code @RawHttpClient(reason = "...")} for a client that must stay untraced — an external host, an
 * OTLP exporter.
 *
 * <p>The rule set lives in qits-arch-rules (qits-integrations-quarkus); a new set added there
 * arrives here as one more {@code @ArchTest} line, the same shape {@code domain}'s and {@code
 * entities}' own {@code ArchRulesTest} take for the causation-row guard.
 *
 * <p>The package scan reaches {@code domain} too, through its jar on this module's classpath, and
 * so also through the {@code domain} test-jar this module depends on. {@link
 * ImportOption.DoNotIncludeTests} drops only {@code target/test-classes} directories, so {@link
 * DoNotIncludeTestJars} drops the {@code -tests.jar}: test code is not what these rules govern.
 */
@AnalyzeClasses(
    packages = "eu.wohlben.qits.projects",
    importOptions = {
      ImportOption.DoNotIncludeTests.class,
      ArchRulesTest.DoNotIncludeTestJars.class
    })
class ArchRulesTest {

  @ArchTest static final ArchTests HTTP_CLIENTS = ArchTests.in(HttpClientRules.class);

  /**
   * New ids are UUIDv7 from {@code Ids.newId()}; {@code UUID.randomUUID()} only in a method that
   * declares {@code @RandomUuid(reason = "...")} for a secret, nonce or kept prefix (qits-2910).
   */
  @ArchTest static final ArchTests IDS = ArchTests.in(IdRules.class);

  /** Leaves out classes read from a Maven test-jar ({@code *-tests.jar}). */
  static final class DoNotIncludeTestJars implements ImportOption {
    @Override
    public boolean includes(Location location) {
      return !location.contains("-tests.jar");
    }
  }
}
