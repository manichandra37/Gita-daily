package app.gitadaily;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.sql.Array;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.util.*;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

/** All database access, in plain SQL with JdbcTemplate. */
@Repository
public class Store {
    private static final Logger log = LoggerFactory.getLogger(Store.class);

    public record User(String id, String tokenHash, List<String> reasons, String language, LocalTime notifyTime,
                       String timezone, String source, LocalDate lastPushDay, Instant createdAt) {}

    private final JdbcTemplate jdbc;
    private final ObjectMapper mapper;

    public Store(JdbcTemplate jdbc, ObjectMapper mapper) {
        this.jdbc = jdbc;
        this.mapper = mapper;
    }

    private static final RowMapper<User> USER = (ResultSet rs, int i) -> new User(
            rs.getString("id"),
            rs.getString("token_hash"),
            toList(rs.getArray("reasons")),
            rs.getString("language"),
            rs.getObject("notify_time", LocalTime.class),
            rs.getString("timezone"),
            rs.getString("source"),
            rs.getObject("last_push_day", LocalDate.class),
            rs.getTimestamp("created_at").toInstant());

    private static List<String> toList(Array a) throws SQLException {
        return a == null ? List.of() : List.of((String[]) a.getArray());
    }

    // ---------- users ----------

    public void createUser(String id, String tokenHash, List<String> reasons, String language, LocalTime notifyTime,
                           String timezone, String source) {
        jdbc.update("""
                INSERT INTO app_user (id, token_hash, reasons, language, notify_time, timezone, source)
                VALUES (?, ?, string_to_array(?, ','), ?, ?, ?, ?)""",
                id, tokenHash, String.join(",", reasons), language, notifyTime, timezone, source);
    }

    public Optional<User> findUser(String id) {
        return jdbc.query("SELECT * FROM app_user WHERE id = ?", USER, id).stream().findFirst();
    }

    public void updateUser(String id, List<String> reasons, String language, LocalTime notifyTime, String timezone, boolean resetPush) {
        jdbc.update("UPDATE app_user SET reasons = string_to_array(?, ','), language = ?, notify_time = ?, timezone = ?"
                        + (resetPush ? ", last_push_day = NULL" : "") + " WHERE id = ?",
                String.join(",", reasons), language, notifyTime, timezone, id);
    }

    @Transactional
    public void deleteUser(String id) {
        jdbc.update("UPDATE event SET user_id = NULL WHERE user_id = ?", id);
        jdbc.update("DELETE FROM app_user WHERE id = ?", id); // cascades to pushes, daily verses, usage
    }

    // ---------- daily verse ----------

    public Optional<String> dailyVerse(String userId, LocalDate day) {
        return jdbc.queryForList("SELECT verse_id FROM daily_verse WHERE user_id = ? AND day = ?", String.class, userId, day)
                .stream().findFirst();
    }

    public Set<String> seenVerses(String userId) {
        return new HashSet<>(jdbc.queryForList("SELECT verse_id FROM daily_verse WHERE user_id = ?", String.class, userId));
    }

    public void insertDailyVerse(String userId, LocalDate day, String verseId) {
        jdbc.update("INSERT INTO daily_verse (user_id, day, verse_id) VALUES (?, ?, ?) ON CONFLICT DO NOTHING", userId, day, verseId);
    }

    public void markOpened(String userId, LocalDate day) {
        jdbc.update("UPDATE daily_verse SET opened_at = COALESCE(opened_at, now()) WHERE user_id = ? AND day = ?", userId, day);
    }

    // ---------- push ----------

    public void savePush(String endpoint, String userId) {
        jdbc.update("""
                INSERT INTO push_subscription (endpoint, user_id) VALUES (?, ?)
                ON CONFLICT (endpoint) DO UPDATE SET user_id = EXCLUDED.user_id""", endpoint, userId);
    }

    public void deletePushes(String userId) {
        jdbc.update("DELETE FROM push_subscription WHERE user_id = ?", userId);
    }

