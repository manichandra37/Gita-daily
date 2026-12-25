// Gita Daily service worker: offline shell, today's verse offline, daily push.
const VERSION = "v1"; // change this when app.js or styles.css change, so phones pick up the new files
const SHELL = `shell-${VERSION}`;
const DATA = `data-${VERSION}`;

self.addEventListener("install", (event) => {
  event.waitUntil(
    caches.open(SHELL).then((c) => c.addAll(["/", "/app.js", "/styles.css", "/manifest.webmanifest", "/icons/icon-192.png", "/icons/badge-96.png"])).then(() => self.skipWaiting()),
  );
});

self.addEventListener("activate", (event) => {
  event.waitUntil(
    caches.keys()
      .then((keys) => Promise.all(keys.filter((k) => k !== SHELL && k !== DATA).map((k) => caches.delete(k))))
      .then(() => self.clients.claim()),
  );
});

self.addEventListener("fetch", (event) => {
  const req = event.request;
  if (req.method !== "GET") return;
  const url = new URL(req.url);
  if (url.origin !== self.location.origin) return;

  if (req.mode === "navigate") {
    // Network first, so a new version shows at once; the cached shell works offline.
    event.respondWith(
      fetch(req)
        .then((res) => {
          if (res.ok && (url.pathname === "/" || url.pathname.startsWith("/v/"))) {
            const copy = res.clone();
            caches.open(SHELL).then((c) => c.put("/", copy));
          }
          return res;
        })
        .catch(() => caches.match("/")),
    );
    return;
  }
  if (url.pathname === "/app.js" || url.pathname === "/styles.css") {
    // Network first so a new version shows at once, cached copy when offline.
    event.respondWith(
      fetch(req)
        .then((res) => {
          if (res.ok) {
            const copy = res.clone();
            caches.open(SHELL).then((c) => c.put(req, copy));
          }
          return res;
        })
        .catch(() => caches.match(req)),
    );
    return;
  }
  if (url.pathname.startsWith("/icons/")) {
    // Icons never change: cache first.
    event.respondWith(
      caches.match(req).then(
        (hit) =>
          hit ||
          fetch(req).then((res) => {
            if (res.ok) {
              const copy = res.clone();
              caches.open(SHELL).then((c) => c.put(req, copy));
            }
            return res;
          }),
      ),
    );
    return;
  }
  if (url.pathname === "/api/today") {
    // Today's verse still opens with no signal.
    event.respondWith(
      fetch(req)
        .then((res) => {
          if (res.ok) {
            const copy = res.clone();
            caches.open(DATA).then((c) => c.put("/api/today", copy));
          }
          return res;
        })
        .catch(() => caches.match("/api/today").then((hit) => hit || Response.error())),
    );
  }
});

async function showDaily() {
  let title = "1 minute with the Gita";
  let body = "Your verse for today is ready.";
  let url = "/?from=push";
  try {
    const sub = await self.registration.pushManager.getSubscription();
    if (sub) {
      const res = await fetch("/api/push/today", {
        method: "POST",
        headers: { "content-type": "application/json" },
        body: JSON.stringify({ endpoint: sub.endpoint }),
      });
      if (res.ok) ({ title, body, url } = await res.json());
    }
  } catch (e) {
    reportError(e);
  }
  await self.registration.showNotification(title, {
    body,
    icon: "/icons/icon-192.png",
    badge: "/icons/badge-96.png",
    tag: "daily-verse",
    renotify: false,
    data: { url },
  });
}

function reportError(e) {
  fetch("/api/errors", {
    method: "POST",
    headers: { "content-type": "application/json" },
    body: JSON.stringify({ source: "sw", message: String((e && e.message) || e), stack: e && e.stack }),
  }).catch(() => {});
}

self.addEventListener("push", (event) => {
  event.waitUntil(showDaily());
});

self.addEventListener("notificationclick", (event) => {
  event.notification.close();
  const url = (event.notification.data && event.notification.data.url) || "/";
  event.waitUntil(
    Promise.all([
      fetch("/api/events", {
        method: "POST",
        headers: { "content-type": "application/json" },
        body: JSON.stringify({ name: "push_open" }),
      }).catch(() => {}),
      self.clients.matchAll({ type: "window", includeUncontrolled: true }).then((list) => {
        for (const c of list) {
          if ("focus" in c) {
            c.navigate(url).catch(() => {});
            return c.focus();
          }
        }
        return self.clients.openWindow(url);
      }),
    ]),
  );
});
