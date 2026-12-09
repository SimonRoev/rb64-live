// Service Worker der Web-App: empfaengt Web-Push (Firebase Cloud Messaging) und zeigt die Meldung.
// Der Server schickt immer eine sichtbare Meldung (notification-Teil), FCM zeigt sie im Hintergrund selbst an.
importScripts("https://www.gstatic.com/firebasejs/12.10.0/firebase-app-compat.js");
importScripts("https://www.gstatic.com/firebasejs/12.10.0/firebase-messaging-compat.js");
importScripts("./config.js");

if (self.RB64_CONFIG && self.RB64_CONFIG.firebase.apiKey) {
  firebase.initializeApp(self.RB64_CONFIG.firebase);
  firebase.messaging();
}

self.addEventListener("install", () => self.skipWaiting());
self.addEventListener("activate", (e) => e.waitUntil(self.clients.claim()));

// Antippen der Meldung: offene Web-App nach vorn holen, sonst oeffnen
self.addEventListener("notificationclick", (e) => {
  e.notification.close();
  e.waitUntil((async () => {
    const all = await self.clients.matchAll({ type: "window", includeUncontrolled: true });
    for (const c of all) if ("focus" in c) return c.focus();
    return self.clients.openWindow("./");
  })());
});
