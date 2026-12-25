package app.gitadaily;

import java.time.*;
import java.time.format.DateTimeParseException;
import java.util.*;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api")
public class ApiController {
    private static final Logger log = LoggerFactory.getLogger(ApiController.class);
    static final int MAX_REASONS = 2;
    static final Set<String> CLIENT_EVENTS = Set.of(
            "visit", "signup_start", "verse_open", "verse_view", "explain_tap", "explain_shown",
            "push_enabled", "push_denied", "push_open", "install_prompt_shown", "install_accepted",
            "app_installed", "helpline_click", "share_click", "link_click", "settings_saved", "chat_open", "streak_shown",
            "chat_verse_open", "chat_cleared");
    private static final Pattern ANON_ID = Pattern.compile("[A-Za-z0-9-]{8,64}");
    private static final Pattern ENDPOINT_HOST = Pattern.compile(
            "(.+\\.)?(googleapis\\.com|push\\.services\\.mozilla\\.com|notify\\.windows\\.com|push\\.apple\\.com)");

    private final Store store;
    private final Verses verses;
    private final Auth auth;
    private final DailyService daily;
    private final PushService push;
    private final Explainer explainer;
    private final ChatService chat;
    private final int aiDailyLimit;
    private final boolean allowAnyPushHost;

    public ApiController(Store store, Verses verses, Auth auth, DailyService daily, PushService push, Explainer explainer,
                         ChatService chat,
                         @Value("${app.ai.daily-limit-per-user}") int aiDailyLimit,
                         @Value("${app.push.allow-any-host}") boolean allowAnyPushHost) {
        this.store = store;
        this.verses = verses;
        this.auth = auth;
        this.daily = daily;
        this.push = push;
        this.explainer = explainer;
        this.chat = chat;
        this.aiDailyLimit = aiDailyLimit;
        this.allowAnyPushHost = allowAnyPushHost;
    }

    // ---------- public ----------

    @GetMapping("/config")
    public Map<String, Object> config() {
        List<Map<String, Object>> reasons = new ArrayList<>();
        verses.reasons().forEach((key, r) -> reasons.add(Map.of("key", key, "label", r.label(), "showHelpline", r.showHelpline())));
        return Map.of(
                "reasons", reasons,
                "maxReasons", MAX_REASONS,
                "languages", Verses.LANGUAGES,
                "helpline", Verses.HELPLINE,
                "vapidPublicKey", push.publicKey(),
                "aiEnabled", explainer.configured(),
                "chatEnabled", chat.configured());
    }

    public record SignupRequest(List<String> reasons, String language, String notifyTime, String timezone, String source,
                                String anonId) {}

    @PostMapping("/users")
    public ResponseEntity<Map<String, Object>> signup(@RequestBody SignupRequest req) {
        List<String> reasons = checkReasons(req.reasons());
        String language = checkLanguage(req.language());
        LocalTime time = checkTime(req.notifyTime());
        String tz = checkZone(req.timezone());
        String source = req.source() == null ? null : req.source().replaceAll("[^A-Za-z0-9_.-]", "");
        if (source != null && source.length() > 40) source = source.substring(0, 40);
        Auth.NewToken t = Auth.newToken();
        store.createUser(t.id(), t.hash(), reasons, language, time, tz, source);
        Map<String, Object> props = new HashMap<>();
        props.put("reasons", reasons);
        props.put("language", language);
        if (source != null) props.put("ref", source);
        store.event("signup", anonId(req.anonId()), t.id(), props);
        Store.User u = store.findUser(t.id()).orElseThrow();
        return ResponseEntity.status(HttpStatus.CREATED).body(Map.of("token", t.token(), "user", me(u)));
    }

