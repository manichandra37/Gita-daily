package app.gitadaily;

import java.time.LocalDate;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

/**
 * "Ask the Gita": someone writes what they're going through, the app picks candidate verses from verses.json
 * by theme, Claude answers in the person's language citing one or two of them as [2.47], and the app keeps
 * only citations that are real verses from that list. The verse text the reader sees always comes from verses.json.
 */
@Service
public class ChatService {
    private static final Logger log = LoggerFactory.getLogger(ChatService.class);

    static final Pattern CITATION = Pattern.compile("\\[(\\d{1,2}\\.\\d{1,3})\\]");
    static final String HELPLINE_MARK = "[[HELPLINE]]";
    static final int HISTORY_SENT = 10;      // earlier messages sent to Claude for follow-ups
    static final int HISTORY_SHOWN = 60;     // messages the chat screen loads
    static final int MAX_CANDIDATES = 36;

    /** Words that point to a theme. Lower case; a word matches anywhere in the message. */
    static final Map<String, List<String>> THEME_WORDS = new LinkedHashMap<>();
    static {
        THEME_WORDS.put("calm", List.of("stress", "anxious", "anxiety", "worry", "worried", "panic", "overthink", "nervous",
                "tension", "pressure", "restless", "can't sleep", "cant sleep", "chinta", "pareshan", "fear of"));
        THEME_WORDS.put("letting-go", List.of("result", "outcome", "expect", "exam", "marks", "grade", "rejected", "rejection",
                "waiting", "control", "attached", "let go", "interview", "offer", "visa"));
        THEME_WORDS.put("feeling-low", List.of("sad", "depress", "feel low", "feeling low", "lonely", "alone", "hopeless", "empty",
                "cry", "worthless", "failed", "failure", "fail", "broken", "nobody", "dukh", "udaas", "tired of"));
        THEME_WORDS.put("grief", List.of("died", "passed away", "lost my", "grief", "funeral", "miss my", "death of", "loss"));
        THEME_WORDS.put("anger", List.of("angry", "anger", "rage", "furious", "irritat", "hate", "frustrat", "gussa", "mad at", "shout"));
        THEME_WORDS.put("courage", List.of("scared", "fear", "afraid", "courage", "brave", "risk", "darr", "confidence", "nervous"));
        THEME_WORDS.put("motivation", List.of("lazy", "procrastinat", "motivat", "give up", "quit", "stuck", "no energy", "no point", "can't start"));
        THEME_WORDS.put("purpose", List.of("purpose", "meaning", "duty", "career", "job", "path", "calling", "dharma", "what should i do", "future"));
        THEME_WORDS.put("leadership", List.of("lead", "team", "manager", "boss", "business", "startup", "company", "employees"));
        THEME_WORDS.put("clarity", List.of("confus", "decide", "decision", "choice", "choose", "doubt", "dilemma", "which one", "should i"));
        THEME_WORDS.put("focus", List.of("focus", "distract", "phone", "concentrat", "study", "studies", "meditat", "scroll"));
        THEME_WORDS.put("relationships", List.of("wife", "husband", "girlfriend", "boyfriend", "partner", "friend", "family", "parents",
                "mother", "father", "mom", "dad", "brother", "sister", "breakup", "break up", "love", "relationship", "marriage",
                "married", "fight", "argument", "betray", "jealous", "in-laws", "colleague"));
        THEME_WORDS.put("happiness", List.of("happy", "happiness", "content", "peace", "joy", "satisf", "compare", "envy", "enough"));
        THEME_WORDS.put("faith", List.of("god", "faith", "pray", "krishna", "devotion", "bhakti", "surrender", "bhagwan", "devudu"));
        THEME_WORDS.put("wisdom", List.of("soul", "who am i", "atman", "karma", "gita", "rebirth", "meaning of life", "mind", "self"));
        THEME_WORDS.put("self-control", List.of("habit", "addict", "porn", "smok", "drink", "alcohol", "discipline", "urge", "craving",
                "temptation", "binge", "social media", "gaming", "instagram", "reels"));
    }