    public void deletePushEndpoint(String endpoint) {
        jdbc.update("DELETE FROM push_subscription WHERE endpoint = ?", endpoint);
    }

    public Optional<User> userByEndpoint(String endpoint) {
        return jdbc.query("SELECT u.* FROM app_user u JOIN push_subscription p ON p.user_id = u.id WHERE p.endpoint = ?", USER, endpoint)
                .stream().findFirst();
    }

    /** Users with at least one push subscription who haven't had today's push (checked again per time zone). */
    public Map<User, List<String>> pushCandidates() {
        Map<String, User> users = new LinkedHashMap<>();
        Map<User, List<String>> out = new LinkedHashMap<>();
        jdbc.query("""
                SELECT u.*, p.endpoint FROM app_user u JOIN push_subscription p ON p.user_id = u.id
                WHERE u.last_push_day IS NULL OR u.last_push_day < (now() AT TIME ZONE 'UTC')::date + 1
                ORDER BY u.id""", rs -> {
            User u = users.computeIfAbsent(rs.getString("id"), k -> {
                try { return USER.mapRow(rs, 0); } catch (SQLException e) { throw new RuntimeException(e); }
            });
            out.computeIfAbsent(u, k -> new ArrayList<>()).add(rs.getString("endpoint"));
        });
        return out;
    }

    public void setLastPushDay(String userId, LocalDate day) {
        jdbc.update("UPDATE app_user SET last_push_day = ? WHERE id = ?", day, userId);
    }

    // ---------- explanations + AI budget ----------

    public Optional<String> explanation(String verseId, String language) {
        return jdbc.queryForList("SELECT body FROM explanation WHERE verse_id = ? AND language = ?", String.class, verseId, language)
                .stream().findFirst();
    }

    public void saveExplanation(String verseId, String language, String body, String model) {
        jdbc.update("INSERT INTO explanation (verse_id, language, body, model) VALUES (?, ?, ?, ?) ON CONFLICT DO NOTHING",
                verseId, language, body, model);
    }

    public int aiUsage(String userId, LocalDate day) {
        return jdbc.queryForList("SELECT count FROM ai_usage WHERE user_id = ? AND day = ?", Integer.class, userId, day)
                .stream().findFirst().orElse(0);
    }

    public void addAiUsage(String userId, LocalDate day) {
        jdbc.update("""
                INSERT INTO ai_usage (user_id, day, count) VALUES (?, ?, 1)
                ON CONFLICT (user_id, day) DO UPDATE SET count = ai_usage.count + 1""", userId, day);
    }

    // ---------- streak ----------

    /** current = days in a row up to today (0 if they missed a day), best = longest ever, broken = the streak they just lost. */
    public record Streak(int current, int best, int broken) {}

    /** The streak as it stands on this local day, without counting today as active. */
    public Streak streak(String userId, LocalDate day) {
        return jdbc.query("SELECT streak_days, best_streak, last_active_day FROM app_user WHERE id = ?", rs -> {
            if (!rs.next()) return new Streak(0, 0, 0);
            LocalDate last = rs.getObject("last_active_day", LocalDate.class);
            int days = rs.getInt("streak_days");
            boolean alive = last != null && !last.isBefore(day.minusDays(1));
            return new Streak(alive ? days : 0, rs.getInt("best_streak"), 0);
        }, userId);
    }

    /** Counts this local day as active (opened today's verse or chatted) and returns the new streak. */
    public Streak touchStreak(String userId, LocalDate day) {
        return jdbc.query("SELECT streak_days, best_streak, last_active_day FROM app_user WHERE id = ?", rs -> {
            if (!rs.next()) return new Streak(0, 0, 0);
            LocalDate last = rs.getObject("last_active_day", LocalDate.class);
            int days = rs.getInt("streak_days"), best = rs.getInt("best_streak");
            if (last != null && !last.isBefore(day)) {
                // Already counted today (or the clock moved back after a time zone change): nothing to do.
                return new Streak(days, best, 0);
            }
            int broken = 0;
            if (last != null && last.equals(day.minusDays(1))) {
                days++;
            } else {
                if (days > 1) broken = days; // missed a day: start again gently
                days = 1;
            }
            best = Math.max(best, days);
            jdbc.update("UPDATE app_user SET streak_days = ?, best_streak = ?, last_active_day = ? WHERE id = ?", days, best, day, userId);
            return new Streak(days, best, broken);
        }, userId);
    }

