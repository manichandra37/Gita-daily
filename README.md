# Gita Daily

A Progressive Web App: one Bhagavad Gita verse a day, picked for why the reader is here, with a simple explanation in their language from Claude. Java 21 + Spring Boot 3 + PostgreSQL. The front end is plain HTML/JS in `src/main/resources/static`, served by Spring Boot, so there is no Node build.

It is not therapy and never says it is. Verses about grief or low mood show the helpline line (India: Tele-MANAS 14416, US: 988).

## What's inside

| Part | Where |
|---|---|
| REST API | `ApiController` (signup, today, feed, explain, push, events, errors) |
| Daily verse pick + daily push job | `DailyService` (runs every 15 min inside the app, and on `POST /api/cron/push`) |
| Web Push (VAPID, no Firebase) | `PushService`, `static/sw.js` |
| Claude explanations, cached per verse + language | `ClaudeExplainer` (model `claude-opus-5-5`, low effort, server-side fallback on refusal) |
| Crash reports + analytics | `event` and `error_report` tables, `GET /api/admin/stats`, page at `/admin` |
| Database schema | `src/main/resources/db/migration/V1__init.sql` (Flyway runs it on start) |
| Verses (701, tagged) | `src/main/resources/verses.json` |

## Run it on your laptop

```bash
docker compose up --build          # Postgres + the app on http://localhost:8080
```

Or with your own Postgres: `mvn spring-boot:run` (expects database `gita`, user/password `gita` on localhost, or set `DATABASE_URL`).

Tests (need a Postgres database called `gita_test` on localhost, user `gita`, password `gita`):

```bash
mvn test
```

## Settings (environment variables)

| Name | What | Where it comes from |
|---|---|---|
| `DATABASE_URL` | `postgres://...` connection string | Neon dashboard, Connection string |
| `ANTHROPIC_API_KEY` | Claude API key, server only, never in the web page | console.anthropic.com, API keys |
| `VAPID_PUBLIC_KEY`, `VAPID_PRIVATE_KEY` | Web Push keys | make once: `mvn -q package -DskipTests && java -cp target/classes app.gitadaily.PushService` |
| `VAPID_SUBJECT` | `mailto:` + an email you read | you |
| `ADMIN_KEY` | opens `/admin` and `/api/admin/stats` | any long random text (Render can generate it) |
| `CRON_SECRET` | lets the GitHub Action run the push job | any long random text, same value in Render and GitHub |
| `AI_DAILY_LIMIT_PER_USER` | new explanations per person per day (cached ones are free), default 20 | optional |

## Deploy (free: Render + Neon + GitHub Actions)

1. **Neon** (neon.tech): create a project, copy the connection string.
2. **Anthropic Console**: create an API key and add a small credit balance. Every explanation is generated once per verse and language, then served from the database.
3. Make the VAPID keys with the command above. Keep the private key secret.
4. **GitHub**: create a repository and push this folder.
5. **Render**: New > Blueprint > pick the repository. Paste `DATABASE_URL`, `ANTHROPIC_API_KEY`, both VAPID keys and `VAPID_SUBJECT` when asked. Render deploys it and gives you a `https://...onrender.com` address.
6. **GitHub** repository > Settings > Secrets and variables > Actions: add `APP_URL` (the Render address) and `CRON_SECRET` (copy it from Render's Environment tab).

After that, every deploy is one command:

```bash
git push
```

Render's free server sleeps after 15 minutes without visits, and the first visit after that takes about a minute. The GitHub Action wakes it every 30 minutes for the reminders. To remove the wait, move to Render's paid Starter plan; nothing in the code changes.

## Daily crash and usage check

`GET /api/admin/stats?days=1` with header `Authorization: Bearer <ADMIN_KEY>` returns JSON with:

- `totals`: users, new users, users with reminders on, cached explanations, errors
- `events`: count and distinct people per event name
- `visitsBySource`: visits by `?ref=` (for example `?ref=instagram` on your bio link)
- `signupsByReason`, `usersByLanguage`, `dailyVerse` (chosen vs opened per day)
- `errorsByDay`, `recentErrors` (crashes in the server, the page and the service worker)

Event names: `visit` (props.ref), `signup_start`, `signup`, `verse_open`, `verse_view`, `explain_tap`, `explain_shown`, `push_enabled`, `push_denied`, `push_open`, `push_sent`, `push_failed`, `install_prompt_shown`, `install_accepted`, `app_installed`, `helpline_click`, `share_click`, `link_click`, `settings_saved`, `account_deleted`.

Use `https://<your-app>/?ref=instagram` as the Instagram bio link so those visits are counted.