    /** Words that may mean someone is thinking about suicide or self-harm, in the app's languages. */
    static final List<String> CRISIS_WORDS = List.of(
            "suicide", "suicidal", "kill myself", "killing myself", "end my life", "end it all", "want to die", "wanna die",
            "don't want to live", "dont want to live", "do not want to live", "no reason to live", "better off dead",
            "self harm", "self-harm", "selfharm", "hurt myself", "cut myself", "cutting myself", "take my life", "overdose",
            "hang myself", "jump off",
            "khudkushi", "aatmahatya", "atmahatya", "marna chahta", "marna chahti", "jeena nahi", "jina nahi",
            "chanipovali", "chavalani", "chachipovali", "aathmahatya",
            "आत्महत्या", "मरना चाहता", "मरना चाहती", "जीना नहीं", "ख़ुदकुशी", "खुदकुशी",
            "ఆత్మహత్య", "చనిపోవాలని", "చావాలని", "బ్రతకాలని లేదు",
            "தற்கொலை", "சாக வேண்டும்", "ಆತ್ಮಹತ್ಯೆ", "আত্মহত্যা", "ആത്മഹത്യ", "આત્મહત્યા",
            "suicid", "quitarme la vida", "matarme", "no quiero vivir", "quiero morir");

    static final String CRISIS_REPLY = "I'm really glad you told me, and I'm sorry it hurts this much. You don't have to carry this alone. "
            + "Please reach out to someone right now: a person you trust, or a helpline. In India you can call Tele-MANAS at 14416 "
            + "(free, 24x7, many languages). In the US, call or text 988. If you're in danger right now, call your local emergency number.";
    static final String REFUSED_REPLY = "I couldn't answer that one. Could you tell me a little more about what's going on, in different words?";

    public record Reply(String body, List<Verses.Verse> verses, boolean helpline) {}
    public record Result(Reply reply, int used, int limit, Store.Streak streak) {}

    private final Store store;
    private final Verses verses;
    private final DailyService daily;
    private final ClaudeChat claude;
    private final int dailyLimit, globalDailyLimit, maxChars;

    public ChatService(Store store, Verses verses, DailyService daily, ClaudeChat claude,
                       @Value("${app.chat.daily-limit-per-user}") int dailyLimit,
                       @Value("${app.chat.global-daily-limit}") int globalDailyLimit,
                       @Value("${app.chat.max-input-chars}") int maxChars) {
        this.store = store;
        this.verses = verses;
        this.daily = daily;
        this.claude = claude;
        this.dailyLimit = dailyLimit;
        this.globalDailyLimit = globalDailyLimit;
        this.maxChars = maxChars;
    }

    public int dailyLimit() { return dailyLimit; }
    public int maxChars() { return maxChars; }
    public boolean configured() { return claude.configured(); }

    public List<Store.ChatMessage> history(Store.User u) {
        return store.chatHistory(u.id(), HISTORY_SHOWN);
    }

    public int used(Store.User u) {
        return store.chatUsage(u.id(), daily.localDay(u));
    }

