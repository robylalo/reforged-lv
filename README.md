# ReForged LV

App personale (PWA) per tracciare le sedute in palestra: schede per esercizio, kg e ripetizioni per serie, timer di recupero, contatore presenze e riepilogo da condividere.

Si installa da Chrome su Android (menu ⋮ > Installa app) e funziona anche offline. I dati restano sul telefono: usa "Salva backup" nello Storico.

La scheda è incorporata in `index.html`; se ne può caricare una nuova (.json) dallo Storico.

## Oggi

Schermata giornaliera: proteine e acqua (con tasti rapidi), sonno, passi, calorie bruciate in allenamento, calorie mangiate, peso, vita, serie di giorni a obiettivo e ultimi 7 giorni. Dati a mano o da file CSV/JSON (export di Connessione Salute o di MyFitnessPal).

## App Android (`app-android/`)

Stessa app impacchettata con Capacitor, in più legge da Connessione Salute passi, sonno, calorie attive e degli allenamenti, peso e i pasti che MyFitnessPal scrive in Salute. L'APK lo costruisce GitHub Actions (`.github/workflows/android.yml`) e, su `main`, lo pubblica in https://github.com/robylalo/reforged-lv/releases/download/android/reforged-lv.apk.

- Firma: keystore PKCS12 (alias `reforged`) fuori dal repo, nei secret `REFORGED_KEYSTORE_B64` (file in base64) e `REFORGED_KEY_PASS`. Stessa chiave per sempre, altrimenti gli aggiornamenti non si installano.
- In locale: `cd app-android && npm ci && npm run sync`, poi `android/gradlew assembleRelease` (serve Android SDK).
- I dati dell'app Android sono separati da quelli della PWA: per passare, Salva backup nella PWA e Ripristina nell'app.
