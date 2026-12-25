package app.gitadaily;

import java.time.*;
import java.util.*;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

/** Picks each user's verse of the day and sends the daily "read for 1 minute" push. */
@Service
public class DailyService {
    private static final Logger log = LoggerFactory.getLogger(DailyService.class);

    private final Store store;
    private final Verses verses;
    private final PushService push;
    private final boolean schedulerEnabled;
    private final Clock clock;

    public DailyService(Store store, Verses verses, PushService push,
                        @Value("${app.push.scheduler-enabled}") boolean schedulerEnabled, Optional<Clock> clock) {
        this.store = store;
        this.verses = verses;
        this.push = push;
        this.schedulerEnabled = schedulerEnabled;
        this.clock = clock.orElse(Clock.systemUTC());
    }

    public ZonedDateTime localNow(Store.User u) {
        return ZonedDateTime.now(clock.withZone(ZoneId.of(u.timezone())));
    }

    public LocalDate localDay(Store.User u) { return localNow(u).toLocalDate(); }

    /** Today's verse for this user, choosing and saving one if needed. */
    public Verses.Verse today(Store.User u, LocalDate day) {
        Optional<String> existing = store.dailyVerse(u.id(), day);
        if (existing.isPresent()) return verses.get(existing.get()).orElseThrow();
        List<Verses.Verse> candidates = verses.pool(u.reasons());
        Set<String> seen = store.seenVerses(u.id());
        List<Verses.Verse> fresh = candidates.stream().filter(v -> !seen.contains(v.id())).toList();
        if (fresh.isEmpty()) fresh = candidates; // whole pool used: start over
        store.insertDailyVerse(u.id(), day, verses.pickRandom(fresh).id());
        return verses.get(store.dailyVerse(u.id(), day).orElseThrow()).orElseThrow();
    }

    public record PushRun(int checked, int due, int sent, int failed, int gone) {}

    @Scheduled(cron = "0 */15 * * * *")
    public void scheduled() {
        if (schedulerEnabled) runDailyPush();
    }

    /** Sends the push to everyone whose chosen time came in the last hour and who hasn't had it today. */
    public synchronized PushRun runDailyPush() {
        int checked = 0, due = 0, sent = 0, failed = 0, gone = 0;
        if (!push.configured()) {
            log.warn("daily push skipped: VAPID keys not set");
            return new PushRun(0, 0, 0, 0, 0);
        }
        for (var entry : store.pushCandidates().entrySet()) {
            Store.User u = entry.getKey();
            checked++;
            ZonedDateTime now;
            try {
                now = localNow(u);
            } catch (DateTimeException e) {
                continue;
            }
            LocalDate day = now.toLocalDate();
            if (day.equals(u.lastPushDay())) continue;
            long minutesLate = Duration.between(u.notifyTime(), now.toLocalTime()).toMinutes();
            if (minutesLate < 0 || minutesLate >= 60) continue; // missed by an hour or more: wait for tomorrow
            due++;
            today(u, day);
            boolean anySent = false, allGone = true;
            for (String endpoint : entry.getValue()) {
                try {
                    if (push.sendTickle(endpoint) == PushService.Result.GONE) {
                        gone++;
                        store.deletePushEndpoint(endpoint);
                    } else {
                        sent++;
                        anySent = true;
                        allGone = false;
                        store.event("push_sent", null, u.id(), null);
                    }
                } catch (Exception e) {
                    failed++;
                    allGone = false;
                    store.event("push_failed", null, u.id(), null);
                    store.error("push", e.toString(), null, URI(endpoint), null);
                    log.warn("push failed for user {}", u.id(), e);
                }
            }
            if (anySent || allGone) store.setLastPushDay(u.id(), day);
        }
        PushRun run = new PushRun(checked, due, sent, failed, gone);
        log.info("daily push: {}", run);
        return run;
    }

    private static String URI(String endpoint) {
        try {
            var u = java.net.URI.create(endpoint);
            return u.getScheme() + "://" + u.getHost();
        } catch (Exception e) {
            return null;
        }
    }
}
