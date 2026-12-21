package io.github.xsend.core;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import io.github.xsend.core.web.WebEntrySnapshot;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509TrustManager;
import java.net.CookieManager;
import java.net.CookiePolicy;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.security.cert.X509Certificate;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class WebEntryTest {
    @TempDir Path tempDir;

    @Test
    void webEntrySupportsAuthenticationUploadResumeAndRangeDownload() throws Exception {
        XsendConfig config = new XsendConfig(tempDir.resolve("data"), tempDir.resolve("receive"), "Web Host");
        config.discoveryEnabled = false;
        config.transferPort = 0;
        config.webEntryPort = 0;
        XsendNode node = new XsendNode(config);
        node.start(new XsendListener() {});
        try {
            node.setWebEntryEnabled(true);
            WebEntrySnapshot snapshot = node.getWebSnapshot();
            assertTrue(snapshot.isEnabled());
            assertNotNull(snapshot.getEntryToken());
            assertTrue(snapshot.getPendingRequests().isEmpty());
            assertFalse(snapshot.getEntryUrls().isEmpty());

            HttpClient client = newClient();
            String base = "https://127.0.0.1:" + snapshot.getPort();

            // Static page and QR matrix are available without authentication.
            HttpResponse<String> page = client.send(HttpRequest.newBuilder(URI.create(base + "/")).GET().build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(200, page.statusCode());
            assertTrue(page.body().contains("Xsend Web"));
            boolean[][] qr = QrCode.matrix(snapshot.getEntryUrls().get(0));
            assertTrue(qr.length >= 21);
            assertTrue(qr[0].length >= 21);

            // State is protected and writes need the CSRF header.
            assertEquals(401, client.send(HttpRequest.newBuilder(URI.create(base + "/api/state")).GET().build(),
                    HttpResponse.BodyHandlers.ofString()).statusCode());
            HttpResponse<String> csrf = client.send(HttpRequest.newBuilder(URI.create(base + "/api/session/request"))
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString("{\"token\":\"bad\",\"clientNonce\":\"abcdefghijklmnop1234\"}"))
                    .build(), HttpResponse.BodyHandlers.ofString());
            assertEquals(403, csrf.statusCode());

            JsonObject ticket = requestSession(client, base, snapshot.getEntryToken());
            String requestId = ticket.get("requestId").getAsString();
            String secret = ticket.get("secret").getAsString();
            String code = ticket.get("code").getAsString();
            assertEquals(6, code.length());

            // Entry token is single-use, and the host sees the pending request.
            HttpResponse<String> reuse = postJson(client, base + "/api/session/request",
                    "{\"token\":\"" + snapshot.getEntryToken() + "\",\"clientNonce\":\"abcdefghijklmnop1234\"}", true);
            assertEquals(403, reuse.statusCode());
            WebEntrySnapshot pending = node.getWebSnapshot();
            assertEquals(1, pending.getPendingRequests().size());
            assertEquals(code, pending.getPendingRequests().get(0).getSecurityCode());
            assertTrue(node.resolveWebSession(requestId, true));

            HttpResponse<String> poll = postJson(client, base + "/api/session/poll",
                    "{\"requestId\":\"" + requestId + "\",\"secret\":\"" + secret + "\"}", true);
            assertEquals(200, poll.statusCode());
            assertEquals("approved", json(poll.body()).get("status").getAsString());
            assertTrue(poll.headers().firstValue("set-cookie").orElse("").contains("HttpOnly"));
            assertTrue(poll.headers().firstValue("set-cookie").orElse("").contains("Secure"));

            HttpResponse<String> stateResponse = get(client, base + "/api/state");
            assertEquals(200, stateResponse.statusCode(), stateResponse.body());
            JsonObject state = json(stateResponse.body());
            String sessionId = state.getAsJsonObject("session").get("id").getAsString();
            assertEquals("Web Host", state.getAsJsonObject("host").get("name").getAsString());

            // Upload a Unicode-named file and a zero-byte file.
            String taskId = "web-task-1";
            byte[] content = "hello web upload".getBytes(StandardCharsets.UTF_8);
            String beginBody = "{\"taskId\":\"" + taskId + "\",\"files\":[" +
                    "{\"id\":\"f1\",\"path\":\"相册/note.txt\",\"size\":" + content.length + "}," +
                    "{\"id\":\"f2\",\"path\":\"empty.txt\",\"size\":0}]}";
            HttpResponse<String> begin = postJson(client, base + "/api/upload/begin", beginBody, true);
            assertEquals(200, begin.statusCode());
            assertEquals(2, json(begin.body()).getAsJsonArray("files").size());
            assertEquals(403, putBytes(client, base + "/api/upload/file/" + taskId + "/f1?offset=0", content, false).statusCode());

            HttpResponse<String> uploaded = putBytes(client, base + "/api/upload/file/" + taskId + "/f1?offset=0", content, true);
            assertEquals(200, uploaded.statusCode());
            assertTrue(json(uploaded.body()).get("ok").getAsBoolean());
            Path saved = config.receiveDir.resolve("Web").resolve(taskId).resolve("相册").resolve("note.txt");
            assertArrayEquals(content, Files.readAllBytes(saved));
            assertEquals(CryptoUtil.sha256Hex(content), json(uploaded.body()).get("sha256").getAsString());
            assertEquals(200, putBytes(client, base + "/api/upload/file/" + taskId + "/f2?offset=0", new byte[0], true).statusCode());
            assertTrue(Files.isRegularFile(config.receiveDir.resolve("Web").resolve(taskId).resolve("empty.txt")));

            // Reject path traversal before writing anything.
            HttpResponse<String> traversal = postJson(client, base + "/api/upload/begin",
                    "{\"taskId\":\"bad-task\",\"files\":[{\"id\":\"f1\",\"path\":\"../evil.txt\",\"size\":1}]}", true);
            assertEquals(400, traversal.statusCode());
            assertFalse(Files.exists(config.receiveDir.getParent().resolve("evil.txt")));

            // Resume an interrupted upload from a pre-existing .part file.
            byte[] large = new byte[1_100_000];
            new java.util.Random(7L).nextBytes(large);
            String resumeTask = "web-resume";
            // The API requires a complete body per PUT; simulate a previous interrupted body by
            // placing the partial bytes where the browser's next begin call will discover them.
            Path part = config.receiveDir.resolve(".xsend/web").resolve(sessionId).resolve(resumeTask).resolve("r1.part");
            Files.createDirectories(part.getParent());
            Files.write(part, Arrays.copyOf(large, 300_000));
            JsonObject resumedBegin = json(postJson(client, base + "/api/upload/begin",
                    "{\"taskId\":\"" + resumeTask + "\",\"files\":[{\"id\":\"r1\",\"path\":\"video.bin\",\"size\":" + large.length + "}]}", true).body());
            long offset = resumedBegin.getAsJsonArray("files").get(0).getAsJsonObject().get("offset").getAsLong();
            assertEquals(300_000L, offset);
            byte[] remainder = Arrays.copyOfRange(large, (int) offset, large.length);
            HttpResponse<String> resumed = putBytes(client, base + "/api/upload/file/" + resumeTask + "/r1?offset=" + offset, remainder, true);
            assertEquals(200, resumed.statusCode());
            assertArrayEquals(large, Files.readAllBytes(config.receiveDir.resolve("Web").resolve(resumeTask).resolve("video.bin")));

            // Host-shared downloads support full and byte-range responses.
            Path sharedPath = tempDir.resolve("host-video.bin");
            byte[] sharedBytes = new byte[4096];
            new java.util.Random(11L).nextBytes(sharedBytes);
            Files.write(sharedPath, sharedBytes);
            node.setWebShares(LocalFiles.fromPaths(List.of(sharedPath)));
            WebEntrySnapshot sharedSnapshot = node.getWebSnapshot();
            assertEquals(1, sharedSnapshot.getShares().size());
            String shareId = sharedSnapshot.getShares().get(0).getId();
            HttpResponse<byte[]> partial = client.send(HttpRequest.newBuilder(URI.create(base + "/api/download/" + shareId))
                    .header("Range", "bytes=100-199").GET().build(), HttpResponse.BodyHandlers.ofByteArray());
            assertEquals(206, partial.statusCode());
            assertEquals("bytes 100-199/4096", partial.headers().firstValue("content-range").orElse(""));
            assertArrayEquals(Arrays.copyOfRange(sharedBytes, 100, 200), partial.body());
            HttpResponse<byte[]> full = client.send(HttpRequest.newBuilder(URI.create(base + "/api/download/" + shareId)).GET().build(),
                    HttpResponse.BodyHandlers.ofByteArray());
            assertEquals(200, full.statusCode());
            assertArrayEquals(sharedBytes, full.body());

            // Revoking the session blocks further state requests.
            assertTrue(node.revokeWebSession(sessionId));
            assertEquals(401, client.send(HttpRequest.newBuilder(URI.create(base + "/api/state")).GET().build(),
                    HttpResponse.BodyHandlers.ofString()).statusCode());
        } finally {
            node.stop();
        }
    }

    private static HttpClient newClient() throws Exception {
        System.setProperty("jdk.internal.httpclient.disableHostnameVerification", "true");
        SSLContext ssl = SSLContext.getInstance("TLS");
        ssl.init(null, new TrustManager[]{new X509TrustManager() {
            @Override public void checkClientTrusted(X509Certificate[] chain, String authType) {}
            @Override public void checkServerTrusted(X509Certificate[] chain, String authType) {}
            @Override public X509Certificate[] getAcceptedIssuers() { return new X509Certificate[0]; }
        }}, new SecureRandom());
        return HttpClient.newBuilder()
                .sslContext(ssl)
                .cookieHandler(new CookieManager(null, CookiePolicy.ACCEPT_ALL))
                .version(HttpClient.Version.HTTP_1_1)
                .build();
    }

    private static JsonObject requestSession(HttpClient client, String base, String token) throws Exception {
        String nonce = CryptoUtil.randomNonce();
        HttpResponse<String> response = postJson(client, base + "/api/session/request",
                "{\"token\":\"" + token + "\",\"clientNonce\":\"" + nonce + "\"}", true);
        assertEquals(200, response.statusCode(), response.body());
        return json(response.body());
    }

    private static HttpResponse<String> get(HttpClient client, String url) throws Exception {
        return client.send(HttpRequest.newBuilder(URI.create(url)).GET().build(), HttpResponse.BodyHandlers.ofString());
    }

    private static HttpResponse<String> postJson(HttpClient client, String url, String body, boolean csrf) throws Exception {
        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(url))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8));
        if (csrf) builder.header("X-Xsend-Web", "1");
        return client.send(builder.build(), HttpResponse.BodyHandlers.ofString());
    }

    private static HttpResponse<String> putBytes(HttpClient client, String url, byte[] bytes, boolean csrf) throws Exception {
        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(url))
                .header("Content-Type", "application/octet-stream")
                .PUT(HttpRequest.BodyPublishers.ofByteArray(bytes));
        if (csrf) builder.header("X-Xsend-Web", "1");
        return client.send(builder.build(), HttpResponse.BodyHandlers.ofString());
    }

    private static JsonObject json(String body) {
        return JsonParser.parseString(body).getAsJsonObject();
    }
}
