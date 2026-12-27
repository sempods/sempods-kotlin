package org.sempods.probe.controlplane;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import okhttp3.OkHttpClient;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import org.sempods.client.SempodsOkHttp;
import org.sempods.client.SempodsPodBase;
import org.sempods.client.SempodsRequestAuth;
import org.sempods.client.SempodsResponse;
import org.sempods.client.SempodsSession;
import org.sempods.client.SempodsStatusException;
import org.sempods.controlplane.CreatePodResult;
import org.sempods.controlplane.OwnedPod;
import org.sempods.controlplane.ProvisionServiceClientResult;
import org.sempods.controlplane.SempodsControlPlaneClient;

/**
 * A Java consumer of the host-level admin surface, compiled across the project boundary and run on
 * the JVM the core targets. It names no Kotlin type and resolves no RDF library and no Jackson 2 —
 * the build checks the last two.
 *
 * <p>The server is {@code com.sun.net.httpserver} from the JDK, so the classpath under test is what
 * a consumer resolves, plus JUnit.
 */
class ControlPlaneFromJavaTest {

  private static final String ADMIN_SECRET = "sc_admin";

  private static HttpServer server;
  private static OkHttpClient client;
  private static SempodsControlPlaneClient admin;

  private static final List<String> paths = new ArrayList<>();
  private static final List<String> credentials = new ArrayList<>();
  private static final List<String> bodies = new ArrayList<>();
  private static volatile int status = 201;
  private static volatile String body = "";

