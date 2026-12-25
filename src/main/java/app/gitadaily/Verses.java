package app.gitadaily;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.io.InputStream;
import java.security.SecureRandom;
import java.util.*;
import org.springframework.core.io.ClassPathResource;
import org.springframework.stereotype.Component;

/** All 701 verses and the signup-reason → tag map, loaded once from verses.json. */
@Component
public class Verses {

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record Verse(
            String id, int chapter, int verse, String sanskrit, String transliteration, String english,
            List<String> tags,
            @JsonProperty("daily_push") boolean dailyPush,
            @JsonProperty("show_helpline") boolean showHelpline,
            @JsonProperty("death_theme") boolean deathTheme) {}

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record Reason(
            String label, List<String> tags,
            @JsonProperty("show_helpline") boolean showHelpline,
            @JsonProperty("exclude_death_theme") boolean excludeDeathTheme) {}

    @JsonIgnoreProperties(ignoreUnknown = true)
    record Meta(
            @JsonProperty("signup_reasons") LinkedHashMap<String, Reason> signupReasons,
            Map<String, String> tags,
            @JsonProperty("chapter_titles") Map<String, String> chapterTitles) {}

    @JsonIgnoreProperties(ignoreUnknown = true)
    record Data(Meta meta, List<Verse> verses) {}

    public static final String HELPLINE =
            "Going through a lot? Talk to someone now. India: Tele-MANAS 14416 (free, 24x7, many languages). US: call or text 988.";

    /** Languages offered for explanations, code → English name (used in the AI prompt). */
    public static final Map<String, String> LANGUAGES = new LinkedHashMap<>();
    static {
        LANGUAGES.put("en", "English");
        LANGUAGES.put("te", "Telugu");
        LANGUAGES.put("hi", "Hindi");
        LANGUAGES.put("ta", "Tamil");
        LANGUAGES.put("kn", "Kannada");
        LANGUAGES.put("mr", "Marathi");
        LANGUAGES.put("bn", "Bengali");
        LANGUAGES.put("ml", "Malayalam");
        LANGUAGES.put("gu", "Gujarati");
        LANGUAGES.put("es", "Spanish");
    }

    private final List<Verse> all;
    private final Map<String, Verse> byId = new HashMap<>();
    private final LinkedHashMap<String, Reason> reasons;
    private final Map<String, String> tagLabels;
    private final Map<String, String> chapterTitles;
    private final SecureRandom random = new SecureRandom();

    public Verses(ObjectMapper mapper) throws IOException {
        try (InputStream in = new ClassPathResource("verses.json").getInputStream()) {
            Data data = mapper.readValue(in, Data.class);
            this.all = List.copyOf(data.verses());
            this.reasons = data.meta().signupReasons();
            this.tagLabels = data.meta().tags();
            this.chapterTitles = data.meta().chapterTitles();
        }
        all.forEach(v -> byId.put(v.id(), v));
    }

    public List<Verse> all() { return all; }
    public Optional<Verse> get(String id) { return Optional.ofNullable(byId.get(id)); }
    public Map<String, Reason> reasons() { return reasons; }
    public String tagLabel(String tag) { return tagLabels.getOrDefault(tag, tag); }
    public String chapterTitle(int chapter) { return chapterTitles.get(String.valueOf(chapter)); }

    /** Verses that may be sent as a daily verse to someone who picked these reasons. */
    public List<Verse> pool(Collection<String> reasonKeys) {
        Set<String> tags = new HashSet<>();
        boolean excludeDeath = false;
        for (String key : reasonKeys) {
            Reason r = reasons.get(key);
            if (r == null) continue;
            tags.addAll(r.tags());
            excludeDeath |= r.excludeDeathTheme();
        }
        if (tags.isEmpty()) tags.addAll(reasons.get("spiritual").tags());
        final boolean noDeath = excludeDeath;
        return all.stream()
                .filter(Verse::dailyPush)
                .filter(v -> v.tags().stream().anyMatch(tags::contains))
                .filter(v -> !(noDeath && v.deathTheme()))
                .toList();
    }

    public <T> T pickRandom(List<T> list) {
        return list.get(random.nextInt(list.size()));
    }

    public <T> List<T> shuffled(List<T> list) {
        List<T> copy = new ArrayList<>(list);
        Collections.shuffle(copy, random);
        return copy;
    }
}
