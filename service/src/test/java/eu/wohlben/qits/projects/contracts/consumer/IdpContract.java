package eu.wohlben.qits.projects.contracts.consumer;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import eu.wohlben.qits.projects.contracts.GoldenFiles;
import eu.wohlben.qits.projects.contracts.consumer.ConsumerRow.Trigger;
import eu.wohlben.qits.projects.idphost.IdpClients;
import eu.wohlben.qits.projects.idphost.IdpSessionIntrospection;
import eu.wohlben.qits.projects.idphost.IdpTokens;
import eu.wohlben.qits.projects.idphost.IdpUserNames;
import eu.wohlben.qits.projects.targethost.SystemBearer;
import eu.wohlben.qits.projects.refinementhost.LegacyRefinementContainers;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.net.URI;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Properties;
import org.jose4j.jwk.JsonWebKey;
import org.jose4j.jwk.JsonWebKeySet;
import org.jose4j.jwk.RsaJsonWebKey;
import static eu.wohlben.qits.projects.contracts.consumer.ConsumerRow.json;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * <b>What qits-projects asks qits-idp</b> (ticket qits-1149): commissioned tokens and clients
 * (minted, listed, deleted), the session introspection behind every person-only door, and the
 * client-credentials token mint every bearer to a peer comes from.
 *
 * <p><b>Every call authenticates with this service's own client pair as HTTP Basic</b>, and qits-idp
 * records each door with the {@code Authorization} its state's caller presents ({@code
 * {authorization}}). So every row sends that header, and each client is configured with the pair
 * the state's header encodes: what the client puts on the wire is then exactly the header the
 * provider's state answers. The base is {@code quarkus.oidc-client.qits.auth-server-url}, which
 * ends in {@code /idp}.
 *
 * <p><b>The context ids are this service's, not the provider's</b>: a front desk's project and
 * a refinement's id are whatever this side commissions for, so the bodies carry
 * fixed examples rather than state parameters.
 *
 * <p><b>The token mint is quarkus-oidc-client's</b> ({@code quarkus.oidc-client.qits}), which runs
 * only inside Quarkus. Its row makes the same request with the JDK client, built from the client's
 * own configuration in {@code application.properties} (grant {@code client}, its audience, the
 * secret as HTTP Basic), and reads what {@code TokensHelper} reads.
 *
 * <p><b>And the two reads the quarkus-oidc TENANT makes</b> (qits-708, the qits-1149 pattern), which
 * no class of this source tree makes either: the discovery document read from {@code
 * quarkus.oidc.auth-server-url} once at startup, whose {@code issuer} is what every bearer's {@code
 * iss} is checked against and is therefore bound BY VALUE ({@link ConsumerRow#exact}), and the JWKS
 * at the {@code jwks_uri} it names, fetched when a bearer arrives whose {@code kid} is not cached
 * ({@code jwks.resolve-early=false}). Both rows make the request with the JDK client and read the
 * answer as quarkus-oidc does; {@code ConsumerCallCoverageTest} derives the two calls from the
 * shipped tenant configuration and holds these rows to it.
 */
final class IdpContract {

  static final String PROVIDER = "qits-idp-service";
  static final String APP = "qits-idp";

  /** The token mint's trigger: every bearer this service presents to a peer is minted here. */
  static final String TOKEN_MINT_TRIGGER =
      "quarkus-oidc-client qits (before the peer bearer expires)";

  /** The tenant's discovery read: once, while the application starts. */
  static final String DISCOVERY_TRIGGER = "StartupEvent";

  /** The tenant's key read: deferred to the bearer that needs a key ({@code resolve-early=false}). */
  static final String JWKS_TRIGGER = "quarkus-oidc tenant (a bearer whose kid is not cached)";

  /** The qits-idp state that records the discovery document and the JWKS. */
  static final String A_PUBLISHED_SIGNING_KEY = "a published signing key";

  private static final Map<String, String> AUTH = Map.of("Authorization", "{authorization}");

  private static final String FRONT_DESK_PROJECT = "00000000-0000-4000-8000-0000000000a1";

  private IdpContract() {}

  /** The client pair the state's {@code Basic} header encodes. */
  private static String[] pair(Map<String, String> p) {
    String header = p.get("authorization");
    String decoded =
        new String(
            Base64.getDecoder().decode(header.substring("Basic ".length())), StandardCharsets.UTF_8);
    return decoded.split(":", 2);
  }

  private static IdpTokens tokens(String base, Map<String, String> p) {
    String[] pair = pair(p);
    return Fields.with(
        new IdpTokens(RowClients.clients()),
        "objectMapper", new ObjectMapper(),
        "tokensEnabled", true,
        "authServerUrl", base + "/idp",
        "clientId", pair[0],
        "clientSecret", Optional.of(pair[1]),
        "requestTimeout", Duration.ofSeconds(5));
  }

  private static IdpClients commissioner(String base, Map<String, String> p) {
    String[] pair = pair(p);
    return Fields.with(
        new IdpClients(RowClients.clients()),
        "objectMapper", new ObjectMapper(),
        "tokens", tokens(base, p),
        "tokensEnabled", true,
        "authServerUrl", base + "/idp",
        "clientId", pair[0],
        "clientSecret", Optional.of(pair[1]),
        "requestTimeout", Duration.ofSeconds(5));
  }

  private static ConsumerRow row(
      String operationId,
      String state,
      String method,
      String path,
      String body,
      List<String> consumes,
      int status,
      Trigger trigger,
      ConsumerRow.Call call,
      String needs) {
    return new ConsumerRow(
            PROVIDER, APP, operationId, state, method, path, Map.of(),
            body == null ? null : json(body), consumes, status, trigger, call, needs)
        .withHeaders(AUTH);
  }

  // --- the token mint, as quarkus-oidc-client sends it ----------------------------------------

  /**
   * {@code quarkus.oidc-client.qits.<key>} as the shipped {@code application.properties} sets it:
   * main's file, read off the tree, since the test classpath's copy of that name is the test one.
   */
  private static String oidcClient(String key) {
    String value = shippedProperties().getProperty("quarkus.oidc-client.qits." + key);
    if (value == null) {
      throw new IllegalStateException("application.properties sets no quarkus.oidc-client.qits." + key);
    }
    return value.trim();
  }

  /** The service's shipped {@code application.properties}. */
  static Properties shippedProperties() {
    Properties properties = new Properties();
    try (InputStream in =
        Files.newInputStream(
            GoldenFiles.repositoryRoot()
                .resolve("service/src/main/resources/application.properties"))) {
      properties.load(in);
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
    return properties;
  }

  /** The form quarkus-oidc-client posts for {@code grant.type=client} with an audience option. */
  static String tokenForm() {
    if (!"client".equals(oidcClient("grant.type"))) {
      throw new IllegalStateException("the qits oidc-client no longer mints with grant.type=client");
    }
    return "grant_type=client_credentials&audience=" + oidcClient("grant-options.client.audience");
  }

  private static void mint(String base, Map<String, String> p) throws Exception {
    HttpResponse<String> response =
        RowClients.HTTP
            .send(
                HttpRequest.newBuilder(URI.create(base + "/idp/" + oidcClient("token-path")))
                    .header("Authorization", p.get("authorization"))
                    .header("Content-Type", "application/x-www-form-urlencoded")
                    .POST(HttpRequest.BodyPublishers.ofString(tokenForm()))
                    .build(),
                HttpResponse.BodyHandlers.ofString());
    assertEquals(200, response.statusCode());
    JsonNode token = new ObjectMapper().readTree(response.body());
    assertFalse(token.path("access_token").asText().isBlank());
    assertTrue(token.path("expires_in").isNumber());
  }

  // --- the tenant's reads, as quarkus-oidc makes them -----------------------------------------

  /** A plain GET, as quarkus-oidc's own reads are: 200 and the body. */
  private static String get(String url) throws Exception {
    HttpResponse<String> answer =
        RowClients.HTTP.send(
            HttpRequest.newBuilder(URI.create(url)).header("Accept", "application/json").build(),
            HttpResponse.BodyHandlers.ofString());
    assertEquals(200, answer.statusCode(), answer.body());
    return answer.body();
  }

  private static void discover(String base, Map<String, String> p) throws Exception {
    JsonNode document =
        new ObjectMapper().readTree(get(base + "/idp/.well-known/openid-configuration"));
    String published =
        ConsumerGoldenMasters.classpath()
            .find(APP, A_PUBLISHED_SIGNING_KEY, "getOpenIdConfiguration")
            .orElseThrow()
            .body()
            .path("issuer")
            .asText();
    assertEquals(published, document.path("issuer").asText(), "the issuer every iss is checked against");
    URI.create(document.path("jwks_uri").asText());
    URI.create(document.path("token_endpoint").asText());
  }

  private static void keys(String base, Map<String, String> p) throws Exception {
    JsonWebKeySet keys = new JsonWebKeySet(get(base + "/idp/jwks"));
    JsonWebKey key = keys.findJsonWebKey(p.get("kid"), RsaJsonWebKey.KEY_TYPE, "sig", "RS256");
    assertNotNull(key, () -> "an RSA RS256 signing key named by the state's kid in " + keys.getJsonWebKeys());
    assertNotNull(((RsaJsonWebKey) key).getRsaPublicKey().getModulus());
  }

  /** The qits-idp state that records a {@code qits:system} bearer listing the people (qits-2999). */
  static final String A_PERSON_LISTED_BY_A_SERVICE_CLIENT =
      "a person, listed by a service client calling with its bearer";

  /**
   * The people's names (qits-2952): the readable twin an announcement carries beside a person's
   * principal, through the real {@link IdpUserNames} with the state's bearer as this service's own.
   */
  private static void userNames(String base, Map<String, String> p) {
    JsonNode person =
        ConsumerGoldenMasters.classpath()
            .find(APP, A_PERSON_LISTED_BY_A_SERVICE_CLIENT, "listUserSubjects")
            .orElseThrow()
            .body()
            .get(0);
    SystemBearer bearer = () -> Optional.of(p.get("authorization"));
    IdpUserNames names =
        Fields.with(
            new IdpUserNames(RowClients.clients()),
            "objectMapper", new ObjectMapper(),
            "bearer", bearer,
            "authServerUrl", base + "/idp");
    assertEquals(
        Optional.of(person.path("username").asText()),
        names.of(person.path("subject").asText()));
  }

  /** The gate's triggers: one per credential form, so each row's description is its own. */
  static final String GATE_GRANT = "qits-ingress-core's gate (a Basic client id and secret)";

  static final String GATE_INTROSPECT = "qits-ingress-core's gate (a qits_tok_ value)";

  static final String GATE_INTROSPECT_REFUSED =
      "qits-ingress-core's gate (a deleted qits_tok_ value)";

  static final String GATE_SESSION = "qits-ingress-core's session gate (a session cookie)";

  static final String GATE_SESSION_REFUSED =
      "qits-ingress-core's session gate (an unknown cookie)";

  /** Every gate trigger, for ConsumerCallCoverageTest's stand-ins. */
  static final List<String> GATE_TRIGGERS =
      List.of(GATE_GRANT, GATE_INTROSPECT, GATE_INTROSPECT_REFUSED, GATE_SESSION, GATE_SESSION_REFUSED);

  static final List<ConsumerRow> ROWS =
      List.of(
          row(
              "listUserSubjects",
              A_PERSON_LISTED_BY_A_SERVICE_CLIENT,
              "GET",
              "/idp/api/user-subjects",
              null,
              List.of("$[*].subject", "$[*].username"),
              200,
              Trigger.operation("addWorkComment"),
              IdpContract::userNames,
              "GET /idp/api/user-subjects answering 200 with a root array of subject and username"),
          new ConsumerRow(
                  PROVIDER,
                  APP,
                  "getOpenIdConfiguration",
                  A_PUBLISHED_SIGNING_KEY,
                  "GET",
                  "/idp/.well-known/openid-configuration",
                  Map.of(),
                  null,
                  List.of("$.issuer", "$.jwks_uri", "$.token_endpoint"),
                  200,
                  Trigger.event(DISCOVERY_TRIGGER),
                  IdpContract::discover,
                  "GET /idp/.well-known/openid-configuration answering 200 with issuer, jwks_uri"
                      + " and token_endpoint")
              .withExact("$.issuer"),
          new ConsumerRow(
              PROVIDER,
              APP,
              "getJwks",
              A_PUBLISHED_SIGNING_KEY,
              "GET",
              "/idp/jwks",
              Map.of(),
              null,
              List.of(
                  "$.keys[*].kid",
                  "$.keys[*].kty",
                  "$.keys[*].n",
                  "$.keys[*].e",
                  "$.keys[*].alg",
                  "$.keys[*].use"),
              200,
              Trigger.schedule(JWKS_TRIGGER),
              IdpContract::keys,
              "GET /idp/jwks answering 200 with keys[] of kid, kty, n, e, alg and use"),
          new ConsumerRow(
                  PROVIDER,
                  APP,
                  "issueToken",
                  "a service client calling its peers",
                  "POST",
                  "/idp/token",
                  Map.of(),
                  null,
                  List.of("$.access_token", "$.expires_in"),
                  200,
                  Trigger.schedule(TOKEN_MINT_TRIGGER),
                  IdpContract::mint,
                  "POST /idp/token, client_credentials with audience qits-platform and the client"
                      + " pair as HTTP Basic, answering 200 with access_token and expires_in")
              .withHeaders(AUTH)
              .withFormBody(tokenForm()),
          row(
              "commissionToken",
              "a service client with the system role",
              "POST",
              "/idp/api/tokens",
              "{\"contextKind\":\"agent-container\",\"contextId\":\"" + FRONT_DESK_PROJECT + "\","
                  + "\"claims\":{\"project\":\"" + FRONT_DESK_PROJECT + "\"},\"gitRefs\":[]}",
              List.of("$.tokenId", "$.token", "$.subject"),
              201,
              Trigger.schedule("DeskLeases.start (IdpFrontDeskTokens.mint)"),
              (base, p) -> {
                IdpTokens.Issued issued =
                    tokens(base, p)
                        .commission(
                            "agent-container",
                            FRONT_DESK_PROJECT,
                            Map.of("project", FRONT_DESK_PROJECT),
                            List.of());
                assertFalse(issued.tokenId().isBlank());
              },
              "POST /idp/api/tokens answering 201 with tokenId, token and subject"),
          row(
              "listTokens",
              "a commissioned token",
              "GET",
              "/idp/api/tokens",
              null,
              List.of("$[*].tokenId", "$[*].contextKind", "$[*].contextId", "$[*].createdAt"),
              200,
              Trigger.schedule("FrontDeskTokenReconcile.reconcile"),
              (base, p) -> assertFalse(tokens(base, p).list().orElseThrow().isEmpty()),
              "GET /idp/api/tokens answering 200 with a root array of tokenId, contextKind,"
                  + " contextId and createdAt"),
          row(
              "listTokens",
              "a commissioned token",
              "GET",
              "/idp/api/tokens",
              null,
              List.of("$[*].tokenId", "$[*].contextKind", "$[*].contextId", "$[*].createdAt"),
              200,
              Trigger.schedule("LegacyRunnerClients.giveBack"),
              (base, p) ->
                  assertFalse(commissioner(base, p).liveTokens().orElseThrow().isEmpty()),
              "GET /idp/api/tokens answering 200 with a root array of tokenId, contextKind,"
                  + " contextId and createdAt"),
          row(
              "deleteToken",
              "a commissioned token",
              "DELETE",
              "/idp/api/tokens/{tokenId}",
              null,
              List.of(),
              204,
              Trigger.schedule("FrontDeskTokenReconcile.reconcile"),
              (base, p) -> assertTrue(tokens(base, p).delete(p.get("tokenId"))),
              "DELETE /idp/api/tokens/{tokenId} answering 204"),
          row(
              "deleteToken",
              "a commissioned token",
              "DELETE",
              "/idp/api/tokens/{tokenId}",
              null,
              List.of(),
              204,
              Trigger.schedule("LegacyRunnerClients.giveBack"),
              (base, p) -> assertTrue(commissioner(base, p).deleteToken(p.get("tokenId"))),
              "DELETE /idp/api/tokens/{tokenId} answering 204"),
          row(
              "listClients",
              "a commissioned client",
              "GET",
              "/idp/api/clients",
              null,
              List.of("$[*].clientId", "$[*].contextKind", "$[*].contextId"),
              200,
              Trigger.schedule("LegacyRunnerClients.giveBack"),
              (base, p) -> assertTrue(commissioner(base, p).liveClients("desk-runner").isPresent()),
              "GET /idp/api/clients answering 200 with a root array of clientId, contextKind and"
                  + " contextId"),
          row(
              "listClients",
              "a commissioned client",
              "GET",
              "/idp/api/clients",
              null,
              List.of("$[*].clientId", "$[*].contextKind", "$[*].contextId"),
              200,
              Trigger.schedule("LegacyAgentPlaces.run"),
              (base, p) ->
                  assertTrue(commissioner(base, p).liveClients("agent-container").isPresent()),
              "GET /idp/api/clients answering 200 with a root array of clientId, contextKind and"
                  + " contextId"),
          row(
              "listClients",
              "a commissioned client",
              "GET",
              "/idp/api/clients",
              null,
              List.of("$[*].clientId", "$[*].contextKind", "$[*].contextId"),
              200,
              Trigger.schedule("LegacyRefinementContainers.run"),
              (base, p) ->
                  assertTrue(
                      commissioner(base, p)
                          .liveClients(LegacyRefinementContainers.CLIENT_KIND)
                          .isPresent()),
              "GET /idp/api/clients answering 200 with a root array of clientId, contextKind and"
                  + " contextId"),
          row(
              "decommissionClient",
              "a commissioned client",
              "DELETE",
              "/idp/api/clients/{clientId}",
              null,
              List.of(),
              204,
              Trigger.schedule("LegacyRunnerClients.giveBack"),
              (base, p) -> assertTrue(commissioner(base, p).deleteClient(p.get("clientId"))),
              "DELETE /idp/api/clients/{clientId} answering 204"),
          row(
              "decommissionClient",
              "a commissioned client",
              "DELETE",
              "/idp/api/clients/{clientId}",
              null,
              List.of(),
              204,
              Trigger.schedule("LegacyAgentPlaces.run"),
              (base, p) -> assertTrue(commissioner(base, p).deleteClient(p.get("clientId"))),
              "DELETE /idp/api/clients/{clientId} answering 204"),
          row(
              "decommissionClient",
              "a commissioned client",
              "DELETE",
              "/idp/api/clients/{clientId}",
              null,
              List.of(),
              204,
              Trigger.schedule("LegacyRefinementContainers.run"),
              (base, p) -> assertTrue(commissioner(base, p).deleteClient(p.get("clientId"))),
              "DELETE /idp/api/clients/{clientId} answering 204"),
          row(
              "introspectSession",
              "a signed-in person",
              "POST",
              "/idp/api/sessions/introspect",
              "{\"token\":\"{sessionToken}\"}",
              List.of("$.username", "$.roles[*]"),
              200,
              Trigger.operation("approveReleaseRequest"),
              (base, p) -> {
                String[] pair = pair(p);
                assertTrue(
                    Fields.with(
                            new IdpSessionIntrospection(RowClients.clients()),
                            "objectMapper", new ObjectMapper(),
                            "tokensEnabled", true,
                            "authServerUrl", base + "/idp",
                            "clientId", pair[0],
                            "clientSecret", Optional.of(pair[1]))
                        .introspect(p.get("sessionToken"))
                        .isPresent());
              },
              "POST /idp/api/sessions/introspect answering 200 with username and roles[]"),
          // --- qits-ingress-core's gate (qits-3260), made only with tls: wildcard ------------------
          // Sent as the library's IdpCalls sends them: the Authorization given, Accept JSON, a form
          // grant without an audience, or {"token": …}. The services with a GoldenInteraction pact
          // make the same rows with IdpCalls itself (IngressIdpPactTest).
          gateRow(
              GATE_GRANT,
              "issueToken",
              "a service client with the system role",
              "/idp/token",
              null,
              List.of("$.access_token"),
              200,
              (base, p) -> {
                HttpResponse<String> answer =
                    gatePost(base + "/idp/token", p, "application/x-www-form-urlencoded",
                        "grant_type=client_credentials");
                assertEquals(200, answer.statusCode(), answer.body());
                assertFalse(
                    new ObjectMapper().readTree(answer.body()).path("access_token").asText().isBlank());
              },
              "POST /idp/token, a caller's Basic pair relayed, answering 200 with access_token")
              .withFormBody("grant_type=client_credentials"),
          gateRow(
              GATE_INTROSPECT,
              "introspectToken",
              "a commissioned token",
              "/idp/api/tokens/introspect",
              "{\"token\":\"{token}\"}",
              List.of("$.accessToken", "$.expiresIn"),
              200,
              (base, p) -> {
                HttpResponse<String> answer =
                    gatePost(base + "/idp/api/tokens/introspect", p, "application/json",
                        "{\"token\":\"" + p.get("token") + "\"}");
                assertEquals(200, answer.statusCode(), answer.body());
                JsonNode body = new ObjectMapper().readTree(answer.body());
                assertFalse(body.path("accessToken").asText().isBlank());
                assertTrue(body.path("expiresIn").isNumber());
              },
              "POST /idp/api/tokens/introspect answering 200 with accessToken and expiresIn"),
          gateRow(
              GATE_INTROSPECT_REFUSED,
              "introspectToken",
              "a commissioned token that was deleted",
              "/idp/api/tokens/introspect",
              "{\"token\":\"{token}\"}",
              List.of(),
              404,
              (base, p) ->
                  assertEquals(
                      404,
                      gatePost(base + "/idp/api/tokens/introspect", p, "application/json",
                              "{\"token\":\"" + p.get("token") + "\"}")
                          .statusCode()),
              "POST /idp/api/tokens/introspect answering 404"),
          gateRow(
              GATE_SESSION,
              "introspectSession",
              "a signed-in person",
              "/idp/api/sessions/introspect",
              "{\"token\":\"{sessionToken}\"}",
              List.of("$.userId", "$.expiresAt"),
              200,
              (base, p) -> {
                HttpResponse<String> answer =
                    gatePost(base + "/idp/api/sessions/introspect", p, "application/json",
                        "{\"token\":\"" + p.get("sessionToken") + "\"}");
                assertEquals(200, answer.statusCode(), answer.body());
                JsonNode body = new ObjectMapper().readTree(answer.body());
                assertFalse(body.path("userId").asText().isBlank());
                assertFalse(body.path("expiresAt").asText().isBlank());
              },
              "POST /idp/api/sessions/introspect answering 200 with userId and expiresAt"),
          gateRow(
              GATE_SESSION_REFUSED,
              "introspectSession",
              "no session with the given token",
              "/idp/api/sessions/introspect",
              "{\"token\":\"{sessionToken}\"}",
              List.of(),
              404,
              (base, p) ->
                  assertEquals(
                      404,
                      gatePost(base + "/idp/api/sessions/introspect", p, "application/json",
                              "{\"token\":\"" + p.get("sessionToken") + "\"}")
                          .statusCode()),
              "POST /idp/api/sessions/introspect answering 404"));

  // --- qits-ingress-core's gate (qits-3260) --------------------------------------------------

  private static ConsumerRow gateRow(
      String trigger,
      String operationId,
      String state,
      String path,
      String body,
      List<String> consumes,
      int status,
      ConsumerRow.Call call,
      String needs) {
    return new ConsumerRow(
            PROVIDER, APP, operationId, state, "POST", path, Map.of(),
            body == null ? null : json(body), consumes, status,
            new Trigger("call", Trigger.CONSUMER, "call", trigger), call, needs)
        .withHeaders(AUTH);
  }

  private static HttpResponse<String> gatePost(
      String url, Map<String, String> p, String type, String body) throws Exception {
    return RowClients.HTTP.send(
        HttpRequest.newBuilder(URI.create(url))
            .header("Authorization", p.get("authorization"))
            .header("Content-Type", type)
            .header("Accept", "application/json")
            .POST(HttpRequest.BodyPublishers.ofString(body))
            .build(),
        HttpResponse.BodyHandlers.ofString());
  }
}