  @BeforeAll
  static void start() throws IOException {
    server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    server.createContext("/_system/admin/pods", exchange -> {
      paths.add(exchange.getRequestMethod() + " " + exchange.getRequestURI());
      credentials.add(String.valueOf(exchange.getRequestHeaders().getFirst("Authorization")));
      bodies.add(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
      answer(exchange);
    });
    server.start();
    client = SempodsOkHttp.install(new OkHttpClient.Builder()).build();
    // A server root, not a pod under it: host authority spans the host.
    admin = new SempodsControlPlaneClient(
        new SempodsSession(
            SempodsPodBase.of("http://127.0.0.1:" + server.getAddress().getPort()),
            SempodsRequestAuth.bearer(ADMIN_SECRET)),
        client);
  }

  private static void answer(HttpExchange exchange) throws IOException {
    byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
    boolean bodyless = status == 204 || bytes.length == 0;
    exchange.sendResponseHeaders(status, bodyless ? -1 : bytes.length);
    if (!bodyless) {
      try (OutputStream out = exchange.getResponseBody()) {
        out.write(bytes);
      }
    }
    exchange.close();
  }

  @AfterAll
  static void stop() {
    server.stop(0);
    client.dispatcher().executorService().shutdown();
    client.connectionPool().evictAll();
  }

  @BeforeEach
  void forget() {
    paths.clear();
    credentials.clear();
    bodies.clear();
    status = 201;
    body = "";
  }

  @Test
  void createsAPodAndReadsTheOutcomeOffTheAnswer() throws IOException {
    SempodsResponse<CreatePodResult> created = admin.createPod("alice", "alice@example.com");

    assertEquals(201, created.getStatus());
    assertEquals(CreatePodResult.created, created.getBody());
    assertEquals("PUT /_system/admin/pods/alice", paths.get(0));
    assertEquals("Bearer " + ADMIN_SECRET, credentials.get(0));
  }

  @Test
  void reportsAPodThatWasAlreadyThere() throws IOException {
    status = 200;

    assertEquals(CreatePodResult.alreadyExists, admin.createPod("alice", "alice@example.com").getBody());
  }

  @Test
  void createsAPodForASignedInWebIdAndReadsItsOwner() throws IOException {
    URI ownerWebId = URI.create("https://id.example/e/" + "0".repeat(64));

    // doc-example:start create-for-webid
    SempodsResponse<CreatePodResult> created = admin.createPod("alice", ownerWebId);
    // doc-example:end create-for-webid

    assertEquals(CreatePodResult.created, created.getBody());
    assertEquals("PUT /_system/admin/pods/alice", paths.get(0));

    status = 200;
    body = "{\"pod\":\"alice\",\"exists\":true,\"owner\":\"" + ownerWebId + "\"}";

    // doc-example:start read-owner
    OwnedPod pod = admin.pod("alice").getBody();
    boolean ours = pod != null && pod.getOwner().equals(ownerWebId.toString());
    // doc-example:end read-owner

    assertTrue(ours);
    assertEquals("alice", pod.getPod());
    assertEquals("GET /_system/admin/pods/alice", paths.get(1));
  }

  @Test
  void createsAPodWithAServiceThatManagesItForTheOwner() throws IOException {
    URI ownerWebId = URI.create("https://id.example/e/" + "0".repeat(64));

    // doc-example:start create-with-management
    SempodsResponse<CreatePodResult> created =
        admin.createPod("alice", ownerWebId, "did:web:console.example", "Owner Console");
    // doc-example:end create-with-management

    assertEquals(CreatePodResult.created, created.getBody());
    assertEquals("PUT /_system/admin/pods/alice", paths.get(0));
    assertTrue(bodies.get(0).contains("\"managementClient\":\"did:web:console.example\""), bodies.get(0));
    assertTrue(bodies.get(0).contains("\"managementClientName\":\"Owner Console\""), bodies.get(0));
  }

  @Test
  void namesAPodWhenItCreatesIt() throws IOException {
    URI ownerWebId = URI.create("https://id.example/e/" + "0".repeat(64));

    // doc-example:start create-with-name
    SempodsResponse<CreatePodResult> created =
        admin.createPod("alice", ownerWebId, "did:web:console.example", "Owner Console", "Notes", null);
    // doc-example:end create-with-name

    assertEquals(CreatePodResult.created, created.getBody());
    assertTrue(bodies.get(0).contains("\"displayName\":\"Notes\""), bodies.get(0));
    assertFalse(bodies.get(0).contains("description"), bodies.get(0));
  }

  @Test
  void namesAndDescribesAPodForItsOwner() throws IOException {
    status = 200;
    body = "{\"pod\":\"alice\",\"exists\":true,\"displayName\":\"Notes\",\"owner\":\"https://id.example/e/1\"}";
    String checkedOwner = "https://id.example/e/1";

    // doc-example:start update-for-owner
    SempodsResponse<OwnedPod> updated = admin.updatePod("alice", checkedOwner, "Notes", "");
    OwnedPod pod = updated.getBody();
    // doc-example:end update-for-owner

    assertEquals(new OwnedPod("alice", "Notes", "https://id.example/e/1", null), pod);
    assertEquals("PATCH /_system/admin/pods/alice?owner=https%3A%2F%2Fid.example%2Fe%2F1", paths.get(0));
    assertEquals("{\"displayName\":\"Notes\",\"description\":null}", bodies.get(0));
  }

  @Test
  void readsExistenceOffTheStatus() throws IOException {
    status = 404;

    SempodsResponse<byte[]> unknown = admin.podExists("nobody");

    assertEquals(404, unknown.getStatus());
    assertNull(unknown.getBody(), "a listed status outside 2xx answers with no body");
    assertEquals("GET /_system/admin/pods/nobody", paths.get(0));
  }

  @Test
  void deletesAPod() throws IOException {
    status = 204;

    assertEquals(204, admin.deletePod("alice").getStatus());
    assertEquals("DELETE /_system/admin/pods/alice", paths.get(0));
  }

  @Test
  void deletesAPodOnlyWhileItHasTheOwnerItExpects() throws IOException {
    status = 412;
    String checkedOwner = "https://id.example/e/1";

    // doc-example:start delete-for-owner
    SempodsResponse<byte[]> deleted = admin.deletePod("alice", checkedOwner);
    boolean gone = deleted.getStatus() == 204;
    // doc-example:end delete-for-owner

    assertFalse(gone);
    assertEquals(412, deleted.getStatus());
    assertEquals("DELETE /_system/admin/pods/alice?owner=https%3A%2F%2Fid.example%2Fe%2F1", paths.get(0));
  }

  @Test
  void listsThePodsOfAnOwnersIdentities() throws IOException {
    status = 200;
    body = "{\"pods\":[{\"pod\":\"alice\",\"displayName\":\"Alice\",\"owner\":\"https://id.example/e/1\"}]}";

    // doc-example:start pods-owned-by
    List<OwnedPod> pods =
        admin.podsOwnedBy(List.of("https://id.example/e/1", "https://id.example/oidc/2")).getBody();
    // doc-example:end pods-owned-by

    assertEquals(List.of(new OwnedPod("alice", "Alice", "https://id.example/e/1")), pods);
    assertEquals(
        "GET /_system/admin/pods?owner=https%3A%2F%2Fid.example%2Fe%2F1&owner=https%3A%2F%2Fid.example%2Foidc%2F2",
        paths.get(0));
  }

  @Test
  void readsAMintedRegistration() throws IOException {
    status = 200;
    body = "{\"result\":\"provisioned\",\"clientId\":\"notes-app\",\"registrationId\":\"r1\",\"secretId\":\"s1\","
        + "\"scopes\":[\"https://pods.example/alice/_system/contexts/apps/notes#manage**\"],"
        + "\"contextRoot\":\"https://pods.example/alice/_system/contexts/apps/notes\","
        + "\"secret\":\"sc_secret\"}";

    // doc-example:start provision-service
    ProvisionServiceClientResult minted =
        admin.provisionServiceClient("alice", "notes-app", null, null).getBody();
    // doc-example:end provision-service

    assertEquals("r1", minted.getRegistrationId());
    assertEquals("s1", minted.getSecretId());
    assertEquals("notes-app", minted.getClientId());
    assertEquals("sc_secret", minted.getSecret());
    assertEquals(
        "https://pods.example/alice/_system/contexts/apps/notes",
        minted.getContextRoot().toString());
    assertEquals(
        Set.of("https://pods.example/alice/_system/contexts/apps/notes#manage**"),
        minted.getScopes());
    assertTrue(paths.get(0).endsWith("/_system/admin/pods/alice/service-clients/notes-app"), paths.get(0));
  }

  @Test
  void readsARefusalAsTheCoreDoes() {
    status = 403;
    body = "not an admin";

    SempodsStatusException refused =
        assertThrows(SempodsStatusException.class, () -> admin.deletePod("alice"));

    assertEquals(403, refused.getStatus());
    assertEquals("not an admin", refused.getBodyExcerpt());
  }
}
