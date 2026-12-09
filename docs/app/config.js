// Firebase-Konfiguration der Web-App (siehe web/README.md). Kein Geheimnis: jede Web-App liefert diese Werte an
// den Browser aus; geschuetzt wird ueber die Firestore-Regeln. Leer = Vorschau-Modus mit demo-live.json.
//
// 1) Direkt unter dieser Zeile den ganzen Block "const firebaseConfig = { ... };" aus der Firebase-Konsole einfuegen:
const firebaseConfig = {
  apiKey: "AIzaSyCDAh2poxfOkVO5H4eDGgXEcYVuP-6bAGA",
  authDomain: "rb64-live.firebaseapp.com",
  projectId: "rb64-live",
  storageBucket: "rb64-live.firebasestorage.app",
  messagingSenderId: "228467734980",
  appId: "1:228467734980:web:ae8f47abd43389ec708c91",
  measurementId: "G-71J1W2CJR1"
};
// 2) Oeffentlichen Web-Push-Schluessel (Cloud Messaging > Web-Push-Zertifikate) zwischen die Anfuehrungszeichen:
const vapidKey = "BAPMviYvca4WcCg7cB4O7o6VPdMBgxqA23JroRa-yWRX1_n78I-5dK0sTH2wV0jHdQl8eUw2XCsFbKob785HRQU";

self.RB64_CONFIG = { firebase: typeof firebaseConfig !== "undefined" ? firebaseConfig : {}, vapidKey };
