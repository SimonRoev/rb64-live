// RB64 Live als Web-App (vor allem fuers iPhone): Abfahrten und Ankuenfte einer Strecke, "Bescheid geben" fuer einen Zug.
// Daten: Firestore public/live (schreibt der Server, gleiches Format wie die Android-App, Payload v4).
// Meldungen: der Server prueft den beobachteten Zug (devices/{uid}.watch) und schickt Web-Push (siehe server/web_push.py).

const CFG = self.RB64_CONFIG || { firebase: {} };
const DEMO = !CFG.firebase.apiKey || new URLSearchParams(location.search).has("demo");
const FB = "https://www.gstatic.com/firebasejs/12.10.0/";
const STALE_MS = 15 * 60_000;

const LINE = ["Münster Hbf", "Zentrum Nord", "Häger", "Altenberge", "Nordwalde", "Borghorst", "Grottenkamp",
  "Burgsteinfurt", "Metelen Land", "Ochtrup", "Gronau", "Glanerbrug", "De Eschmarke", "Enschede"];

const $ = (id) => document.getElementById(id);
const HM = new Intl.DateTimeFormat("de-DE", { timeZone: "Europe/Berlin", hour: "2-digit", minute: "2-digit" });
const DAY = new Intl.DateTimeFormat("en-CA", { timeZone: "Europe/Berlin", year: "numeric", month: "2-digit", day: "2-digit" });
const today = () => DAY.format(new Date());
const esc = (s) => String(s).replace(/[&<>"']/g, (c) => ({ "&": "&amp;", "<": "&lt;", ">": "&gt;", '"': "&quot;", "'": "&#39;" }[c]));
const isIOS = /iPhone|iPad|iPod/.test(navigator.userAgent) || (navigator.platform === "MacIntel" && navigator.maxTouchPoints > 1);
const standalone = () => matchMedia("(display-mode: standalone)").matches || navigator.standalone === true;

const store = {
  get(k, d) { try { const v = localStorage.getItem("rb64_" + k); return v == null ? d : JSON.parse(v); } catch { return d; } },
  set(k, v) { try { v == null ? localStorage.removeItem("rb64_" + k) : localStorage.setItem("rb64_" + k, JSON.stringify(v)); } catch {} },
};

let snap = null;              // letzte Daten
let from = store.get("from", 1), to = store.get("to", 14);
let open = null;              // aufgeklappte Fahrt (Zugnummer)
let watch = store.get("watch", null);   // {train, from, to, day, dep}
let fb = null;                // Firebase-Teile, sobald geladen
let fbReady = null;           // laufendes Laden (nur einmal initialisieren)
const ensureFb = () => (fbReady ||= loadFirebase());

// ------------------------------------------------------------------ Daten -> Fahrten der Strecke (wie Data.kt rel())
function parse(o) {
  const name = (seq) => (o.stations || []).find((s) => s[0] === seq)?.[1] || LINE[seq - 1] || "?";
  return { ...o, name };
}

function rel(s, a, b, now = Date.now()) {
  const es = b > a;
  const before = (x, y) => (es ? x <= y : x >= y);
  const ep = (m) => (s.base + m) * 60_000;
  const hm = (m) => HM.format(new Date(ep(m)));
  const rows = [];
  for (const t of s.trips) {
    if ((t.d === "ES") !== es) continue;
    const st = t.s.map((x) => ({ seq: x[0], par: x[1] ?? null, pdp: x[2] ?? null, dar: x[3] ?? null, ddp: x[4] ?? null,
      x: x[5] === 1, gl: x[6] ?? null, db: x[7] ?? null, h: x[8] || null }));
    const sa = st.find((x) => x.seq === a), sb = st.find((x) => x.seq === b);
    if (!sa || !sb || sa.pdp == null || sb.par == null) continue;
    const cancelled = sa.x || sb.x;
    const dd = cancelled ? 0 : sa.ddp ?? 0;
    const da = cancelled ? 0 : sb.dar ?? dd;
    const reasons = t.r || [];
    const atStart = [...reasons].reverse().find((r) => before(r[0], a))?.[1];
    const between = [...reasons].reverse().find((r) => before(r[0], b) && !before(r[0], a))?.[1];
    let reason = null;
    if (!cancelled && !t.b) {
      if (dd >= 1) reason = atStart || t.c || "Verspätung von unterwegs";
      else if (da - dd >= 3) reason = "unterwegs: " + (between || t.c || "verliert Zeit");
    }
    const strip = st.filter((x) => before(a, x.seq) && before(x.seq, b)).map((x) => ({
      name: s.name(x.seq), end: x.seq === a || x.seq === b,
      time: x.x ? "fällt aus" : x.seq === b && x.par != null ? hm(x.par + (x.dar ?? 0))
        : x.pdp != null ? hm(x.pdp + (x.ddp ?? 0)) : x.par != null ? hm(x.par + (x.dar ?? 0)) : "",
    }));
    // wo ist der Zug gerade? (nur bevor er bei dir ist)
    let where = null;
    const p = t.p ?? -1;
    if (p >= 0 && (es ? p < a : p > a)) {
      const r = Math.round(p);
      if (Math.abs(p - r) < 0.02) where = "Zug in " + s.name(r);
      else { const ahead = es ? Math.ceil(p) : Math.floor(p); where = "Zug kurz vor " + s.name(ahead); }
    } else if (p < 0) {
      const first = st.find((x) => x.pdp != null);
      const startsIn = first ? ep(first.pdp) - now : null;
      if (startsIn != null && startsIn > -60_000 && startsIn < 20 * 60_000 && first.seq !== a && before(first.seq, a))
        where = "Zug startet in " + s.name(first.seq);
    }
    rows.push({
      train: t.n, cancelled, bus: t.b === 1, realtime: t.f !== 1, reason,
      depPlanned: hm(sa.pdp), depExpected: hm(sa.pdp + dd), depEpoch: ep(sa.pdp + dd), depDelay: dd,
      arrPlanned: hm(sb.par), arrExpected: hm(sb.par + da), arrEpoch: ep(sb.par + da), arrDelay: da,
      platform: sa.gl, arrPlatform: sb.gl, stops: strip, where,
      dbDelay: t.b || cancelled ? null : Math.max(0, sa.db ?? sa.ddp ?? 0),
      hist: sa.h ? { med: sa.h[0], days: sa.h[1], late5: sa.h[2], x: sa.h[3] } : null,
    });
  }
  rows.sort((x, y) => (x.depEpoch - x.depDelay * 60_000) - (y.depEpoch - y.depDelay * 60_000));
  return rows;
}

// ------------------------------------------------------------------ Anzeige
function pill(r) {
  if (r.cancelled) return `<span class="pill bad">fällt aus</span>`;
  if (r.bus) return `<span class="pill neutral">Ersatzbus</span>`;
  if (!r.realtime && r.depDelay < 1 && r.arrDelay < 1) return `<span class="pill neutral">Fahrplan</span>`;
  if (r.depDelay < 1 && r.arrDelay < 1) return `<span class="pill ok">pünktlich</span>`;
  return "";
}

// Abfahrt bzw. Ankunft: Beschriftung, erwartete Zeit, Verspaetung und (verspaetet) Planzeit
function timeBlock(label, planned, expected, delay, cancelled, big) {
  const late = !cancelled && delay >= 1;
  const cls = delay >= 5 ? "bad" : "warn";
  return `<div class="blk">
    <span class="lbl">${esc(label)}</span>
    <span class="t${big ? " big" : ""}${late ? " late" : ""}">${late ? expected : planned}${late ? ` <span class="d ${cls}">+${delay}</span>` : ""}</span>
    ${late ? `<span class="plan">Plan ${planned}</span>` : ""}
  </div>`;
}

function rowHtml(r, now) {
  const w = watch && watch.train === r.train && watch.from === from && watch.to === to;
  const info = [
    r.platform ? `Gleis ${esc(r.platform)}` : null,
    w ? `<span class="w">Bescheid an</span>` : null,
    r.where && !r.cancelled ? esc(r.where) : null,
    !r.cancelled && !r.bus && !r.realtime && r.depDelay >= 1 ? "eigene Prognose, DB noch ohne Echtzeit"
      : !r.cancelled && !r.bus && r.dbDelay != null && r.depDelay - r.dbDelay >= 2 ? `DB sagt +${r.dbDelay}` : null,
  ].filter(Boolean).join(" · ");
  const hist = r.hist && r.hist.days >= 5 && !r.cancelled && r.depDelay < 1 && r.hist.med >= 2
    ? `Sonst meist +${r.hist.med} (${r.hist.days} Tage)` : null;
  let detail = "";
  if (open === r.train) {
    const stops = r.stops.map((s) => `<li class="${s.end ? "end" : ""}"><span>${esc(s.name)}</span><span class="t">${esc(s.time)}</span></li>`).join("");
    const canWatch = !r.cancelled && r.arrEpoch > now;
    const btn = !canWatch ? "" : w
      ? `<button class="btn ghost" data-act="unwatch">Kein Bescheid mehr</button>`
      : `<button class="btn" data-act="watch" data-train="${esc(r.train)}">Bescheid geben</button>
         <p class="hint">Meldung, wenn sich die Abfahrt um 2 Minuten oder mehr ändert oder der Zug ausfällt. Gilt nur für diesen Zug, heute.</p>`;
    detail = `<div class="detail"><ul class="stops">${stops}</ul>${btn}</div>`;
  }
  return `<li class="row${r.cancelled ? " cancelled" : ""}${w ? " watched" : ""}">
    <button data-act="toggle" data-train="${esc(r.train)}" aria-expanded="${open === r.train}">
      <div class="line1">
        ${timeBlock("ab " + LINE[from - 1], r.depPlanned, r.depExpected, r.depDelay, r.cancelled, true)}
        <span class="arrow">→</span>
        ${timeBlock("an " + LINE[to - 1], r.arrPlanned, r.arrExpected, r.arrDelay, r.cancelled, false)}
        ${pill(r)}
      </div>
      ${info ? `<div class="line2">${info}</div>` : ""}
      ${r.reason && !r.cancelled ? `<div class="reason">${esc(r.reason[0].toUpperCase() + r.reason.slice(1))}</div>` : ""}
      ${hist ? `<div class="line2">${hist}</div>` : ""}
    </button>${detail}</li>`;
}

function render() {
  const now = Date.now();
  const sel = (el, v) => {
    if (!el.options.length) el.innerHTML = LINE.map((n, i) => `<option value="${i + 1}">${esc(n)}</option>`).join("");
    el.value = String(v);
  };
  sel($("from"), from); sel($("to"), to);
  if (watch && watch.day !== today()) setWatchLocal(null);
  if (!snap) { $("stand").textContent = "Lade Daten …"; return; }

  const rows = rel(snap, from, to, now);
  // beobachteter Zug angekommen -> lokal beenden (der Server loescht ihn ebenso)
  if (watch && watch.from === from && watch.to === to) {
    const wr = rows.find((r) => r.train === watch.train);
    if (wr && !wr.cancelled && now > wr.arrEpoch + 2 * 60_000) setWatchLocal(null);
  }
  const visible = rows.filter((r) => !(r.depEpoch < now - 60_000)).slice(0, 12);
  $("list").innerHTML = visible.map((r) => rowHtml(r, now)).join("");
  $("empty").hidden = visible.length > 0;

  const notes = [...(snap.notes || [])];
  const st = snap.status;
  const parts = [];
  if (st && st.t && (!st.u || st.u > now)) parts.push(`<div class="banner${st.l === "warn" ? "" : " info"}">${esc(st.t)}</div>`);
  for (const n of notes) parts.push(`<div class="banner">${esc(n)}</div>`);
  $("banner").outerHTML = `<div id="banner">${parts.join("")}</div>`;

  if (watch) {
    const wr = snap && rel(snap, watch.from, watch.to, now).find((r) => r.train === watch.train);
    const txt = wr
      ? (wr.cancelled ? `Dein Zug ${wr.depPlanned} fällt aus.`
        : `Bescheid an für ${wr.depPlanned} ${esc(LINE[watch.from - 1])} → ${esc(LINE[watch.to - 1])}: ab ${wr.depExpected}${wr.depDelay >= 1 ? ` (+${wr.depDelay})` : ""}, an ${wr.arrExpected}${wr.arrDelay >= 1 ? ` (+${wr.arrDelay})` : ""}.`)
      : `Bescheid an für ${esc(watch.dep || "")} ${esc(LINE[watch.from - 1])} → ${esc(LINE[watch.to - 1])}.`;
    $("watchbar").innerHTML = `<svg class="bell" viewBox="0 0 24 24" aria-hidden="true"><path d="M6 8a6 6 0 0 1 12 0c0 7 3 9 3 9H3s3-2 3-9M10.3 21a1.9 1.9 0 0 0 3.4 0"/></svg><span>${txt}</span>`;
    $("watchbar").hidden = false;
  } else $("watchbar").hidden = true;

  const age = now - (snap.fr || snap.ts);
  const stand = HM.format(new Date(snap.fr || snap.ts));
  $("stand").textContent = age > STALE_MS ? `Daten veraltet – Stand ${stand}` : `Stand ${stand}` + (DEMO ? " · Vorschau" : "");
  $("stand").classList.toggle("stale", age > STALE_MS);
}

function toast(text, ms = 4000) {
  const t = $("toast");
  t.textContent = text; t.hidden = false;
  clearTimeout(toast.h); toast.h = setTimeout(() => (t.hidden = true), ms);
}

function setWatchLocal(w) { watch = w; store.set("watch", w); }

// ------------------------------------------------------------------ Firebase
async function loadFirebase() {
  const [app, auth, fs] = await Promise.all([
    import(FB + "firebase-app.js"), import(FB + "firebase-auth.js"), import(FB + "firebase-firestore.js")]);
  const a = app.initializeApp(CFG.firebase);
  const au = auth.getAuth(a);
  if (!au.currentUser) await new Promise((res) => { const off = auth.onAuthStateChanged(au, () => { off(); res(); }); });
  if (!au.currentUser) await auth.signInAnonymously(au);
  const db = fs.getFirestore(a);
  fb = { app: a, uid: au.currentUser.uid, db, fs };
  fs.onSnapshot(fs.doc(db, "public", "live"), (d) => {
    const v = d.data();
    if (v && v.j) { snap = parse(JSON.parse(v.j)); render(); }
  }, (e) => { console.warn(e); toast("Daten nicht erreichbar – später erneut versuchen."); });
  // Meldungen schon erlaubt: Token auffrischen (kann sich aendern) und Meldungen im Vordergrund anzeigen
  if ("Notification" in window && Notification.permission === "granted") registerPush().catch((e) => console.warn(e));
}

async function messaging() {
  const m = await import(FB + "firebase-messaging.js");
  if (!(await m.isSupported())) return null;
  const msg = m.getMessaging(fb.app);
  const reg = await navigator.serviceWorker.register("sw.js");
  const token = await m.getToken(msg, { vapidKey: CFG.vapidKey, serviceWorkerRegistration: reg });
  if (!messaging.listening) {
    messaging.listening = true;
    m.onMessage(msg, (p) => { const n = p.notification || {}; toast([n.title, n.body].filter(Boolean).join(" – "), 8000); });
  }
  return token;
}

async function registerPush(extra = {}) {
  const token = await messaging();
  if (!token) return false;
  const { fs, db, uid } = fb;
  await fs.setDoc(fs.doc(db, "devices", uid), { token, platform: "web", updated: fs.serverTimestamp(), ...extra }, { merge: true });
  return true;
}

async function startWatch(train) {
  if (isIOS && !standalone()) { $("install").showModal(); return; }
  const r = rel(snap, from, to).find((x) => x.train === train);
  const w = { train, from, to, day: today(), dep: r ? r.depPlanned : "" };
  if (DEMO) { setWatchLocal(w); render(); toast("Vorschau: Bescheid wäre jetzt an."); return; }
  if (!("Notification" in window) || !("serviceWorker" in navigator)) { toast("Dieser Browser kann keine Meldungen empfangen."); return; }
  // Erlaubnis zuerst und direkt nach dem Antippen erfragen (Safari verlangt das)
  const perm = await Notification.requestPermission();
  if (perm !== "granted") { toast("Meldungen sind nicht erlaubt. In den Einstellungen für RB64 Live freigeben.", 6000); return; }
  try {
    await ensureFb();
    const ok = await registerPush({ watch: { train, from, to, day: w.day } });
    if (!ok) { toast("Dieser Browser kann keine Meldungen empfangen."); return; }
    setWatchLocal(w); render();
    toast(`Du bekommst Bescheid, wenn sich beim Zug ${w.dep} etwas ändert.`, 5000);
  } catch (e) {
    console.warn(e); toast("Bescheid geben hat nicht geklappt. Bitte später noch einmal versuchen.", 6000);
  }
}

async function stopWatch() {
  const w = watch;
  setWatchLocal(null); render();
  if (DEMO || !w) return;
  try {
    await ensureFb();
    const { fs, db, uid } = fb;
    await fs.setDoc(fs.doc(db, "devices", uid), { watch: fs.deleteField(), updated: fs.serverTimestamp() }, { merge: true });
    toast("Kein Bescheid mehr für diesen Zug.");
  } catch (e) { console.warn(e); }
}

// ------------------------------------------------------------------ Bedienung
$("list").addEventListener("click", (e) => {
  const b = e.target.closest("button[data-act]");
  if (!b) return;
  const act = b.dataset.act;
  if (act === "toggle") { open = open === b.dataset.train ? null : b.dataset.train; render(); }
  else if (act === "watch") startWatch(b.dataset.train);
  else if (act === "unwatch") stopWatch();
});
function setRoute(a, b) {
  if (a === b) b = a === 1 ? 2 : a - 1;
  from = a; to = b; open = null;
  store.set("from", a); store.set("to", b); render();
}
$("from").addEventListener("change", (e) => setRoute(+e.target.value, to));
$("to").addEventListener("change", (e) => setRoute(from, +e.target.value));
$("swap").addEventListener("click", () => setRoute(to, from));
document.addEventListener("visibilitychange", () => { if (!document.hidden) render(); });
setInterval(render, 30_000);

render();
if (DEMO) {
  fetch("demo-live.json").then((r) => r.json()).then((o) => { snap = parse(o); render(); })
    .catch(() => { $("stand").textContent = "Vorschau: keine Daten (demo-live.json fehlt)."; });
} else {
  ensureFb().catch((e) => { console.warn(e); toast("Verbindung fehlgeschlagen – später erneut versuchen.", 6000); });
}
