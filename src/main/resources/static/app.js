// Gita Daily front end. Plain JavaScript, no build step: Spring Boot serves this file as is.
"use strict";

// ---------- small helpers ----------

const NATIVE = {
  en: "English", te: "తెలుగు", hi: "हिन्दी", ta: "தமிழ்", kn: "ಕನ್ನಡ",
  mr: "मराठी", bn: "বাংলা", ml: "മലയാളം", gu: "ગુજરાતી", es: "Español",
};
const $app = document.getElementById("app");
const esc = (s) => String(s ?? "").replace(/[&<>"']/g, (c) => ({ "&": "&amp;", "<": "&lt;", ">": "&gt;", '"': "&quot;", "'": "&#39;" })[c]);

function h(html) {
  const t = document.createElement("template");
  t.innerHTML = html.trim();
  return t.content.firstElementChild;
}
function show(el) {
  $app.replaceChildren(el);
  window.scrollTo(0, 0);
}

const TOKEN_KEY = "gita.token";
const getToken = () => localStorage.getItem(TOKEN_KEY);
const setToken = (t) => (t ? localStorage.setItem(TOKEN_KEY, t) : localStorage.removeItem(TOKEN_KEY));

class ApiError extends Error {
  constructor(status, message) { super(message); this.status = status; }
}

async function api(path, { method = "GET", json } = {}) {
  const headers = {};
  const token = getToken();
  if (token) headers.authorization = "Bearer " + token;
  if (json !== undefined) headers["content-type"] = "application/json";
  const res = await fetch(path, { method, headers, body: json === undefined ? undefined : JSON.stringify(json) });
  const data = res.status === 204 ? {} : await res.json().catch(() => ({}));
  if (!res.ok) throw new ApiError(res.status, data.error || "Request failed (" + res.status + ")");
  return data;
}

// ---------- analytics (first-party, no cookies) ----------

function anonId() {
  let id = localStorage.getItem("gita.anon");
  if (!id) {
    id = (crypto.randomUUID ? crypto.randomUUID() : String(Math.random()).slice(2) + Date.now());
    localStorage.setItem("gita.anon", id);
  }
  return id;
}

/** Where this visitor came from: ?ref=instagram, ?utm_source=..., or the referring site. */
function captureSource() {
  const p = new URLSearchParams(location.search);
  let ref = p.get("ref") || p.get("utm_source") || p.get("from");
  if (!ref && document.referrer) {
    try {
      const host = new URL(document.referrer).hostname;
      if (host !== location.hostname) ref = host.replace(/^www\./, "");
    } catch (e) { /* ignore */ }
  }
  ref = (ref || "direct").slice(0, 60);
  if (!localStorage.getItem("gita.source")) localStorage.setItem("gita.source", ref);
  return ref;
}

function track(name, props) {
  try {
    const token = getToken();
    fetch("/api/events", {
      method: "POST",
      keepalive: true,
      headers: Object.assign({ "content-type": "application/json" }, token ? { authorization: "Bearer " + token } : {}),
      body: JSON.stringify({ name, anonId: anonId(), props: props || {} }),
    }).catch(() => {});
  } catch (e) { /* never break the app for analytics */ }
}

// ---------- crash reporting ----------

let reported = 0;
function reportError(e, where) {
  if (reported++ >= 5) return; // don't flood from a loop
  const err = e instanceof Error ? e : new Error(String(e && e.message || e));
  fetch("/api/errors", {
    method: "POST",
    keepalive: true,
    headers: { "content-type": "application/json" },
    body: JSON.stringify({ message: (where ? where + ": " : "") + err.message, stack: err.stack, url: location.pathname }),
  }).catch(() => {});
}
window.addEventListener("error", (ev) => reportError(ev.error || ev.message, "window"));
window.addEventListener("unhandledrejection", (ev) => reportError(ev.reason, "promise"));

// ---------- install prompt (Android Chrome) ----------

let deferredInstall = null;
window.addEventListener("beforeinstallprompt", (e) => {
  e.preventDefault();
  deferredInstall = e;
  track("install_prompt_shown");
  document.querySelectorAll("[data-install]").forEach((b) => (b.hidden = false));
});
window.addEventListener("appinstalled", () => {
  deferredInstall = null;
  track("app_installed");
  document.querySelectorAll("[data-install]").forEach((b) => (b.hidden = true));
});
function installButton(label, cls) {
  const b = h(`<button class="${cls}" data-install ${deferredInstall ? "" : "hidden"}>${esc(label)}</button>`);
  b.onclick = async () => {
    if (!deferredInstall) return;
    deferredInstall.prompt();
    const choice = await deferredInstall.userChoice;
    if (choice && choice.outcome === "accepted") track("install_accepted");
    deferredInstall = null;
    document.querySelectorAll("[data-install]").forEach((x) => (x.hidden = true));
  };
  return b;
}

// ---------- push ----------

const pushSupported = () => "serviceWorker" in navigator && "PushManager" in window && "Notification" in window;

function urlBase64ToUint8Array(base64) {
  const padding = "=".repeat((4 - (base64.length % 4)) % 4);
  const raw = atob((base64 + padding).replace(/-/g, "+").replace(/_/g, "/"));
  return Uint8Array.from(raw, (c) => c.charCodeAt(0));
}

/** Asks permission, subscribes and saves the subscription. True when the reminder is on. */
async function enablePush() {
  if (!pushSupported() || !config.vapidPublicKey) return false;
  const permission = await Notification.requestPermission();
  if (permission !== "granted") {
    track("push_denied", { permission });
    return false;
  }
  const reg = await navigator.serviceWorker.ready;
  let sub = await reg.pushManager.getSubscription();
  if (!sub) sub = await reg.pushManager.subscribe({ userVisibleOnly: true, applicationServerKey: urlBase64ToUint8Array(config.vapidPublicKey) });
  await api("/api/me/push", { method: "PUT", json: { endpoint: sub.endpoint } });
  track("push_enabled");
  return true;
}

async function disablePush() {
  if (pushSupported()) {
    const reg = await navigator.serviceWorker.getRegistration();
    const sub = reg && (await reg.pushManager.getSubscription());
    if (sub) await sub.unsubscribe();
  }
  await api("/api/me/push", { method: "DELETE" });
}

async function pushIsOn() {
  if (!pushSupported() || Notification.permission !== "granted") return false;
  const reg = await navigator.serviceWorker.getRegistration();
  return !!(reg && (await reg.pushManager.getSubscription()));
}

// ---------- app state ----------

let config = null;
let user = null;
const sharedId = (location.pathname.match(/^\/v\/(\d{1,2}\.\d{1,3})$/) || [])[1] || null;

function langOf(code) { return NATIVE[code] || config.languages[code] || code; }
function timeZone() {
  try { return Intl.DateTimeFormat().resolvedOptions().timeZone || "Asia/Kolkata"; } catch (e) { return "Asia/Kolkata"; }
}
function formatTime(t) {
  const [hh, mm] = t.split(":").map(Number);
  const d = new Date();
  d.setHours(hh, mm, 0, 0);
  return d.toLocaleTimeString([], { hour: "numeric", minute: "2-digit" });
}
function guessLanguage() {
  for (const l of navigator.languages || [navigator.language || "en"]) {
    const c = l.slice(0, 2).toLowerCase();
    if (config.languages[c]) return c;
  }
  return "en";
}

async function start() {
  if (!sessionStorage.getItem("gita.visit")) {
    sessionStorage.setItem("gita.visit", "1");
    track("visit", { ref: captureSource(), path: location.pathname, standalone: matchMedia("(display-mode: standalone)").matches });
  }
  if ("serviceWorker" in navigator) navigator.serviceWorker.register("/sw.js").catch((e) => reportError(e, "sw register"));
  try {
    config = await api("/api/config");
    if (getToken()) {
      try {
        user = await api("/api/me");
      } catch (e) {
        if (e instanceof ApiError && e.status === 401) setToken(null);
        else throw e;
      }
    }
  } catch (e) {
    reportError(e, "startup");
    const el = h(`<div class="screen center"><p>Couldn't connect. Check your internet and try again.</p><button class="primary">Try again</button></div>`);
    el.querySelector("button").onclick = () => location.reload();
    return show(el);
  }
  if (user) home("today");
  else welcome();
}

// ---------- shared pieces ----------

function helplineBox() {
  const el = h(`<div class="helpline"><p>${esc(config.helpline)}</p>
    <div class="helpline-links"><a href="tel:14416" data-line="india">Call 14416</a><a href="tel:988" data-line="us">Call 988</a></div></div>`);
  el.querySelectorAll("a").forEach((a) => (a.onclick = () => track("helpline_click", { line: a.dataset.line })));
  return el;
}

function verseText(v) {
  return `<p class="ref">Chapter ${v.chapter}, Verse ${v.verse} · ${esc(v.chapterTitle)}</p>
    <p class="sanskrit" lang="sa">${esc(v.sanskrit)}</p>
    <p class="translit">${esc(v.transliteration)}</p>
    <p class="english">${esc(v.english)}</p>
    <p class="credit">English: Annie Besant, 1922</p>`;
}

function verseCard(v) {
  const el = h(`<article class="card" data-verse="${esc(v.id)}">${verseText(v)}
    <div class="tags">${v.tags.map((t) => `<span class="tag">${esc(t)}</span>`).join("")}</div>
    <div class="actions"><button class="primary" data-explain>Explain in ${esc(langOf(user.language))}</button><button data-share>Share</button></div>
  </article>`);
  if (v.showHelpline) el.append(helplineBox());
  el.querySelector("[data-explain]").onclick = () => {
    track("explain_tap", { verseId: v.id, language: user.language });
    explanationSheet(v, user.language);
  };
  el.querySelector("[data-share]").onclick = () => share(v);
  return el;
}

async function share(v) {
  track("share_click", { verseId: v.id });
  const url = location.origin + "/v/" + v.id + "?ref=share";
  const text = "Bhagavad Gita " + v.id + ": " + v.english;
  try {
    if (navigator.share) await navigator.share({ title: "Gita Daily", text, url });
    else {
      await navigator.clipboard.writeText(text + "\n" + url);
      alert("Link copied");
    }
  } catch (e) { /* user closed the share sheet */ }
}

function explanationSheet(v, startLang) {
  const options = Object.keys(config.languages)
    .map((c) => `<option value="${c}" ${c === startLang ? "selected" : ""}>${esc(langOf(c))}</option>`).join("");
  const el = h(`<div class="sheet-backdrop"><div class="sheet" role="dialog" aria-label="Explanation">
    <div class="sheet-head"><strong>${esc(v.id)} in simple words</strong><button class="link" data-close>Close</button></div>
    <select aria-label="Language">${options}</select>
    <div data-body><p class="muted">Writing a simple explanation…</p></div>
    <p class="fine">AI-generated explanation. It can make mistakes, so read the verse itself too.</p>
  </div></div>`);
  if (v.showHelpline) el.querySelector(".sheet").append(helplineBox());
  const close = () => el.remove();
  el.onclick = (e) => { if (e.target === el) close(); };
  el.querySelector("[data-close]").onclick = close;
  const body = el.querySelector("[data-body]");
  let alive = true;
  async function load(lang) {
    body.innerHTML = `<p class="muted">Writing a simple explanation…</p>`;
    try {
      const r = await api("/api/verses/" + encodeURIComponent(v.id) + "/explain?lang=" + lang);
      if (!alive) return;
      body.replaceChildren(h(`<div class="explanation" lang="${lang}">${esc(r.body)}</div>`));
      track("explain_shown", { verseId: v.id, language: lang, cached: r.cached });
    } catch (e) {
      if (alive) body.innerHTML = `<p class="error">${esc(e.message || "Couldn't load.")}</p>`;
    }
  }
  el.querySelector("select").onchange = (e) => load(e.target.value);
  new MutationObserver(() => { if (!el.isConnected) alive = false; }).observe(document.body, { childList: true });
  document.body.append(el);
  load(startLang);
}

function reasonChoices(selected, onChange) {
  const box = h(`<div class="choices"></div>`);
  const paint = () => {
    box.replaceChildren(...config.reasons.map((r) => {
      const b = h(`<button class="choice ${selected.includes(r.key) ? "on" : ""}" data-reason="${r.key}">${esc(r.label)}</button>`);
      b.onclick = () => {
        if (selected.includes(r.key)) selected.splice(selected.indexOf(r.key), 1);
        else {
          if (selected.length >= config.maxReasons) selected.shift();
          selected.push(r.key);
        }
        paint();
        onChange();
      };
      return b;
    }));
  };
  paint();
  return box;
}

function languageChoices(get, set) {
  const box = h(`<div class="choices langs"></div>`);
  const paint = () => {
    box.replaceChildren(...Object.keys(config.languages).map((c) => {
      const b = h(`<button class="choice ${get() === c ? "on" : ""}" data-lang="${c}">${esc(langOf(c))}</button>`);
      b.onclick = () => { set(c); paint(); };
      return b;
    }));
  };
  paint();
  return box;
}

// ---------- onboarding ----------

async function welcome() {
  const el = h(`<div class="screen welcome">
    <img src="/icons/icon-192.png" alt="" class="logo">
    <h1>Gita Daily</h1>
    <p class="tagline">The Gita, one minute a day, in your language.</p>
    <div data-shared></div>
    <button class="primary big" data-start>Start</button>
    <p class="fine">Free. No sign-in needed. <a href="/privacy">Privacy</a></p>
  </div>`);
  el.querySelector("[data-start]").onclick = () => {
    track("signup_start");
    reasonsStep({ reasons: [], language: guessLanguage(), time: "07:00" });
  };
  show(el);
  if (sharedId) {
    try {
      const v = await api("/api/verses/" + sharedId);
      el.querySelector("[data-shared]").replaceChildren(h(`<div class="card shared">${verseText(v)}</div>`));
      track("verse_open", { verseId: v.id, via: "shared_link" });
    } catch (e) { /* a bad link just shows the welcome */ }
  }
}

function reasonsStep(draft) {
  const el = h(`<div class="screen"><h2>What brings you here?</h2>
    <p class="muted">Pick up to two. We'll choose verses that speak to it.</p>
    <div data-choices></div><div data-help></div>
    <button class="primary big" data-next>Next</button></div>`);
  const next = el.querySelector("[data-next]");
  const update = () => {
    next.disabled = draft.reasons.length === 0;
    const needsHelp = config.reasons.some((r) => r.showHelpline && draft.reasons.includes(r.key));
    el.querySelector("[data-help]").replaceChildren(...(needsHelp ? [helplineBox()] : []));
  };
  el.querySelector("[data-choices]").replaceWith(reasonChoices(draft.reasons, update));
  next.onclick = () => prefsStep(draft);
  update();
  show(el);
}

function prefsStep(draft) {
  const el = h(`<div class="screen"><h2>Your language and time</h2>
    <p class="muted">Verses come in Sanskrit and English. Tap "Explain" for a simple explanation in your language.</p>
    <div data-langs></div>
    <label class="time">Daily reminder time <input type="time" value="${esc(draft.time)}"></label>
    <p class="error" data-error hidden></p>
    <button class="primary big" data-go>Show my first verse</button>
    <button class="link" data-back>Back</button></div>`);
  el.querySelector("[data-langs]").replaceWith(languageChoices(() => draft.language, (c) => (draft.language = c)));
  el.querySelector("input").onchange = (e) => (draft.time = e.target.value || "07:00");
  el.querySelector("[data-back]").onclick = () => reasonsStep(draft);
  const go = el.querySelector("[data-go]");
  go.onclick = async () => {
    go.disabled = true;
    go.textContent = "One moment…";
    try {
      const res = await api("/api/users", {
        method: "POST",
        json: { reasons: draft.reasons, language: draft.language, notifyTime: draft.time, timezone: timeZone(),
                source: localStorage.getItem("gita.source"), anonId: anonId() },
      });
      setToken(res.token);
      user = res.user;
      notifyStep(draft.time);
    } catch (e) {
      const err = el.querySelector("[data-error]");
      err.hidden = false;
      err.textContent = e.message || "Couldn't sign up. Try again.";
      go.disabled = false;
      go.textContent = "Show my first verse";
    }
  };
  show(el);
}

function notifyStep(time) {
  const done = () => {
    if (sharedId) history.replaceState(null, "", "/");
    home("today");
  };
  if (!pushSupported() || !config.vapidPublicKey) {
    const el = h(`<div class="screen"><h2>One more thing</h2>
      <p class="muted">This browser can't send daily reminders. On Android, open this page in Chrome and add it to your home screen. On iPhone, add it to your home screen first.</p>
      <button class="primary big">Continue</button></div>`);
    el.querySelector("button").onclick = done;
    return show(el);
  }
  const el = h(`<div class="screen"><h2>Get your verse at ${esc(formatTime(time))}?</h2>
    <p class="muted">One gentle reminder a day: "Read for 1 minute". Nothing else.</p>
    <p class="error" hidden></p>
    <button class="primary big" data-on>Turn on daily reminder</button>
    <button class="link" data-skip>Not now</button></div>`);
  const msg = el.querySelector(".error");
  const on = el.querySelector("[data-on]");
  on.onclick = async () => {
    on.disabled = true;
    try {
      if (await enablePush()) return done();
      msg.textContent = "Reminders are blocked. You can turn them on later in Settings.";
    } catch (e) {
      reportError(e, "enablePush");
      msg.textContent = "Couldn't turn on reminders here. You can try again in Settings.";
    }
    msg.hidden = false;
    on.disabled = false;
    el.querySelector("[data-skip]").textContent = "Continue";
  };
  el.querySelector("[data-skip]").onclick = done;
  show(el);
}

// ---------- home ----------

function home(tab) {
  const el = h(`<div class="app"><main></main><nav class="tabs">
    <button data-tab="today">Today</button><button data-tab="explore">Explore</button><button data-tab="settings">Settings</button></nav></div>`);
  el.querySelectorAll("[data-tab]").forEach((b) => {
    b.classList.toggle("on", b.dataset.tab === tab);
    b.onclick = () => home(b.dataset.tab);
  });
  const main = el.querySelector("main");
  show(el);
  if (tab === "today") today(main);
  else if (tab === "explore") explore(main);
  else settings(main);
}

async function today(main) {
  const date = new Date().toLocaleDateString([], { weekday: "long", day: "numeric", month: "long" });
  const el = h(`<div class="screen today"><header class="today-head"><span class="muted">${esc(date)}</span><span class="pill">Read for 1 minute</span></header>
    <div data-verse><p class="muted">Loading…</p></div></div>`);
  el.append(installButton("Add Gita Daily to your home screen", "install"));
  main.replaceChildren(el);
  try {
    let v;
    if (sharedId && location.pathname.startsWith("/v/")) {
      v = await api("/api/verses/" + sharedId);
      history.replaceState(null, "", "/");
      track("verse_open", { verseId: v.id, via: "shared_link" });
    } else {
      v = await api("/api/today");
      const from = new URLSearchParams(location.search).get("from");
      track("verse_open", { verseId: v.id, via: from || "app" });
    }
    el.querySelector("[data-verse]").replaceChildren(verseCard(v));
  } catch (e) {
    reportError(e, "today");
    el.querySelector("[data-verse]").innerHTML = `<p class="error">Couldn't load today's verse. Check your internet and try again.</p>`;
  }
}

function explore(main) {
  const feed = h(`<div class="feed"></div>`);
  main.replaceChildren(feed);
  const seen = [];
  const viewed = new Set();
  let loading = false;
  let count = 0;
  async function more() {
    if (loading) return;
    loading = true;
    try {
      const list = await api("/api/feed?n=8&exclude=" + encodeURIComponent(seen.slice(-200).join(",")));
      for (const v of list) {
        seen.push(v.id);
        const item = h(`<section class="feed-item"></section>`);
        item.append(verseCard(v));
        if (count++ === 0) item.append(h(`<p class="swipe-hint muted">Swipe up for the next verse</p>`));
        feed.append(item);
      }
    } catch (e) {
      reportError(e, "feed");
      feed.append(h(`<p class="error">Couldn't load more verses.</p>`));
    } finally {
      loading = false;
    }
  }
  feed.onscroll = () => {
    const index = Math.round(feed.scrollTop / feed.clientHeight);
    const card = feed.children[index] && feed.children[index].querySelector("[data-verse]");
    if (card && !viewed.has(card.dataset.verse)) {
      viewed.add(card.dataset.verse);
      track("verse_view", { verseId: card.dataset.verse });
    }
    if (feed.scrollTop + feed.clientHeight * 3 > feed.scrollHeight) more();
  };
  more();
}

function settings(main) {
  const draft = { reasons: user.reasons.slice(), language: user.language, time: user.notifyTime.slice(0, 5) };
  const el = h(`<div class="screen settings"><h2>Settings</h2>
    <h3>What brings you here</h3><div data-reasons></div>
    <h3>Explanation language</h3><div data-langs></div>
    <label class="time">Daily reminder time <input type="time" value="${esc(draft.time)}"></label>
    <button class="primary big" data-save>Save</button><p class="muted" data-msg></p>
    <h3>Daily reminder</h3><div data-push><p class="muted">Checking…</p></div>
    <h3>About</h3>
    <p class="fine">Daily verses from the Bhagavad Gita with simple explanations. This app is not therapy or medical advice. <a href="/privacy">Privacy</a></p>
    <button class="danger" data-delete>Delete my account</button></div>`);
  const save = el.querySelector("[data-save]");
  const msg = el.querySelector("[data-msg]");
  el.querySelector("[data-reasons]").replaceWith(reasonChoices(draft.reasons, () => (save.disabled = draft.reasons.length === 0)));
  el.querySelector("[data-langs]").replaceWith(languageChoices(() => draft.language, (c) => (draft.language = c)));
  el.querySelector("input").onchange = (e) => (draft.time = e.target.value || draft.time);
  save.onclick = async () => {
    msg.textContent = "";
    try {
      user = await api("/api/me", { method: "PUT", json: { reasons: draft.reasons, language: draft.language, notifyTime: draft.time, timezone: timeZone() } });
      track("settings_saved");
      msg.textContent = "Saved";
    } catch (e) {
      msg.textContent = e.message || "Couldn't save";
    }
  };
  const pushBox = el.querySelector("[data-push]");
  async function paintPush() {
    const on = await pushIsOn().catch(() => false);
    const b = h(`<button>${on ? "Turn off reminder" : "Turn on reminder"}</button>`);
    b.onclick = async () => {
      try {
        if (on) await disablePush();
        else if (!(await enablePush())) msg.textContent = "Reminders are blocked or not supported in this browser.";
      } catch (e) {
        reportError(e, "push toggle");
        msg.textContent = "Couldn't change the reminder in this browser.";
      }
      paintPush();
    };
    pushBox.replaceChildren(b, installButton("Add to home screen", ""));
  }
  paintPush();
  el.querySelector("[data-delete]").onclick = async () => {
    if (!confirm("Delete your account and history? This can't be undone.")) return;
    try {
      await disablePush().catch(() => {});
      await api("/api/me", { method: "DELETE" });
    } finally {
      setToken(null);
      user = null;
      welcome();
    }
  };
  main.replaceChildren(el);
}

start();