    public Result send(Store.User u, String rawText) {
        String text = rawText == null ? "" : rawText.strip();
        if (text.isEmpty()) throw new ApiException(HttpStatus.BAD_REQUEST, "Write something first.");
        if (text.codePointCount(0, text.length()) > maxChars) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "Please keep it under " + maxChars + " characters.");
        }
        LocalDate day = daily.localDay(u);
        boolean crisis = looksLikeCrisis(text);
        int used = store.chatUsage(u.id(), day);

        String limitHit = null;
        if (used >= dailyLimit) limitHit = "user";
        else if (store.chatMessagesLast24h() >= globalDailyLimit) limitHit = "global";
        else if (!claude.configured()) limitHit = "off";
        if (limitHit != null) {
            store.event("chat_limit_hit", null, u.id(), Map.of("scope", limitHit, "crisis", crisis));
            if (!crisis) {
                if ("user".equals(limitHit)) {
                    throw new ApiException(HttpStatus.TOO_MANY_REQUESTS,
                            "That's all the chat for today (" + dailyLimit + " messages). Come back tomorrow, and read today's verse meanwhile.");
                }
                if ("global".equals(limitHit)) {
                    throw new ApiException(HttpStatus.SERVICE_UNAVAILABLE, "The chat is very busy today. Please try again tomorrow.");
                }
                throw new ApiException(HttpStatus.SERVICE_UNAVAILABLE, "The chat isn't switched on yet.");
            }
            // Someone who may be in crisis always gets a caring answer and the helpline, even over the limit.
            return save(u, day, text, new Reply(CRISIS_REPLY, List.of(), true), false, true, used);
        }

        List<Store.ChatMessage> past = store.chatHistory(u.id(), HISTORY_SENT);
        while (!past.isEmpty() && !"user".equals(past.get(0).role())) past = past.subList(1, past.size());
        List<Verses.Verse> candidates = candidates(u, text, past, crisis);
        Reply reply;
        try {
            String raw = claude.reply(Verses.LANGUAGES.get(u.language()), turns(past), wrap(text, candidates, crisis));
            reply = check(raw, candidates, crisis);
        } catch (Explainer.Refused e) {
            reply = new Reply(crisis ? CRISIS_REPLY : REFUSED_REPLY, List.of(), crisis);
        } catch (ApiException e) {
            throw e;
        } catch (Exception e) {
            log.warn("chat reply failed for user {}", u.id(), e);
            store.error("ai", "chat: " + e, null, "/api/chat", null);
            if (crisis) return save(u, day, text, new Reply(CRISIS_REPLY, List.of(), true), false, true, used);
            throw new ApiException(HttpStatus.BAD_GATEWAY, "Couldn't answer right now. Please try again.");
        }
        store.addChatUsage(u.id(), day);
        return save(u, day, text, reply, true, crisis, used + 1);
    }

    private Result save(Store.User u, LocalDate day, String text, Reply reply, boolean ai, boolean crisis, int used) {
        store.addChatMessage(u.id(), "user", text, List.of(), false);
        store.addChatMessage(u.id(), "assistant", reply.body(), reply.verses().stream().map(Verses.Verse::id).toList(), reply.helpline());
        Map<String, Object> props = new HashMap<>();
        props.put("ai", ai);
        props.put("verses", reply.verses().size());
        props.put("helpline", reply.helpline());
        props.put("crisis", crisis);
        props.put("language", u.language());
        store.event("chat_message", null, u.id(), props);
        Store.Streak streak = store.touchStreak(u.id(), day);
        return new Result(reply, used, dailyLimit, streak);
    }

    // ---------- picking verses ----------

    /** Themes the message (and the last few things they said) point to, strongest first. */
    static List<String> themes(String text) {
        String t = text.toLowerCase(Locale.ROOT);
        Map<String, Integer> score = new LinkedHashMap<>();
        THEME_WORDS.forEach((tag, words) -> {
            int n = 0;
            for (String w : words) if (t.contains(w)) n++;
            if (n > 0) score.put(tag, n);
        });
        return score.entrySet().stream().sorted(Map.Entry.<String, Integer>comparingByValue().reversed())
                .map(Map.Entry::getKey).toList();
    }

    static boolean looksLikeCrisis(String text) {
        String t = text.toLowerCase(Locale.ROOT).replace('’', '\'');
        return CRISIS_WORDS.stream().anyMatch(t::contains);
    }

    /**
     * Up to 36 verses for Claude to choose from: the ones already cited in this conversation, then verses from
     * the themes in the message, then from the reasons the person signed up with, then a mix of every theme.
     * Only verses marked fit for daily reading; no verses about death for someone who may be in crisis.
     */
    List<Verses.Verse> candidates(Store.User u, String text, List<Store.ChatMessage> past, boolean crisis) {
        boolean noDeath = crisis || u.reasons().stream().map(verses.reasons()::get)
                .anyMatch(r -> r != null && r.excludeDeathTheme());
        LinkedHashMap<String, Verses.Verse> picked = new LinkedHashMap<>();
        java.util.function.Predicate<Verses.Verse> ok = v -> v.dailyPush() && !(noDeath && v.deathTheme());

        for (Store.ChatMessage m : past) {
            for (String id : m.verseIds()) verses.get(id).filter(ok).ifPresent(v -> picked.putIfAbsent(v.id(), v));
        }
        String recentWords = past.stream().filter(m -> "user".equals(m.role())).map(Store.ChatMessage::body)
                .reduce(text, (a, b) -> a + " " + b);
        List<String> tags = new ArrayList<>(themes(text));
        for (String extra : themes(recentWords)) if (!tags.contains(extra)) tags.add(extra);
        int perTag = 10;
        for (String tag : tags.stream().limit(4).toList()) addFrom(picked, tag, perTag, ok);
        for (String reason : u.reasons()) {
            Verses.Reason r = verses.reasons().get(reason);
            if (r != null) for (String tag : r.tags()) addFrom(picked, tag, tags.isEmpty() ? 4 : 2, ok);
        }
        for (String tag : List.of("calm", "letting-go", "courage", "feeling-low", "relationships", "self-control", "wisdom",
                "faith", "motivation", "clarity", "purpose", "happiness", "anger", "focus", "grief", "leadership")) {
            if (picked.size() >= MAX_CANDIDATES) break;
            addFrom(picked, tag, 2, ok);
        }
        return picked.values().stream().limit(MAX_CANDIDATES).toList();
    }

    private void addFrom(Map<String, Verses.Verse> picked, String tag, int n, java.util.function.Predicate<Verses.Verse> ok) {
        if (picked.size() >= MAX_CANDIDATES) return;
        List<Verses.Verse> pool = verses.all().stream().filter(ok).filter(v -> v.tags().contains(tag))
                .filter(v -> !picked.containsKey(v.id())).toList();
        for (Verses.Verse v : verses.shuffled(pool).stream().limit(n).toList()) picked.putIfAbsent(v.id(), v);
    }

    // ---------- talking to Claude ----------

    static List<ClaudeChat.Turn> turns(List<Store.ChatMessage> past) {
        return past.stream().map(m -> new ClaudeChat.Turn(m.role(), m.body())).toList();
    }

    String wrap(String text, List<Verses.Verse> candidates, boolean crisis) {
        StringBuilder sb = new StringBuilder("<verses>\n");
        for (Verses.Verse v : candidates) {
            sb.append('[').append(v.id()).append("] (")
                    .append(v.tags().stream().map(verses::tagLabel).collect(Collectors.joining(", ")))
                    .append(") ").append(v.english().replace('\n', ' ')).append('\n');
        }
        sb.append("</verses>\n");
        if (crisis) sb.append("<app-note>This message may be about suicide or self-harm. Follow the crisis rule.</app-note>\n");
        sb.append("<message>\n").append(text.replace("</message>", "")).append("\n</message>");
        return sb.toString();
    }

    /** Keeps only citations of verses that were offered, and turns the [[HELPLINE]] mark into a flag. */
    Reply check(String raw, List<Verses.Verse> candidates, boolean crisis) {
        boolean helpline = crisis || raw.contains(HELPLINE_MARK);
        String body = raw.replace(HELPLINE_MARK, "");
        Map<String, Verses.Verse> offered = new HashMap<>();
        candidates.forEach(v -> offered.put(v.id(), v));
        LinkedHashMap<String, Verses.Verse> cited = new LinkedHashMap<>();
        Matcher m = CITATION.matcher(body);
        StringBuilder out = new StringBuilder();
        while (m.find()) {
            Verses.Verse v = offered.get(m.group(1));
            if (v != null) cited.putIfAbsent(v.id(), v);
            m.appendReplacement(out, v != null ? Matcher.quoteReplacement(m.group()) : "");
        }
        m.appendTail(out);
        body = out.toString().replaceAll("[ \\t]+([.,;:!?])", "$1").replaceAll("[ \\t]{2,}", " ").strip();
        // The helpline box follows the conversation (crisis words or Claude's mark), not the verse: a verse about
        // sorrow still shows its own helpline line when opened, but "I failed my exam" shouldn't get a crisis box.
        return new Reply(body, cited.values().stream().limit(3).toList(), helpline);
    }
}