    // ---------- chat ----------

    public record ChatMessage(long id, String role, String body, List<String> verseIds, boolean helpline, Instant createdAt) {}

    private static final RowMapper<ChatMessage> CHAT = (rs, i) -> new ChatMessage(
            rs.getLong("id"), rs.getString("role"), rs.getString("body"), toList(rs.getArray("verse_ids")),
            rs.getBoolean("helpline"), rs.getTimestamp("created_at").toInstant());

    /** The last n messages, oldest first. */
    public List<ChatMessage> chatHistory(String userId, int n) {
        List<ChatMessage> newestFirst = jdbc.query(
                "SELECT * FROM chat_message WHERE user_id = ? ORDER BY id DESC LIMIT ?", CHAT, userId, n);
        List<ChatMessage> out = new ArrayList<>(newestFirst);
        Collections.reverse(out);
        return out;
    }

    public void addChatMessage(String userId, String role, String body, List<String> verseIds, boolean helpline) {
        jdbc.update("INSERT INTO chat_message (user_id, role, body, verse_ids, helpline) VALUES (?, ?, ?, COALESCE(string_to_array(?, ','), '{}'), ?)",
                userId, role, body, verseIds.isEmpty() ? null : String.join(",", verseIds), helpline);
    }

    public void clearChat(String userId) {
        jdbc.update("DELETE FROM chat_message WHERE user_id = ?", userId);
    }

    public int chatUsage(String userId, LocalDate day) {
        return jdbc.queryForList("SELECT count FROM chat_usage WHERE user_id = ? AND day = ?", Integer.class, userId, day)
                .stream().findFirst().orElse(0);
    }

    public void addChatUsage(String userId, LocalDate day) {
        jdbc.update("""
                INSERT INTO chat_usage (user_id, day, count) VALUES (?, ?, 1)
                ON CONFLICT (user_id, day) DO UPDATE SET count = chat_usage.count + 1""", userId, day);
    }

    /** Chat messages answered by the AI in the last 24 hours, across everyone (the global cost cap). */
    public int chatMessagesLast24h() {
        Integer n = jdbc.queryForObject(
                "SELECT count(*) FROM event WHERE name = 'chat_message' AND created_at > now() - interval '24 hours' AND (props->>'ai')::boolean",
                Integer.class);
        return n == null ? 0 : n;
    }

    // ---------- analytics + errors ----------

    public void event(String name, String anonId, String userId, Map<String, ?> props) {
        try {
            String json = props == null ? null : mapper.writeValueAsString(props);
            if (json != null && json.length() > 1000) json = null;
            jdbc.update("INSERT INTO event (name, anon_id, user_id, props) VALUES (?, ?, ?, ?::jsonb)", name, anonId, userId, json);
        } catch (Exception e) {
            log.warn("could not record event {}", name, e);
        }
    }

    public void error(String source, String message, String stack, String url, String userAgent) {
        try {
            jdbc.update("INSERT INTO error_report (source, message, stack, url, user_agent) VALUES (?, ?, ?, ?, ?)",
                    source, cut(message, 1000), cut(stack, 4000), cut(url, 300), cut(userAgent, 300));
        } catch (Exception e) {
            log.warn("could not record error", e);
        }
    }

    static String cut(String s, int n) {
        return s == null ? null : s.length() > n ? s.substring(0, n) : s;
    }

    public JdbcTemplate jdbc() { return jdbc; }

    public static Instant toInstant(Timestamp t) { return t == null ? null : t.toInstant(); }
}
