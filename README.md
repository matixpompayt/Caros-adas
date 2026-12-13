# CAR OS ADAS

Asystent kierowcy dla radia Android (TopWay TS / Junsun, Android 10) z kamerą USB (UVC).

- **FCW** – ostrzeganie przed kolizją (czas do zderzenia liczony z tempa „rośnięcia” auta w obrazie)
- **LDW** – pilnowanie pasa (od ustawionej prędkości)
- **Odstęp** – za mały odstęp czasowy (< 0,8 s powyżej 50 km/h)
- **Piesi / rowerzyści** w torze jazdy
- **Stop & go** – auto przed tobą ruszyło

Tylko ostrzega (dźwięk + obraz). Nie zastępuje uwagi kierowcy.

## Nowe w 0.1-beta
- **Test z filmu** (⚙ → Obraz z kamery): nagranie z jazdy odtwarzane jak kamera, prędkość ustawiasz na pasku TEST.
- **Automatyczna kalibracja** horyzontu z linii pasa (jedź prosto środkiem pasa, od 30 km/h).
- **Zielone światło – ruszaj**: stoisz na czerwonym, zapala się zielone.
- **Wykrywanie**: Szybki (SSD MobileNet) / Dokładny (EfficientDet-Lite0) / Auto, opcjonalnie na GPU.

## Źródło obrazu
⚙ → Obraz z kamery: **Auto** (kamera USB, gdy podłączona, inaczej tylna kamera telefonu), **Kamera USB**, **Telefon**.

## Wersje i aktualizacje
Wersja `0.1-betaN` – N rośnie z każdym buildem (`gradle.properties`: `adasVersion`, `adasBeta`, `betaBase`).
Każdy push na `main` = nowe wydanie (prerelease) w GitHub Releases. Aplikacja sprawdza je sama (⚙ → Aktualizacje),
pobiera APK i uruchamia instalator – jak CAR OS. Nowa wersja główna: zmień `adasVersion` i ustaw `betaBase` na numer ostatniego builda.

## Budowanie
GitHub Actions: push na `main` → model pobierany przez `tools/get_model.sh` → APK w Releases.
Lokalnie (Android Studio): najpierw `bash tools/get_model.sh`.

## Prędkość z CAR OS (OBD)
Domyślnie z GPS. CAR OS może podawać prędkość z OBD broadcastem:

```kotlin
context.sendBroadcast(Intent("pl.mati.caros.SPEED").putExtra("kmh", speedKmh.toFloat()))
```
(co ~0,5 s; dane starsze niż 3 s są ignorowane i ADAS wraca do GPS)

## Kolor akcentu z CAR OS
Wygląd jak CAR OS (motyw „Ciemny”). Akcent domyślnie turkusowy, CAR OS może podać swój:

```kotlin
context.sendBroadcast(Intent("pl.mati.caros.THEME").putExtra("accent", Prefs.accent.value))
```

## Kalibracja
⚙ → linie horyzontu i maski + prowadnice pasa 3,5 m i odległości 5/10/20/30 m.
Na prostej, auto na środku pasa: horyzont i kąt widzenia ustaw tak, żeby prowadnice pokryły się z liniami na drodze,
wysokość kamery zmierz miarką.