    @GetMapping("/verses/{id}")
    public Map<String, Object> verse(@PathVariable String id) {
        return view(verses.get(id).orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "no such verse")));
    }

    /** Verses to swipe through: the reader's themes first when signed up, otherwise every theme. */
    @GetMapping("/feed")
    public List<Map<String, Object>> feed(@RequestHeader(value = "Authorization", required = false) String authz,
                                          @RequestParam(defaultValue = "10") int n,
                                          @RequestParam(defaultValue = "") String exclude,
                                          @RequestParam(defaultValue = "") String tag) {
        n = Math.max(1, Math.min(n, 30));
        Set<String> skip = new HashSet<>(Arrays.asList(exclude.split(",")));
        List<Verses.Verse> pool;
        if (!tag.isBlank()) {
            pool = verses.all().stream().filter(v -> v.tags().contains(tag)).toList();
        } else {
            pool = auth.user(authz).map(u -> verses.pool(u.reasons())).orElseGet(() -> verses.pool(List.of()));
            if (pool.size() - skip.size() < n) pool = verses.all().stream().filter(Verses.Verse::dailyPush).toList();
        }
        return verses.shuffled(pool).stream().filter(v -> !skip.contains(v.id())).limit(n).map(this::view).toList();
    }

    // ---------- account ----------

    @GetMapping("/me")
    public Map<String, Object> getMe(@RequestHeader(value = "Authorization", required = false) String authz) {
        return me(auth.require(authz));
    }

    public record SettingsRequest(List<String> reasons, String language, String notifyTime, String timezone) {}

    @PutMapping("/me")
    public Map<String, Object> putMe(@RequestHeader(value = "Authorization", required = false) String authz,
                                     @RequestBody SettingsRequest req) {
        Store.User u = auth.require(authz);
        List<String> reasons = req.reasons() == null ? u.reasons() : checkReasons(req.reasons());
        String language = req.language() == null ? u.language() : checkLanguage(req.language());
        LocalTime time = req.notifyTime() == null ? u.notifyTime() : checkTime(req.notifyTime());
        String tz = req.timezone() == null ? u.timezone() : checkZone(req.timezone());
        // A later reminder time today should still arrive today.
        boolean resetPush = time.isAfter(u.notifyTime()) || !tz.equals(u.timezone());
        store.updateUser(u.id(), reasons, language, time, tz, resetPush);
        return me(store.findUser(u.id()).orElseThrow());
    }

    @DeleteMapping("/me")
    public ResponseEntity<Void> deleteMe(@RequestHeader(value = "Authorization", required = false) String authz) {
        Store.User u = auth.require(authz);
        store.deleteUser(u.id());
        store.event("account_deleted", null, null, null);
        return ResponseEntity.noContent().build();
    }

    public record PushRequest(String endpoint) {}

    @PutMapping("/me/push")
    public ResponseEntity<Void> savePush(@RequestHeader(value = "Authorization", required = false) String authz,
                                         @RequestBody PushRequest req) {
        Store.User u = auth.require(authz);
        store.savePush(checkEndpoint(req.endpoint()), u.id());
        return ResponseEntity.noContent().build();
    }

    @DeleteMapping("/me/push")
    public ResponseEntity<Void> deletePush(@RequestHeader(value = "Authorization", required = false) String authz) {
        store.deletePushes(auth.require(authz).id());
        return ResponseEntity.noContent().build();
    }

    // ---------- daily verse ----------

    @GetMapping("/today")
    public Map<String, Object> today(@RequestHeader(value = "Authorization", required = false) String authz) {
        Store.User u = auth.require(authz);
        LocalDate day = daily.localDay(u);
        Verses.Verse v = daily.today(u, day);
        store.markOpened(u.id(), day);
        Map<String, Object> out = new LinkedHashMap<>(view(v));
        out.put("day", day.toString());
        out.put("streak", streak(store.touchStreak(u.id(), day)));
        return out;
    }

    /** Called by the service worker when the empty "tickle" push arrives, to get the words to show. */
    @PostMapping("/push/today")
    public Map<String, Object> pushToday(@RequestBody PushRequest req) {
        Optional<Store.User> user = req.endpoint() == null ? Optional.empty() : store.userByEndpoint(req.endpoint());
        if (user.isEmpty()) {
            return Map.of("title", "Your verse for today", "body", "Read for 1 minute.", "url", "/?from=push");
        }
        Store.User u = user.get();
        Verses.Verse v = daily.today(u, daily.localDay(u));
        String line = v.english();
        if (line.length() > 110) line = line.substring(0, line.lastIndexOf(' ', 107) > 0 ? line.lastIndexOf(' ', 107) : 107) + "…";
        return Map.of("title", "Read for 1 minute: Gita " + v.id(), "body", line, "url", "/?from=push");
    }

    // ---------- explanations ----------

    @GetMapping("/verses/{id}/explain")
    public Map<String, Object> explain(@RequestHeader(value = "Authorization", required = false) String authz,
                                       @PathVariable String id, @RequestParam(defaultValue = "en") String lang) {
        Verses.Verse v = verses.get(id).orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "no such verse"));
        String language = checkLanguage(lang);
        Optional<String> cached = store.explanation(v.id(), language);
        if (cached.isPresent()) return explanation(v, language, cached.get(), true);

        Store.User u = auth.require(authz);
        if (!explainer.configured()) throw new ApiException(HttpStatus.SERVICE_UNAVAILABLE, "Explanations are not switched on yet.");
        LocalDate day = daily.localDay(u);
        if (store.aiUsage(u.id(), day) >= aiDailyLimit) {
            throw new ApiException(HttpStatus.TOO_MANY_REQUESTS, "You've read a lot of explanations today. More tomorrow!");
        }
        try {
            Explainer.Result r = explainer.explain(v, Verses.LANGUAGES.get(language));
            store.addAiUsage(u.id(), day);
            store.saveExplanation(v.id(), language, r.body(), r.model());
            return explanation(v, language, r.body(), false);
        } catch (Explainer.Refused e) {
            return explanation(v, language, "We couldn't write a simple explanation for this verse. Try the next one.", false);
        } catch (ApiException e) {
            throw e;
        } catch (Exception e) {
            log.warn("explanation failed for {} {}", v.id(), language, e);
            store.error("ai", e.toString(), null, "/api/verses/" + v.id() + "/explain?lang=" + language, null);
            throw new ApiException(HttpStatus.BAD_GATEWAY, "Couldn't get the explanation right now. Please try again.");
        }
    }

    // ---------- "Ask the Gita" chat ----------

    @GetMapping("/chat")
    public Map<String, Object> chatHistory(@RequestHeader(value = "Authorization", required = false) String authz) {
        Store.User u = auth.require(authz);
        List<Map<String, Object>> messages = chat.history(u).stream()
                .map(m -> chatMessage(m.role(), m.body(), m.verseIds(), m.helpline())).toList();
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("messages", messages);
        out.put("used", chat.used(u));
        out.put("limit", chat.dailyLimit());
        out.put("maxChars", chat.maxChars());
        out.put("enabled", chat.configured());
        return out;
    }

    public record ChatRequest(String message) {}

    @PostMapping("/chat")
    public Map<String, Object> chatSend(@RequestHeader(value = "Authorization", required = false) String authz,
                                        @RequestBody ChatRequest req) {
        Store.User u = auth.require(authz);
        ChatService.Result r = chat.send(u, req.message());
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("reply", chatMessage("assistant", r.reply().body(),
                r.reply().verses().stream().map(Verses.Verse::id).toList(), r.reply().helpline()));
        out.put("used", r.used());
        out.put("limit", r.limit());
        out.put("streak", streak(r.streak()));
        return out;
    }

    @DeleteMapping("/chat")
    public ResponseEntity<Void> chatClear(@RequestHeader(value = "Authorization", required = false) String authz) {
        store.clearChat(auth.require(authz).id());
        return ResponseEntity.noContent().build();
    }

    // ---------- analytics and crash reports ----------

    public record EventRequest(String name, String anonId, Map<String, Object> props) {}

    @PostMapping("/events")
    public ResponseEntity<Void> event(@RequestHeader(value = "Authorization", required = false) String authz,
                                      @RequestBody EventRequest req) {
        if (req.name() == null || !CLIENT_EVENTS.contains(req.name())) throw new ApiException(HttpStatus.BAD_REQUEST, "unknown event");
        Map<String, Object> props = new HashMap<>();
        if (req.props() != null) {
            req.props().forEach((k, val) -> {
                if (props.size() < 10 && k.length() <= 30 && (val == null || val instanceof Number || val instanceof Boolean
                        || (val instanceof String s && s.length() <= 200))) props.put(k, val);
            });
        }
        store.event(req.name(), anonId(req.anonId()), auth.user(authz).map(Store.User::id).orElse(null), props);
        return ResponseEntity.noContent().build();
    }

    public record ErrorRequest(String message, String stack, String url) {}

    @PostMapping("/errors")
    public ResponseEntity<Void> clientError(@RequestBody ErrorRequest req,
                                            @RequestHeader(value = "User-Agent", required = false) String ua) {
        store.error("client", cut(req.message(), 500), cut(req.stack(), 4000), cut(req.url(), 300), cut(ua, 300));
        return ResponseEntity.noContent().build();
    }

    // ---------- helpers ----------

    Map<String, Object> view(Verses.Verse v) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", v.id());
        m.put("chapter", v.chapter());
        m.put("verse", v.verse());
        m.put("chapterTitle", verses.chapterTitle(v.chapter()));
        m.put("sanskrit", v.sanskrit());
        m.put("transliteration", v.transliteration());
        m.put("english", v.english());
        m.put("tags", v.tags().stream().map(verses::tagLabel).toList());
        m.put("showHelpline", v.showHelpline());
        return m;
    }

    private Map<String, Object> chatMessage(String role, String body, List<String> verseIds, boolean helpline) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("role", role);
        m.put("body", body);
        m.put("verses", verseIds.stream().map(verses::get).flatMap(Optional::stream).map(this::view).toList());
        m.put("helpline", helpline);
        return m;
    }

    private static Map<String, Object> streak(Store.Streak s) {
        return Map.of("current", s.current(), "best", s.best(), "broken", s.broken());
    }

    private Map<String, Object> explanation(Verses.Verse v, String language, String body, boolean cached) {
        return Map.of("verseId", v.id(), "language", language, "body", body, "cached", cached);
    }

    private Map<String, Object> me(Store.User u) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", u.id());
        m.put("reasons", u.reasons());
        m.put("language", u.language());
        m.put("notifyTime", u.notifyTime().toString());
        m.put("timezone", u.timezone());
        m.put("showHelpline", u.reasons().stream().map(verses.reasons()::get).anyMatch(r -> r != null && r.showHelpline()));
        return m;
    }

    private List<String> checkReasons(List<String> reasons) {
        if (reasons == null || reasons.isEmpty() || reasons.size() > MAX_REASONS
                || !verses.reasons().keySet().containsAll(reasons) || new HashSet<>(reasons).size() != reasons.size()) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "pick one or two reasons");
        }
        return reasons;
    }

    private static String checkLanguage(String lang) {
        if (lang == null || !Verses.LANGUAGES.containsKey(lang)) throw new ApiException(HttpStatus.BAD_REQUEST, "unknown language");
        return lang;
    }

    private static LocalTime checkTime(String t) {
        try {
            return t == null ? LocalTime.of(7, 0) : LocalTime.parse(t).withSecond(0).withNano(0);
        } catch (DateTimeParseException e) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "bad time");
        }
    }

    private static String checkZone(String tz) {
        if (tz == null || tz.isBlank()) return "Asia/Kolkata";
        try {
            return ZoneId.of(tz).getId();
        } catch (DateTimeException e) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "bad time zone");
        }
    }

    private String checkEndpoint(String endpoint) {
        try {
            var uri = java.net.URI.create(endpoint);
            if ("https".equals(uri.getScheme()) && uri.getHost() != null
                    && (allowAnyPushHost || ENDPOINT_HOST.matcher(uri.getHost()).matches()) && endpoint.length() <= 1000) {
                return endpoint;
            }
        } catch (Exception ignored) {
            // fall through
        }
        if (allowAnyPushHost && endpoint != null && endpoint.startsWith("http://127.0.0.1")) return endpoint;
        throw new ApiException(HttpStatus.BAD_REQUEST, "bad push endpoint");
    }

    private static String anonId(String id) {
        return id != null && ANON_ID.matcher(id).matches() ? id : null;
    }

    private static String cut(String s, int max) {
        return s == null ? null : s.length() > max ? s.substring(0, max) : s;
    }
}
