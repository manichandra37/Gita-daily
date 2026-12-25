package app.gitadaily;

import java.util.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.*;

/** Crash and usage numbers for the owner (Bearer ADMIN_KEY), and the push job trigger for the cron. */
@RestController
@RequestMapping("/api")
public class AdminController {
    private final JdbcTemplate jdbc;
    private final DailyService daily;
    private final String adminKey;
    private final String cronSecret;

    public AdminController(Store store, DailyService daily,
                           @Value("${app.admin-key}") String adminKey, @Value("${app.cron-secret}") String cronSecret) {
        this.jdbc = store.jdbc();
        this.daily = daily;
        this.adminKey = adminKey;
        this.cronSecret = cronSecret;
    }

    @PostMapping("/cron/push")
    public DailyService.PushRun cronPush(@RequestHeader(value = "X-Cron-Secret", required = false) String secret) {
        if (!Auth.secretMatches(cronSecret, secret)) throw new ApiException(HttpStatus.FORBIDDEN, "forbidden");
        return daily.runDailyPush();
    }

    @GetMapping("/admin/stats")
    public Map<String, Object> stats(@RequestHeader(value = "Authorization", required = false) String authz,
                                     @RequestParam(defaultValue = "7") int days) {
        String given = authz != null && authz.startsWith("Bearer ") ? authz.substring(7).trim() : null;
        if (!Auth.secretMatches(adminKey, given)) throw new ApiException(HttpStatus.UNAUTHORIZED, "admin key needed");
        days = Math.max(1, Math.min(days, 90));
        String since = "now() - make_interval(days => " + days + ")";
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("days", days);
        out.put("generatedAt", new Date().toInstant().toString());
        out.put("totals", jdbc.queryForMap("""
                SELECT (SELECT count(*) FROM app_user) AS users,
                       (SELECT count(*) FROM app_user WHERE created_at > %s) AS new_users,
                       (SELECT count(DISTINCT user_id) FROM push_subscription) AS users_with_push,
                       (SELECT count(*) FROM explanation) AS cached_explanations,
                       (SELECT count(*) FROM error_report WHERE created_at > %s) AS errors""".formatted(since, since)));
        out.put("events", jdbc.queryForList(
                "SELECT name, count(*) AS count, count(DISTINCT coalesce(user_id, anon_id)) AS people FROM event WHERE created_at > "
                        + since + " GROUP BY name ORDER BY count DESC"));
        out.put("eventsByDay", jdbc.queryForList(
                "SELECT created_at::date::text AS day, name, count(*) AS count FROM event WHERE created_at > "
                        + since + " GROUP BY 1, 2 ORDER BY 1, 2"));
        out.put("signupsByReason", jdbc.queryForList(
                // From the signup events, so people who later deleted their account still count.
                "SELECT r AS reason, count(*) AS count FROM event, jsonb_array_elements_text(props->'reasons') AS r "
                        + "WHERE name = 'signup' AND created_at > " + since + " GROUP BY r ORDER BY count DESC"));
        out.put("visitsBySource", jdbc.queryForList(
                "SELECT coalesce(props->>'ref', 'direct') AS source, count(*) AS visits, count(DISTINCT anon_id) AS people "
                        + "FROM event WHERE name = 'visit' AND created_at > " + since + " GROUP BY 1 ORDER BY visits DESC"));
        out.put("usersByLanguage", jdbc.queryForList(
                "SELECT language, count(*) AS count FROM app_user GROUP BY language ORDER BY count DESC"));
        out.put("dailyVerse", jdbc.queryForList(
                "SELECT day::text AS day, count(*) AS chosen, count(opened_at) AS opened FROM daily_verse WHERE day > ("
                        + since + ")::date GROUP BY day ORDER BY day"));
        out.put("errorsByDay", jdbc.queryForList(
                "SELECT created_at::date::text AS day, source, count(*) AS count FROM error_report WHERE created_at > "
                        + since + " GROUP BY 1, 2 ORDER BY 1, 2"));
        out.put("recentErrors", jdbc.queryForList(
                "SELECT created_at::text AS at, source, message, url, user_agent FROM error_report ORDER BY id DESC LIMIT 20"));
        return out;
    }
}
