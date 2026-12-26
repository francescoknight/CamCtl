# CamCtl

App Android per usare in rete locale, senza cloud, i faretti con telecamera Homsca / Homscam (GOSCAM).
Provata con il modello HSC600184. Progetto non ufficiale, non collegato al produttore.

## Funzioni

- Video in diretta 1080p o 640×480
- Registrazione MP4 con audio e foto
- Audio a due vie: ascolto dal vivo e voce verso la camera
- Luce, sorveglianza, rilevamento movimento e rumore
- Visione notturna, WDR, specchia, capovolgi, colori, registrazione su SD
- Configurazione guidata del Wi-Fi della camera
- Ricerca automatica della camera, anche se cambia indirizzo
- Aggiornamento dall'app

## Installazione

Serve Android 10 o successivo.

1. Dal telefono apri [l'ultima versione](https://github.com/francescoknight/CamCtl/releases/latest) e scarica `CamCtl.apk`.
2. Aprilo e consenti l'installazione da questa origine.
3. Collega il telefono alla stessa rete della camera e apri CamCtl.

All'avvio l'app controlla se c'è una nuova versione e chiede se installarla.

## Sicurezza

La camera accetta comandi da chiunque sia nella stessa rete, senza password. Non esporla su Internet.
L'app non invia dati a terzi: contatta la camera e, per gli aggiornamenti, GitHub.

## Compilazione

`build.ps1` compila e firma l'APK, `release.ps1` pubblica una versione. I requisiti sono all'inizio dei due file.
Gli aggiornamenti funzionano solo tra APK firmati con la stessa chiave.
