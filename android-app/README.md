# Tavolo Verde per Android (Bluetooth)

L'app Android mette `../index.html` dentro un'app Capacitor e aggiunge il gioco tra
telefoni via **Bluetooth LE**, senza Wi-Fi né internet.

- **Crea un tavolo**: il telefono diventa visibile via Bluetooth (fa da periferica GATT).
- **Unisciti**: l'app cerca i tavoli vicini; tocchi il nome dell'host e ti siedi.
- Il QR/WebRTC della versione web resta come alternativa.

Plugin nativo: `android/app/src/main/java/it/tavoloverde/app/TavoloBlePlugin.java`.
Lato pagina: il modulo `BT` in `index.html`, attivo solo dentro l'app.

## Build

GitHub Actions (`.github/workflows/android.yml`) compila l'APK a ogni push e lo pubblica
nella release `app-android`. In locale (serve l'Android SDK):

```sh
cd android-app
npm install
npm run sync
cd android && ./gradlew assembleDebug
```

La chiave `tavolo-debug.keystore` è una chiave di debug non segreta: serve solo perché
ogni nuova build si installi sopra la precedente.
