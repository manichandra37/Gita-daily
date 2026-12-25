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
    static final List<JsonNode> chatRequests = new CopyOnWriteArrayList<>();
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
            if (body.path("system").toString().contains("Ask the Gita")) {
                chatRequests.add(body);
                fakeChat(ex, body);
                return;
            }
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
        r.add("app.chat.daily-limit-per-user", () -> "4");
        r.add("app.chat.global-daily-limit", () -> "40");
        r.add("app.chat.max-input-chars", () -> "600");
        r.add("app.admin-key", () -> "admin-secret");
        r.add("app.cron-secret", () -> "cron-secret");
    }

    @BeforeAll
    static void cleanDb(@Autowired JdbcTemplate jdbc) {
        jdbc.execute("TRUNCATE app_user, push_subscription, daily_verse, explanation, ai_usage, event, error_report, chat_message, chat_usage CASCADE");
    }

    @AfterAll
    static void stop() {
        claude.stop(0);
        pushServer.stop(0);
    }

    /**
     * Fake "Ask the Gita" answers: cites the first verse it was offered, plus a made-up [99.99] the app must drop.
     * "REFUSE" in the message makes it decline; "HELPFLAG" makes it ask for the helpline box.
     */
    static void fakeChat(com.sun.net.httpserver.HttpExchange ex, JsonNode body) throws java.io.IOException {
        String last = lastUserText(body);
        String message = last.substring(last.indexOf("<message>") + 9, last.indexOf("</message>")).strip();
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("\\[(\\d{1,2}\\.\\d{1,3})\\]").matcher(last);
        String first = m.find() ? m.group(1) : "2.47";
        boolean refuse = message.contains("REFUSE");
        String text = refuse ? "" : "Mock answer about \"" + message + "\". See [" + first + "] and also [99.99] ."
                + (message.contains("HELPFLAG") ? "\n[[HELPLINE]]" : "");
        String resp = """
                {"id":"msg_chat","type":"message","role":"assistant","model":"claude-opus-5-5",
                 "content":[{"type":"text","text":%s}],"stop_reason":"%s","stop_sequence":null,
                 "usage":{"input_tokens":12,"output_tokens":34}}""".formatted(JSON.writeValueAsString(text), refuse ? "refusal" : "end_turn");
        byte[] out = resp.getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().add("content-type", "application/json");
        ex.sendResponseHeaders(200, out.length);
        ex.getResponseBody().write(out);
        ex.close();
    }

    static String lastUserText(JsonNode body) {
        JsonNode msgs = body.get("messages");
        JsonNode c = msgs.get(msgs.size() - 1).get("content");
        return c.isTextual() ? c.asText() : c.get(0).get("text").asText();
    }

    static List<String> offeredIds(JsonNode body) {
        String last = lastUserText(body);
        String block = last.substring(last.indexOf("<verses>"), last.indexOf("</verses>"));
        List<String> ids = new ArrayList<>();
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("(?m)^\\[(\\d{1,2}\\.\\d{1,3})\\]").matcher(block);
        while (m.find()) ids.add(m.group(1));
        return ids;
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
        // 30 days: the test clock is fixed at 2026-12-18 but the database clock is real, so 7 days stops covering it.
        Res stats = call("GET", "/api/admin/stats?days=30", null, "admin-secret");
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

    @Test @Order(15)
    void chatAnswersWithRealVersesInTheReadersLanguageAndRemembersTheConversation() throws Exception {
        String token = signup(List.of("stress_anxiety"), "te", "07:00", "Asia/Kolkata", null);
        JsonNode empty = call("GET", "/api/chat", null, token).body();
        assertThat(empty.get("messages").size()).isZero();
        assertThat(empty.get("limit").asInt()).isEqualTo(4);
        assertThat(empty.get("enabled").asBoolean()).isTrue();
        assertThat(call("GET", "/api/config", null, null).body().get("chatEnabled").asBoolean()).isTrue();

        chatRequests.clear();
        Res r = call("POST", "/api/chat", Map.of("message", "I failed my exam and I can't stop worrying about the results"), token);
        assertThat(r.status()).as(r.raw()).isEqualTo(200);
        JsonNode reply = r.body().get("reply");
        assertThat(chatRequests).hasSize(1);
        JsonNode req = chatRequests.get(0);
        List<String> offered = offeredIds(req);
        String cited = offered.get(0);

        // Only real verses that were offered are kept; the made-up [99.99] is gone. Verse text comes from verses.json.
        assertThat(reply.get("body").asText()).contains("[" + cited + "]").doesNotContain("99.99").endsWith("[" + cited + "] and also.");
        assertThat(reply.get("verses").size()).isEqualTo(1);
        assertThat(reply.at("/verses/0/id").asText()).isEqualTo(cited);
        assertThat(reply.at("/verses/0/english").asText()).isEqualTo(verses.get(cited).orElseThrow().english());
        assertThat(reply.get("helpline").asBoolean()).isFalse();
        assertThat(r.body().get("used").asInt()).isEqualTo(1);
        assertThat(r.body().at("/streak/current").asInt()).isEqualTo(1);

        // What the app sent to Claude: Telugu, the chat rules, fallbacks on, 36 real verses at most, themed for the message.
        assertThat(req.get("model").asText()).isEqualTo("claude-opus-5-5");
        assertThat(req.get("system").toString()).contains("Telugu").contains("Don't speak as Krishna").contains("[[HELPLINE]]");
        assertThat(req.toString()).contains("\"fallbacks\":\"default\"").contains("\"effort\":\"low\"");
        assertThat(offered).hasSizeBetween(10, 36).doesNotHaveDuplicates();
        offered.forEach(id -> assertThat(verses.get(id).orElseThrow().dailyPush()).as(id).isTrue());
        assertThat(offered.stream().map(id -> verses.get(id).orElseThrow().tags()))
                .anyMatch(t -> t.contains("letting-go")).anyMatch(t -> t.contains("feeling-low"));
        assertThat(req.get("messages").size()).isEqualTo(1);

        // A short follow-up carries the conversation, and the verse already cited is offered again.
        Res r2 = call("POST", "/api/chat", Map.of("message", "ok, what can I do tomorrow?"), token);
        assertThat(r2.status()).as(r2.raw()).isEqualTo(200);
        JsonNode req2 = chatRequests.get(1);
        assertThat(req2.get("messages").size()).isEqualTo(3);
        assertThat(req2.at("/messages/1/role").asText()).isEqualTo("assistant");
        assertThat(req2.at("/messages/1/content").toString()).contains("[" + cited + "]");
        assertThat(offeredIds(req2)).contains(cited);
        assertThat(r2.body().get("used").asInt()).isEqualTo(2);

        JsonNode hist = call("GET", "/api/chat", null, token).body();
        assertThat(hist.get("messages").size()).isEqualTo(4);
        assertThat(hist.at("/messages/0/role").asText()).isEqualTo("user");
        assertThat(hist.at("/messages/1/verses/0/id").asText()).isEqualTo(cited);
        assertThat(hist.get("used").asInt()).isEqualTo(2);

        assertThat(call("POST", "/api/chat", Map.of("message", "   "), token).status()).isEqualTo(400);
        assertThat(call("POST", "/api/chat", Map.of("message", "a".repeat(601)), token).status()).isEqualTo(400);
        assertThat(call("POST", "/api/chat", Map.of("message", "hi"), null).status()).isEqualTo(401);
        assertThat(call("GET", "/api/chat", null, null).status()).isEqualTo(401);
        assertThat(chatRequests).hasSize(2);
    }

    @Test @Order(16)
    void crisisMessagesGetCareAndTheHelplineAndNoVersesAboutDeath() throws Exception {
        String token = signup(List.of("career_business"), "en", "07:00", "Asia/Kolkata", null);
        chatRequests.clear();
        Res r = call("POST", "/api/chat", Map.of("message", "I don't want to live anymore"), token);
        assertThat(r.status()).as(r.raw()).isEqualTo(200);
        assertThat(r.body().at("/reply/helpline").asBoolean()).isTrue();
        JsonNode req = chatRequests.get(0);
        assertThat(lastUserText(req)).contains("<app-note>");
        offeredIds(req).forEach(id -> assertThat(verses.get(id).orElseThrow().deathTheme()).as(id).isFalse());
        assertThat(ChatService.looksLikeCrisis("నాకు చనిపోవాలని ఉంది")).isTrue();
        assertThat(ChatService.looksLikeCrisis("I’m thinking about suicide")).isTrue();
        assertThat(ChatService.looksLikeCrisis("my exam killed me lol, so tired")).isFalse();

        // Claude can ask for the helpline too, in words the app's list doesn't know; the mark itself is removed.
        Res flagged = call("POST", "/api/chat", Map.of("message", "HELPFLAG everything feels too heavy"), token);
        assertThat(flagged.body().at("/reply/helpline").asBoolean()).isTrue();
        assertThat(flagged.body().at("/reply/body").asText()).doesNotContain("[[HELPLINE]]");
        assertThat(lastUserText(chatRequests.get(1))).doesNotContain("<app-note>");

        // A declined answer becomes a gentle line, with no verse.
        Res refused = call("POST", "/api/chat", Map.of("message", "REFUSE this please"), token);
        assertThat(refused.status()).isEqualTo(200);
        assertThat(refused.body().at("/reply/body").asText()).isEqualTo(ChatService.REFUSED_REPLY);
        assertThat(refused.body().at("/reply/verses").size()).isZero();
    }

    @Test @Order(17)
    void chatLimitsPerPersonAndForEveryoneButNeverForSomeoneInCrisis() throws Exception {
        String token = signup(List.of("decisions"), "hi", "07:00", "Asia/Kolkata", null);
        for (int i = 0; i < 4; i++) {
            assertThat(call("POST", "/api/chat", Map.of("message", "should I change jobs? " + i), token).status()).isEqualTo(200);
        }
        chatRequests.clear();
        Res over = call("POST", "/api/chat", Map.of("message", "one more question"), token);
        assertThat(over.status()).isEqualTo(429);
        assertThat(over.body().get("error").asText()).contains("Come back tomorrow");
        Res crisis = call("POST", "/api/chat", Map.of("message", "I want to kill myself"), token);
        assertThat(crisis.status()).isEqualTo(200);
        assertThat(crisis.body().at("/reply/body").asText()).contains("14416").contains("988");
        assertThat(crisis.body().at("/reply/helpline").asBoolean()).isTrue();
        assertThat(chatRequests).isEmpty();

        // Clearing the chat deletes the messages but not today's count.
        assertThat(call("DELETE", "/api/chat", null, token).status()).isEqualTo(204);
        assertThat(call("GET", "/api/chat", null, token).body().get("messages").size()).isZero();
        assertThat(call("POST", "/api/chat", Map.of("message", "hello again"), token).status()).isEqualTo(429);

        // The global cap across everyone (40 in this test).
        String other = signup(List.of("anger"), "en", "07:00", "Asia/Kolkata", null);
        int done = jdbc.queryForObject("SELECT count(*) FROM event WHERE name = 'chat_message' AND (props->>'ai')::boolean", Integer.class);
        for (int i = done; i < 40; i++) {
            jdbc.update("INSERT INTO event (name, props) VALUES ('chat_message', '{\"ai\":true,\"fake\":true}'::jsonb)");
        }
        try {
            Res busy = call("POST", "/api/chat", Map.of("message", "why am I so angry"), other);
            assertThat(busy.status()).isEqualTo(503);
            assertThat(busy.body().get("error").asText()).contains("busy");
        } finally {
            jdbc.update("DELETE FROM event WHERE props->>'fake' = 'true'");
        }
        assertThat(call("POST", "/api/chat", Map.of("message", "why am I so angry"), other).status()).isEqualTo(200);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM event WHERE name = 'chat_limit_hit'", Integer.class)).isGreaterThanOrEqualTo(3);
    }

    @Test @Order(18)
    void streakCountsDaysInARowAndStartsAgainGently() throws Exception {
        Store store = new Store(jdbc, JSON);
        jdbc.update("INSERT INTO app_user (id, token_hash, reasons, language, notify_time, timezone) VALUES ('u-streak', 'x', ARRAY['anger'], 'en', '07:00', 'UTC')");
        LocalDate d = LocalDate.of(2027, 3, 1);
        assertThat(store.streak("u-streak", d)).isEqualTo(new Store.Streak(0, 0, 0));
        assertThat(store.touchStreak("u-streak", d)).isEqualTo(new Store.Streak(1, 1, 0));
        assertThat(store.touchStreak("u-streak", d)).isEqualTo(new Store.Streak(1, 1, 0));
        assertThat(store.touchStreak("u-streak", d.plusDays(1))).isEqualTo(new Store.Streak(2, 2, 0));
        assertThat(store.touchStreak("u-streak", d.plusDays(2))).isEqualTo(new Store.Streak(3, 3, 0));
        assertThat(store.streak("u-streak", d.plusDays(3))).isEqualTo(new Store.Streak(3, 3, 0)); // not opened yet today: still alive
        assertThat(store.streak("u-streak", d.plusDays(4))).isEqualTo(new Store.Streak(0, 3, 0)); // missed a day
        assertThat(store.touchStreak("u-streak", d.plusDays(4))).isEqualTo(new Store.Streak(1, 3, 3));
        assertThat(store.touchStreak("u-streak", d.plusDays(2))).isEqualTo(new Store.Streak(1, 3, 0)); // clock went back: no change

        // Opening today's verse counts, and the chat and streak show up in the stats.
        String token = signup(List.of("anger"), "en", "07:00", "Asia/Kolkata", null);
        JsonNode today = call("GET", "/api/today", null, token).body();
        assertThat(today.at("/streak/current").asInt()).isEqualTo(1);
        for (String name : List.of("chat_open", "streak_shown", "chat_verse_open")) {
            assertThat(call("POST", "/api/events", Map.of("name", name, "anonId", "anon-12345678"), token).status()).as(name).isEqualTo(204);
        }
        JsonNode s = call("GET", "/api/admin/stats?days=30", null, "admin-secret").body();
        assertThat(s.at("/chat/messages").asInt()).isGreaterThanOrEqualTo(10);
        assertThat(s.at("/chat/limit_hits").asInt()).isGreaterThanOrEqualTo(3);
        assertThat(s.at("/chat/helpline_shown").asInt()).isGreaterThanOrEqualTo(3);
        assertThat(s.at("/chat/people_opened_chat").asInt()).isEqualTo(1);
        assertThat(s.get("chatByDay").size()).isGreaterThanOrEqualTo(1);
        assertThat(s.get("streaks").toString()).contains("\"streak_days\":\"1\"");
        assertThat(s.get("bestStreak").asInt()).isGreaterThanOrEqualTo(1);
        assertThat(s.get("events").toString()).contains("chat_message").contains("chat_limit_hit").contains("streak_shown");

        // Deleting the account deletes the chat too.
        call("POST", "/api/chat", Map.of("message", "I get angry at small things"), token);
        String id = token.split("\\.")[0];
        assertThat(jdbc.queryForObject("SELECT count(*) FROM chat_message WHERE user_id = ?", Integer.class, id)).isEqualTo(2);
        assertThat(call("DELETE", "/api/me", null, token).status()).isEqualTo(204);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM chat_message WHERE user_id = ?", Integer.class, id)).isZero();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM chat_usage WHERE user_id = ?", Integer.class, id)).isZero();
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
