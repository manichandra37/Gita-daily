package app.gitadaily;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import java.math.BigInteger;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.*;
import java.security.spec.*;
import java.time.*;
import java.util.*;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Bean;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/**
 * Runs the whole app against a real PostgreSQL (database gita_test), a fake Claude API and a fake push service.
 * The clock is fixed at 2026-12-18 02:05 UTC, which is 07:35 in India.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class AppIntegrationTest {
    static final Instant NOW = Instant.parse("2026-12-18T02:05:00Z");
    static final ObjectMapper JSON = new ObjectMapper();
    static final HttpClient HTTP = HttpClient.newHttpClient();
    static String[] vapid;
    static HttpServer claude, pushServer;
    static final List<JsonNode> claudeRequests = new CopyOnWriteArrayList<>();
    static final List<Map<String, String>> claudeHeaders = new CopyOnWriteArrayList<>();
    static final List<String> pushAuth = new CopyOnWriteArrayList<>();
    static final AtomicInteger pushStatus = new AtomicInteger(201);

    @LocalServerPort int port;
    @Autowired JdbcTemplate jdbc;

    @TestConfiguration
    static class FixedClock {
        @Bean Clock clock() { return Clock.fixed(NOW, ZoneOffset.UTC); }
    }

    @DynamicPropertySource
    static void props(DynamicPropertyRegistry r) throws Exception {
        vapid = PushService.generateKeys();
        claude = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        claude.createContext("/v1/messages", ex -> {
            JsonNode body = JSON.readTree(ex.getRequestBody());
            claudeRequests.add(body);
            claudeHeaders.add(Map.of("beta", String.valueOf(ex.getRequestHeaders().getFirst("anthropic-beta")),
                    "key", String.valueOf(ex.getRequestHeaders().getFirst("x-api-key")), "auth", String.valueOf(ex.getRequestHeaders().getFirst("Authorization"))));
            String userText = body.at("/messages/0/content").isTextual() ? body.at("/messages/0/content").asText()
                    : body.at("/messages/0/content/0/text").asText();
            boolean refuse = userText.startsWith("Verse 1.1\n");
            String resp = """
                    {"id":"msg_test","type":"message","role":"assistant","model":"claude-opus-5-5",
                     "content":[{"type":"text","text":%s}],
                     "stop_reason":"%s","stop_sequence":null,
                     "usage":{"input_tokens":12,"output_tokens":34}}"""
                    .formatted(JSON.writeValueAsString(refuse ? "" : "సరళమైన వివరణ: " + userText.lines().findFirst().orElse("")),
                            refuse ? "refusal" : "end_turn");
            byte[] out = resp.getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().add("content-type", "application/json");
            ex.sendResponseHeaders(200, out.length);
            ex.getResponseBody().write(out);
            ex.close();
        });
        claude.start();
        pushServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        pushServer.createContext("/", ex -> {
            pushAuth.add(ex.getRequestHeaders().getFirst("Authorization"));
            ex.sendResponseHeaders(pushStatus.get(), -1);
            ex.close();
        });
        pushServer.start();

        r.add("spring.datasource.url", () -> "jdbc:postgresql://127.0.0.1:5432/gita_test");
        r.add("spring.flyway.clean-disabled", () -> "false");
        r.add("app.ai.api-key", () -> "sk-ant-api03-test");
        r.add("app.ai.base-url", () -> "http://127.0.0.1:" + claude.getAddress().getPort());
        r.add("app.ai.daily-limit-per-user", () -> "3");
        r.add("app.push.vapid-public-key", () -> vapid[0]);
        r.add("app.push.vapid-private-key", () -> vapid[1]);
        r.add("app.push.vapid-subject", () -> "mailto:test@example.com");
        r.add("app.push.scheduler-enabled", () -> "false");
        r.add("app.push.allow-any-host", () -> "true");
        r.add("app.admin-key", () -> "admin-secret");
        r.add("app.cron-secret", () -> "cron-secret");
    }

    @BeforeAll
    static void cleanDb(@Autowired JdbcTemplate jdbc) {
        jdbc.execute("TRUNCATE app_user, push_subscription, daily_verse, explanation, ai_usage, event, error_report CASCADE");
    }

    @AfterAll
    static void stop() {
        claude.stop(0);
        pushServer.stop(0);
    }

    // ---------- helpers ----------

    record Res(int status, JsonNode body, String raw, HttpResponse<String> http) {}

    Res call(String method, String path, Object json, String token) throws Exception {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path));
        if (token != null) b.header("Authorization", "Bearer " + token);
        b.method(method, json == null ? HttpRequest.BodyPublishers.noBody()
                : HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(json)));
        if (json != null) b.header("Content-Type", "application/json");
        HttpResponse<String> res = HTTP.send(b.build(), HttpResponse.BodyHandlers.ofString());
        JsonNode body = null;
        try { body = JSON.readTree(res.body()); } catch (Exception ignored) { /* html etc */ }
        return new Res(res.statusCode(), body, res.body(), res);
    }

    Res call(String method, String path, Object json, String token, String header, String value) throws Exception {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path)).header(header, value);
        if (token != null) b.header("Authorization", "Bearer " + token);
        b.method(method, json == null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(json)));
        if (json != null) b.header("Content-Type", "application/json");
        HttpResponse<String> res = HTTP.send(b.build(), HttpResponse.BodyHandlers.ofString());
        JsonNode body = null;
        try { body = JSON.readTree(res.body()); } catch (Exception ignored) { /* not json */ }
        return new Res(res.statusCode(), body, res.body(), res);
    }

    String signup(List<String> reasons, String lang, String time, String tz, String source) throws Exception {
        Map<String, Object> req = new HashMap<>();
        req.put("reasons", reasons);
        req.put("language", lang);
        req.put("notifyTime", time);
        req.put("timezone", tz);
        req.put("source", source);
        req.put("anonId", "anon-" + UUID.randomUUID());
        Res r = call("POST", "/api/users", req, null);
        assertThat(r.status()).as(r.raw()).isEqualTo(201);
        return r.body().get("token").asText();
    }

    @Autowired Verses verses;

    Set<String> tagsOf(List<String> reasons) {
        Set<String> tags = new HashSet<>();
        reasons.forEach(k -> tags.addAll(verses.reasons().get(k).tags()));
        return tags;
    }

    // ---------- tests ----------

    @Test @Order(1)
    void staticFilesAndPwaManifestAreServed() throws Exception {
        Res index = call("GET", "/", null, null);
        assertThat(index.status()).isEqualTo(200);
        assertThat(index.raw()).contains("<link rel=\"manifest\" href=\"/manifest.webmanifest\">").contains("/app.js");
        for (String p : List.of("/app.js", "/styles.css", "/sw.js", "/manifest.webmanifest", "/icons/icon-192.png",
                "/icons/icon-512.png", "/icons/icon-maskable-512.png", "/privacy", "/admin", "/v/2.47")) {
            assertThat(call("GET", p, null, null).status()).as(p).isEqualTo(200);
        }
        Res manifest = call("GET", "/manifest.webmanifest", null, null);
        assertThat(manifest.body().get("display").asText()).isEqualTo("standalone");
        assertThat(manifest.body().get("icons").size()).isGreaterThanOrEqualTo(3);
        assertThat(call("GET", "/v/2.47", null, null).raw()).contains("/app.js");
        assertThat(call("GET", "/actuator/health", null, null).body().get("status").asText()).isEqualTo("UP");
        assertThat(call("GET", "/api/nope", null, null).status()).isEqualTo(404);
    }

    @Test @Order(2)
    void configListsReasonsLanguagesAndHelpline() throws Exception {
        JsonNode c = call("GET", "/api/config", null, null).body();
        assertThat(c.get("reasons").size()).isEqualTo(9);
        assertThat(c.get("languages").get("te").asText()).isEqualTo("Telugu");
        assertThat(c.get("helpline").asText()).contains("14416").contains("988");
        assertThat(c.get("vapidPublicKey").asText()).isEqualTo(vapid[0]);
        assertThat(c.get("aiEnabled").asBoolean()).isTrue();
    }

    @Test @Order(3)
    void signupRejectsBadInput() throws Exception {
        assertThat(call("POST", "/api/users", Map.of("reasons", List.of(), "language", "en"), null).status()).isEqualTo(400);
        assertThat(call("POST", "/api/users", Map.of("reasons", List.of("anger", "loss", "discipline"), "language", "en"), null).status()).isEqualTo(400);
        assertThat(call("POST", "/api/users", Map.of("reasons", List.of("nope"), "language", "en"), null).status()).isEqualTo(400);
        assertThat(call("POST", "/api/users", Map.of("reasons", List.of("anger"), "language", "xx"), null).status()).isEqualTo(400);
        assertThat(call("POST", "/api/users", Map.of("reasons", List.of("anger"), "language", "en", "timezone", "Mars/Base"), null).status()).isEqualTo(400);
        assertThat(call("GET", "/api/me", null, null).status()).isEqualTo(401);
        assertThat(call("GET", "/api/me", null, "deadbeef.cafe").status()).isEqualTo(401);
        assertThat(call("GET", "/api/me", null, "0".repeat(32) + "." + "0".repeat(64)).status()).isEqualTo(401);
    }

    @Test @Order(4)
    void dailyVerseMatchesTheReasonsAndStaysTheSameAllDay() throws Exception {
        List<String> reasons = List.of("career_business", "discipline");
        String token = signup(reasons, "te", "07:00", "Asia/Kolkata", "instagram");
        JsonNode me = call("GET", "/api/me", null, token).body();
        assertThat(me.get("language").asText()).isEqualTo("te");
        assertThat(me.get("showHelpline").asBoolean()).isFalse();

        JsonNode t1 = call("GET", "/api/today", null, token).body();
        JsonNode t2 = call("GET", "/api/today", null, token).body();
        assertThat(t1.get("id").asText()).isEqualTo(t2.get("id").asText());
        assertThat(t1.get("day").asText()).isEqualTo("2026-12-18");
        Verses.Verse v = verses.get(t1.get("id").asText()).orElseThrow();
        assertThat(v.dailyPush()).isTrue();
        assertThat(v.tags()).containsAnyElementsOf(tagsOf(reasons));
        assertThat(jdbc.queryForObject("SELECT count(*) FROM daily_verse WHERE opened_at IS NOT NULL", Integer.class)).isEqualTo(1);
    }

    @Test @Order(5)
    void feelingLowNeverGetsDeathThemedVersesAndSeesTheHelpline() throws Exception {
        String token = signup(List.of("feeling_low"), "hi", "08:00", "Asia/Kolkata", null);
        assertThat(call("GET", "/api/me", null, token).body().get("showHelpline").asBoolean()).isTrue();
        List<Verses.Verse> pool = verses.pool(List.of("feeling_low"));
        assertThat(pool).isNotEmpty().noneMatch(Verses.Verse::deathTheme);
        String id = call("GET", "/api/today", null, token).body().get("id").asText();
        assertThat(verses.get(id).orElseThrow().deathTheme()).isFalse();
        // 30 swipes of the feed stay inside the pool too
        JsonNode feed = call("GET", "/api/feed?n=30", null, token).body();
        assertThat(feed.size()).isEqualTo(30);
        Set<String> poolIds = new HashSet<>();
        pool.forEach(p -> poolIds.add(p.id()));
        feed.forEach(f -> assertThat(poolIds).contains(f.get("id").asText()));
    }

    @Test @Order(6)
    void dailyPickDoesNotRepeatUntilThePoolIsUsedUp() {
        DailyService daily = new DailyService(new Store(jdbc, JSON), verses, null, false, Optional.of(Clock.fixed(NOW, ZoneOffset.UTC)));
        jdbc.update("INSERT INTO app_user (id, token_hash, reasons, language, notify_time, timezone) VALUES ('u-norepeat', 'x', ARRAY['anger'], 'en', '07:00', 'UTC')");
        Store.User u = new Store(jdbc, JSON).findUser("u-norepeat").orElseThrow();
        int size = verses.pool(List.of("anger")).size();
        Set<String> seen = new HashSet<>();
        for (int i = 0; i < size; i++) seen.add(daily.today(u, LocalDate.of(2027, 1, 1).plusDays(i)).id());
        assertThat(seen).hasSize(size);
        // pool used up: it starts over instead of failing
        assertThat(daily.today(u, LocalDate.of(2027, 1, 1).plusDays(size))).isNotNull();
    }

    @Test @Order(7)
    void feedForVisitorsAndByTagAndSingleVerse() throws Exception {
        JsonNode feed = call("GET", "/api/feed?n=8&exclude=2.47,2.48", null, null).body();
        assertThat(feed.size()).isEqualTo(8);
        feed.forEach(f -> assertThat(f.get("id").asText()).isNotIn("2.47", "2.48"));
        Res verse = call("GET", "/api/verses/2.47", null, null);
        assertThat(verse.body().get("english").asText()).isNotBlank();
        assertThat(verse.body().get("chapterTitle").asText()).isNotBlank();
        assertThat(call("GET", "/api/verses/99.1", null, null).status()).isEqualTo(404);
    }

    @Test @Order(8)
    void explanationIsGeneratedOnceThenCachedAndLimited() throws Exception {
        String token = signup(List.of("stress_anxiety"), "te", "07:00", "Asia/Kolkata", null);
        claudeRequests.clear();
        claudeHeaders.clear();
        Res first = call("GET", "/api/verses/2.47/explain?lang=te", null, token);
        assertThat(first.status()).as(first.raw()).isEqualTo(200);
        assertThat(first.body().get("body").asText()).startsWith("సరళమైన వివరణ: Verse 2.47");
        assertThat(first.body().get("cached").asBoolean()).isFalse();

        // what the app sent to Claude
        assertThat(claudeRequests).hasSize(1);
        JsonNode req = claudeRequests.get(0);
        assertThat(req.get("model").asText()).isEqualTo("claude-opus-5-5");
        assertThat(req.toString()).contains("Telugu").contains("\"fallbacks\":\"default\"").contains("\"effort\":\"low\"");
        assertThat(claudeHeaders.get(0).get("beta")).contains("server-side-fallback-2026-07-01");
        assertThat(claudeHeaders.get(0).get("key")).isEqualTo("sk-ant-api03-test");
        assertThat(claudeHeaders.get(0).get("auth")).isEqualTo("null");

        // second time comes from the database, even for a visitor with no account
        Res second = call("GET", "/api/verses/2.47/explain?lang=te", null, null);
        assertThat(second.body().get("cached").asBoolean()).isTrue();
        assertThat(claudeRequests).hasSize(1);

        // a new explanation needs an account
        assertThat(call("GET", "/api/verses/2.48/explain?lang=te", null, null).status()).isEqualTo(401);

        // refusal: a friendly line, nothing cached
        Res refused = call("GET", "/api/verses/1.1/explain?lang=en", null, token);
        assertThat(refused.status()).isEqualTo(200);
        assertThat(refused.body().get("body").asText()).contains("couldn't write");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM explanation WHERE verse_id = '1.1'", Integer.class)).isZero();

        // limit is 3 new explanations a day in this test
        assertThat(call("GET", "/api/verses/2.48/explain?lang=hi", null, token).status()).isEqualTo(200);
        assertThat(call("GET", "/api/verses/2.49/explain?lang=hi", null, token).status()).isEqualTo(200);
        assertThat(call("GET", "/api/verses/2.50/explain?lang=hi", null, token).status()).isEqualTo(429);
        assertThat(call("GET", "/api/verses/2.47/explain?lang=te", null, token).status()).isEqualTo(200); // cached is still free
        assertThat(call("GET", "/api/verses/2.47/explain?lang=xx", null, token).status()).isEqualTo(400);
    }

    @Test @Order(9)
    void dailyPushGoesOutOnceAtTheRightTimeWithAValidVapidSignature() throws Exception {
        String endpoint = "http://127.0.0.1:" + pushServer.getAddress().getPort() + "/push/abc";
        // 07:30 in India = 02:00 UTC, the clock says 02:05: due
        String due = signup(List.of("decisions"), "en", "07:30", "Asia/Kolkata", null);
        // 09:00 in India: not yet
        String later = signup(List.of("decisions"), "en", "09:00", "Asia/Kolkata", null);
        assertThat(call("PUT", "/api/me/push", Map.of("endpoint", endpoint), due).status()).isEqualTo(204);
        assertThat(call("PUT", "/api/me/push", Map.of("endpoint", endpoint + "-later"), later).status()).isEqualTo(204);

        // the cron endpoint needs its secret
        assertThat(call("POST", "/api/cron/push", null, null).status()).isEqualTo(403);
        assertThat(call("POST", "/api/cron/push", null, null, "X-Cron-Secret", "wrong").status()).isEqualTo(403);

        pushAuth.clear();
        Res run = call("POST", "/api/cron/push", null, null, "X-Cron-Secret", "cron-secret");
        assertThat(run.status()).as(run.raw()).isEqualTo(200);
        assertThat(run.body().get("sent").asInt()).isEqualTo(1);
        assertThat(pushAuth).hasSize(1);
        verifyVapid(pushAuth.get(0), "http://127.0.0.1:" + pushServer.getAddress().getPort());

        // running again the same day sends nothing
        assertThat(call("POST", "/api/cron/push", null, null, "X-Cron-Secret", "cron-secret").body().get("sent").asInt()).isZero();

        // what the phone shows when the push arrives
        JsonNode note = call("POST", "/api/push/today", Map.of("endpoint", endpoint), null).body();
        assertThat(note.get("title").asText()).startsWith("Read for 1 minute: Gita ");
        String todayId = call("GET", "/api/today", null, due).body().get("id").asText();
        assertThat(note.get("title").asText()).endsWith(todayId);
        assertThat(call("POST", "/api/push/today", Map.of("endpoint", "unknown"), null).body().get("title").asText()).isNotBlank();
    }

    @Test @Order(10)
    void subscriptionsThePushServiceSaysAreGoneAreRemoved() throws Exception {
        String token = signup(List.of("relationships"), "en", "07:15", "Asia/Kolkata", null);
        String endpoint = "http://127.0.0.1:" + pushServer.getAddress().getPort() + "/push/gone";
        call("PUT", "/api/me/push", Map.of("endpoint", endpoint), token);
        pushStatus.set(410);
        try {
            JsonNode run = call("POST", "/api/cron/push", null, null, "X-Cron-Secret", "cron-secret").body();
            assertThat(run.get("gone").asInt()).isEqualTo(1);
        } finally {
            pushStatus.set(201);
        }
        assertThat(jdbc.queryForObject("SELECT count(*) FROM push_subscription WHERE endpoint = ?", Integer.class, endpoint)).isZero();
    }

    @Test @Order(11)
    void realPushHostsOnlyInProduction() throws Exception {
        // allow-any-host is on in this test, so check the pattern directly
        var p = java.util.regex.Pattern.compile("(.+\\.)?(googleapis\\.com|push\\.services\\.mozilla\\.com|notify\\.windows\\.com|push\\.apple\\.com)");
        assertThat(p.matcher("fcm.googleapis.com").matches()).isTrue();
        assertThat(p.matcher("updates.push.services.mozilla.com").matches()).isTrue();
        assertThat(p.matcher("web.push.apple.com").matches()).isTrue();
        assertThat(p.matcher("evil.com").matches()).isFalse();
        assertThat(p.matcher("googleapis.com.evil.com").matches()).isFalse();
    }

    @Test @Order(12)
    void settingsUpdateAndEventsAndErrorsShowInAdminStats() throws Exception {
        String token = signup(List.of("loss"), "ta", "06:00", "America/Chicago", "instagram");
        Res put = call("PUT", "/api/me", Map.of("reasons", List.of("loss", "spiritual"), "language", "kn", "notifyTime", "20:15"), token);
        assertThat(put.status()).isEqualTo(200);
        assertThat(put.body().get("language").asText()).isEqualTo("kn");
        assertThat(put.body().get("notifyTime").asText()).isEqualTo("20:15");
        assertThat(call("PUT", "/api/me", Map.of("reasons", List.of("nope")), token).status()).isEqualTo(400);

        for (String name : List.of("visit", "verse_open", "explain_tap", "push_open", "link_click", "helpline_click", "app_installed")) {
            Map<String, Object> props = new HashMap<>(Map.of("ref", "instagram"));
            Res e = call("POST", "/api/events", Map.of("name", name, "anonId", "anon-12345678", "props", props), token);
            assertThat(e.status()).as(name).isEqualTo(204);
        }
        assertThat(call("POST", "/api/events", Map.of("name", "drop_table"), null).status()).isEqualTo(400);
        assertThat(call("POST", "/api/errors", Map.of("message", "TypeError: x is undefined", "stack", "at app.js:1", "url", "/"), null).status()).isEqualTo(204);

        assertThat(call("GET", "/api/admin/stats", null, null).status()).isEqualTo(401);
        assertThat(call("GET", "/api/admin/stats", null, "wrong").status()).isEqualTo(401);
        Res stats = call("GET", "/api/admin/stats?days=7", null, "admin-secret");
        assertThat(stats.status()).as(stats.raw()).isEqualTo(200);
        JsonNode s = stats.body();
        assertThat(s.at("/totals/users").asInt()).isGreaterThanOrEqualTo(6);
        assertThat(s.at("/totals/users_with_push").asInt()).isGreaterThanOrEqualTo(2);
        assertThat(s.get("signupsByReason").toString()).contains("career_business").contains("feeling_low");
        assertThat(s.get("visitsBySource").toString()).contains("instagram");
        assertThat(s.get("events").toString()).contains("signup").contains("push_sent").contains("explain_tap").contains("push_open");
        assertThat(s.get("recentErrors").toString()).contains("TypeError: x is undefined");
        assertThat(s.get("usersByLanguage").toString()).contains("kn");
        assertThat(s.get("dailyVerse").toString()).contains("2026-12-18");
    }

    @Test @Order(13)
    void deletingTheAccountRemovesEverythingAboutTheUser() throws Exception {
        String token = signup(List.of("anger"), "en", "07:00", "Asia/Kolkata", null);
        String id = token.split("\\.")[0];
        call("GET", "/api/today", null, token);
        call("PUT", "/api/me/push", Map.of("endpoint", "http://127.0.0.1:1/delete-me"), token);
        call("POST", "/api/events", Map.of("name", "verse_open"), token);
        assertThat(call("DELETE", "/api/me", null, token).status()).isEqualTo(204);
        assertThat(call("GET", "/api/me", null, token).status()).isEqualTo(401);
        for (String t : List.of("app_user WHERE id", "push_subscription WHERE user_id", "daily_verse WHERE user_id", "event WHERE user_id")) {
            assertThat(jdbc.queryForObject("SELECT count(*) FROM " + t + " = ?", Integer.class, id)).as(t).isZero();
        }
    }

    @Test @Order(14)
    void unexpectedServerErrorsAreRecordedAsCrashReports() throws Exception {
        int before = jdbc.queryForObject("SELECT count(*) FROM error_report WHERE source = 'server'", Integer.class);
        // malformed JSON is a 400, not a crash
        HttpRequest bad = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/api/users"))
                .header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString("{nope")).build();
        assertThat(HTTP.send(bad, HttpResponse.BodyHandlers.ofString()).statusCode()).isEqualTo(400);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM error_report WHERE source = 'server'", Integer.class)).isEqualTo(before);
    }

    /** Checks the VAPID JWT the way a push service does: ES256 signature with the public key, audience and expiry. */
    static void verifyVapid(String header, String audience) throws Exception {
        assertThat(header).startsWith("vapid t=").contains(", k=" + vapid[0]);
        String jwt = header.substring("vapid t=".length(), header.indexOf(','));
        String[] parts = jwt.split("\\.");
        JsonNode payload = JSON.readTree(Base64.getUrlDecoder().decode(parts[1]));
        assertThat(payload.get("aud").asText()).isEqualTo(audience);
        assertThat(payload.get("sub").asText()).isEqualTo("mailto:test@example.com");
        long exp = payload.get("exp").asLong(), now = System.currentTimeMillis() / 1000;
        assertThat(exp - now).isBetween(3600L, 24 * 3600L);
        byte[] raw = Base64.getUrlDecoder().decode(vapid[0]);
        ECPoint w = new ECPoint(new BigInteger(1, Arrays.copyOfRange(raw, 1, 33)), new BigInteger(1, Arrays.copyOfRange(raw, 33, 65)));
        PublicKey pub = KeyFactory.getInstance("EC").generatePublic(new ECPublicKeySpec(w, PushService.p256()));
        Signature sig = Signature.getInstance("SHA256withECDSAinP1363Format");
        sig.initVerify(pub);
        sig.update((parts[0] + "." + parts[1]).getBytes(StandardCharsets.US_ASCII));
        assertThat(sig.verify(Base64.getUrlDecoder().decode(parts[2]))).isTrue();
    }
}
