# Dokumentacja Techniczna — PhoneToLinux (Android)

> **Deklaracja Uprawnień Google Play:** Uzasadnienie uprawnień dla procesu weryfikacji Google Play znajduje się w pliku [GOOGLE_PLAY_PERMISSIONS_DECLARATION.md](GOOGLE_PLAY_PERMISSIONS_DECLARATION.md).  
> **English Version:** See [TECHNICAL_DOCUMENTATION.md](TECHNICAL_DOCUMENTATION.md).

---

## 1. Wstęp
**PhoneToLinux** to aplikacja na system Android (zoptymalizowana pod Android 11–17 oraz **LineageOS 24.0 / Fairphone 5**), działająca jako lokalny most (bridge) pomiędzy smartfonem a komputerem z systemem Linux (`phonetolinuxdesktop`) w sieci lokalnej (LAN).

Aplikacja uruchamia w tle usługę typu *foreground service*, która udostępnia klientowi desktopowemu funkcje telefonu:
- synchronizację i wysyłanie wiadomości SMS w czasie rzeczywistym,
- obsługę połączeń głosowych (powiadomienia, inicjowanie, odbieranie, rozłączanie) oraz routing audio Bluetooth,
- przekazywanie powiadomień systemowych,
- dostęp do listy kontaktów oraz informacji o urządzeniu i stanie baterii,
- zdalny dostęp do plików przez wbudowany serwer WebDAV,
- automatyczne wykrywanie w sieci lokalnej przez UDP.

Cała komunikacja odbywa się **wyłącznie w sieci lokalnej (LAN)**, bez udziału serwerów chmurowych.

---

## 2. Architektura Systemu

Projekt jest napisany w **Kotlinie 2.0.21** z interfejsem **Jetpack Compose** i opiera się na architekturze zorientowanej na usługi i wtyczki punktów końcowych (endpoints).

### Struktura modułów
- **`pl.stanislawtlolka.phonetolinux` (`MainActivity`, `SmsHandler`, `EndpointHandler`, `ContactsEndpoint`, `PingEndpoint`, `HttpUtils`)**: ekran startowy, kreator uprawnień, konfiguracja systemowa, logika bazy SMS oraz narzędzia HTTP/lokalizacji.
- **`pl.stanislawtlolka.phonetolinux.ui.theme`**: ekrany Jetpack Compose (`PairingScreen`, motyw Material 3).
- **`pl.stanislawtlolka.phonetolinux.service`**:
  - `PhoneServerService` — główna usługa foreground (HTTP + SSE + WebDAV + UDP + monitorowanie telefonii).
  - `NotificationBridgeService` — `NotificationListenerService` przechwytujący powiadomienia z aplikacji Telefon i Wiadomości.
  - `LineageNotificationClassifier` — klasyfikator powiadomień dostosowany m.in. do kanałów LineageOS 24.0 (`com.android.dialer`, `com.android.messaging`).
  - `SmsBroadcastReceiver` — odbiornik `SMS_RECEIVED` uzupełniający nasłuch powiadomień (działa także przy otwartej aplikacji Wiadomości na pierwszym planie).
- **`pl.stanislawtlolka.phonetolinux.endpoints`**: modularne punkty końcowe REST API.
- **`pl.stanislawtlolka.phonetolinux.server`**: wbudowany serwer `WebDavServer` (NanoHTTPD).
- **`pl.stanislawtlolka.phonetolinux.security`**: odkrywanie urządzeń `UdpDiscoveryServer` (HMAC-SHA256), `PairingManager`, `XSignature`.
- **`pl.stanislawtlolka.phonetolinux.network` & `data`**: klient Retrofit (`PairingApiService`) i modele DTO (`PairingRequest`).

---

## 3. Kluczowe Komponenty

### 3.1. `MainActivity`
Punkt wejściowy aplikacji z trzyetapowym przepływem:
1. **Uprawnienia runtime (`PermissionRequestScreen`)** — wymusza przyznanie wymaganych uprawnień dostosowanych do wersji API (w tym `ACCESS_LOCAL_NETWORK` na Androidzie 17 / API 37 oraz `BLUETOOTH_*`, `POST_NOTIFICATIONS`, `READ_MEDIA_*`).
2. **Parowanie (`PairingScreen`)** — wysyła żądanie `POST /pair/` z kodem PIN oraz metadanymi urządzenia (`DeviceInfoEndpoint.collectDeviceInfo`) do aplikacji desktopowej.
3. **Panel zarządzania (`MainScreen`)** — pokazuje stan usługi oraz wskaźniki integracji systemowej:
   - status dostępu do powiadomień (`enabled_notification_listeners`) ze skrótami do ustawień powiadomień oraz *Informacji o aplikacji* (kluczowe na LineageOS / Android 13–17 przy sideloadingu ze względu na „ograniczone ustawienia”),
   - status wyłączenia optymalizacji baterii (`isIgnoringBatteryOptimizations`).

### 3.2. `PhoneServerService`
Usługa foreground typu `connectedDevice`, zaprojektowana jako idempotentna przy wielokrotnym wywołaniu `onStartCommand`:
- **Serwer HTTP (port `5000`)**: gniazdo `ServerSocket` z `reuseAddress = true`, dopasowanie ścieżek REST API do zarejestrowanych wtyczek `EndpointHandler`.
- **Strumień zdarzeń SSE (`GET /sms_stream`)**: trwałe połączenie `text/event-stream; charset=UTF-8` z okresowym heartbeatem (`: ping`) i bezpiecznym serializowaniem ładunków przez `org.json.JSONObject`.
- **Deduplikacja zdarzeń**: okno deduplikacji (4 s dla SMS, 1,5 s dla zdarzeń połączeń) eliminujące duplikaty pomiędzy `SmsBroadcastReceiver`, `NotificationBridgeService` i `TelephonyCallback` oraz zapobiegające nadpisywaniu rozpoznanej nazwy dzwoniącego wartością `"Unknown"`.
- **Monitorowanie połączeń głosowych**:
  - `TelephonyCallback.CallStateListener` (Android 12+) oraz `PhoneStateListener` (starsze wersje),
  - dynamiczny odbiornik `ACTION_PHONE_STATE_CHANGED` (rejestrowany z flagą `ContextCompat.RECEIVER_EXPORTED`) odczytujący `EXTRA_INCOMING_NUMBER` i rozwiązujący nazwę kontaktu przez `ContactsContract.PhoneLookup`.
- **Serwer WebDAV (port `5001`)**: uruchamiany równolegle przez `WebDavServer`.
- **Odkrywanie UDP (port `8889`)**: `UdpDiscoveryServer` wspierany przez `WifiManager.MulticastLock`, dzięki czemu układ Wi-Fi (np. Qualcomm QCM6490 w Fairphone 5) nie gubi pakietów rozgłoszeniowych przy wygaszonym ekranie.

### 3.3. `NotificationBridgeService` i `LineageNotificationClassifier`
Rozszerza `NotificationListenerService` i interpretuje powiadomienia systemowe z uwzględnieniem specyfiki **LineageOS 24.0 (Android 17)** oraz innych aplikacji AOSP/firm trzecich:
- **LineageOS Dialer (`com.android.dialer`)**:
  - kanał `phone_incoming_call` → zdarzenie `incoming_call`,
  - kanał `phone_ongoing_call` → zdarzenie `call_active` (bez fałszywego ponownego wyzwalania `incoming_call`),
  - kanał `phone_missed_call`, poczta głosowa i nagrywanie rozmów → ignorowane,
  - odczyt nazwy dzwoniącego z `Notification.EXTRA_CALL_PERSON` (`CallStyle`, API 31+) z fallbackiem na `EXTRA_TITLE`,
  - śledzenie kluczy aktywnych powiadomień połączeń (`activeCallNotificationKeys`), aby `onNotificationRemoved` wysyłało `call_ended` wyłącznie po zakończeniu rzeczywistego połączenia.
- **LineageOS Messaging (`com.android.messaging`) i inne aplikacje SMS**:
  - ignorowanie powiadomień podsumowujących grupy (`FLAG_GROUP_SUMMARY`) oraz `CATEGORY_PROGRESS`,
  - odczyt najnowszej wiadomości z `Notification.EXTRA_MESSAGES` (`MessagingStyle`, z obsługą `sender_person` / `sender` / `text`) oraz fallbackiem na `EXTRA_TITLE` i `EXTRA_TEXT` / `EXTRA_BIG_TEXT`.

### 3.4. `SmsBroadcastReceiver`
Odbiornik dla `android.provider.Telephony.SMS_RECEIVED` (chroniony uprawnieniem `BROADCAST_SMS`):
- łączy segmenty wiadomości wieloczęściowych (multipart SMS) od tego samego nadawcy,
- zamienia numer na nazwę kontaktu (jeśli przyznano `READ_CONTACTS`),
- przekazuje wiadomość do `PhoneServerService.broadcastSms(...)`, zapewniając natychmiastowe dostarczanie SMS-ów na pulpit również wtedy, gdy aplikacja Wiadomości jest otwarta na pierwszym planie.

> **Uwaga dot. Androida 17 (API 37):** Android 17 wprowadza opóźnienie dostarczania standardowych SMS-ów z kodami OTP przez `SMS_RECEIVED` dla aplikacji niebędących domyślnym klientem SMS. Równoległe działanie `NotificationBridgeService` (nasłuch powiadomień) oraz `SmsBroadcastReceiver` z deduplikacją zapewnia niezawodne działanie w obu scenariuszach.

---

## 4. Komunikacja Sieciowa i Punkty Końcowe API

### 4.1. HTTP REST API (Port `5000`)

| Ścieżka | Metoda | Handler | Opis |
| :--- | :--- | :--- | :--- |
| `/ping` | `GET` | `PingEndpoint` | Weryfikacja dostępności serwera (`phonetolinux-server-found`). |
| `/device/info` | `GET` | `DeviceInfoEndpoint` | Zwraca JSON z tożsamością urządzenia (`deviceName`, `manufacturer`, `brand`, `model`, `deviceCode`, `androidVersion`) oraz stanem baterii (`batteryLevel`, `isCharging`). |
| `/contacts` | `GET` | `ContactsEndpoint` | Zwraca tablicę JSON kontaktów (`name`, `phone`) z bezpiecznym escapowaniem JSON. |
| `/conversations` | `GET` | `ConversationsEndpoint` | Lista ostatnich wątków SMS (`number`, `address`, `lastMessage`, `date`, `isRead`). |
| `/chathistory?number=...` | `GET` | `ChatHistoryEndpoint` | Historia wiadomości dla wskazanego numeru lub nazwy kontaktu (`text`, `isOutgoing`). |
| `/messages?address=...` | `GET` | `MessagesEndpoint` | Historia wiadomości dla wskazanego adresu/nadawcy. |
| `/send_sms?number=...&message=...` | `GET` | `SendSmsEndpoint` | Wysyłanie SMS-a (w tym wieloczęściowego) przez `SmsManager`. |
| `/delete_conversation?address=...` | `DELETE` | `DeleteConversationEndpoint` | Usuwanie wątku SMS dopasowanego po numerze lub identyfikatorze alfanumerycznym. |
| `/call?number=...` / `/call?action=answer\|end\|reject` | `GET` | `CallEndpoint` | Inicjowanie połączenia (`TelecomManager.placeCall`), odbieranie (`acceptRingingCall`) i kończenie (`endCall`) z fallbackiem zdarzeń multimedialnych. |
| `/bluetooth_audio?state=on\|off` | `GET` | `BluetoothAudioEndpoint` | Przełączanie routingu audio rozmów na zestaw Bluetooth (Android 12–17: `availableCommunicationDevices` + `setCommunicationDevice` / `clearCommunicationDevice` dla `TYPE_BLUETOOTH_SCO` i `TYPE_BLE_HEADSET`; starsze: legacy SCO). |
| `/sms_stream` | `GET` | `PhoneServerService` | Strumień Server-Sent Events (SSE) dla zdarzeń w czasie rzeczywistym. |

### 4.2. Zdarzenia SSE (`/sms_stream`)
Format każdej wiadomości: `data: <JSON>\n\n` (serializowane przez `JSONObject`):
- `{"event":"incoming_sms","sender":"...","message":"..."}`
- `{"event":"incoming_call","number":"..."}`
- `{"event":"call_active","number":"..."}`
- `{"event":"call_ended","number":""}`

### 4.3. Serwer WebDAV (Port `5001`)
`WebDavServer` (NanoHTTPD) obsługuje metody: `OPTIONS`, `HEAD`, `PROPFIND`, `GET`, `PUT`, `MKCOL`, `DELETE`:
- wątkowo bezpieczne formatowanie dat RFC 1123 (`ThreadLocal<SimpleDateFormat>`),
- escapowanie XML (`&`, `<`, `>`, `"`, `'`) oraz kodowanie procentowe ścieżek `<d:href>` (poprawna obsługa spacji i znaków specjalnych w Nautilusie, Dolphinie i Thunarze),
- ochrona przed atakami *path traversal* (kanoniczna walidacja ścieżki w obrębie pamięci współdzielonej),
- zwracanie `403 Forbidden` przy ograniczeniach Android Scoped Storage zamiast nieobsłużonych błędów `500`.

### 4.4. Odkrywanie UDP (Port `8889`)
`UdpDiscoveryServer` nasłuchuje komunikatów `DISCOVER_PHONETOLINUX_REQUEST:<NONCE>` i odpowiada `PHONETOLINUX_RESPONSE:<HMAC-SHA256>`.

---

## 5. Uprawnienia i Zgodność z Androidem 17 / LineageOS 24.0

### Sieć i łączność
- `INTERNET`, `ACCESS_NETWORK_STATE`, `ACCESS_WIFI_STATE`, `CHANGE_NETWORK_STATE`, `CHANGE_WIFI_STATE`, `CHANGE_WIFI_MULTICAST_STATE`
- `ACCESS_LOCAL_NETWORK` — **wymagane od Androida 17 (API 37 / LineageOS 24.0)** do komunikacji z urządzeniami w sieci lokalnej (LAN)
- `android:networkSecurityConfig="@xml/network_security_config"` oraz `android:usesCleartextTraffic="true"` — jawne zezwolenie na lokalny ruch HTTP w sieci LAN

### SMS, Kontakty i Telefonia
- `READ_SMS`, `RECEIVE_SMS`, `SEND_SMS`
- `READ_CONTACTS`
- `READ_PHONE_STATE`, `READ_CALL_LOG`, `CALL_PHONE`, `ANSWER_PHONE_CALLS`, `MANAGE_OWN_CALLS`

### Multimedia i Pamięć (zgodne z polityką Google Play / F-Droid)
- `READ_MEDIA_IMAGES`, `READ_MEDIA_VIDEO`, `READ_MEDIA_AUDIO`, `READ_MEDIA_VISUAL_USER_SELECTED`
- `READ_EXTERNAL_STORAGE` (maxSdkVersion 32), `WRITE_EXTERNAL_STORAGE` (maxSdkVersion 29)

### Usługi w tle, Bluetooth i Zasilanie
- `FOREGROUND_SERVICE`, `FOREGROUND_SERVICE_CONNECTED_DEVICE`, `POST_NOTIFICATIONS`, `USE_FULL_SCREEN_INTENT`
- `BIND_NOTIFICATION_LISTENER_SERVICE`
- `REQUEST_IGNORE_BATTERY_OPTIMIZATIONS`, `WAKE_LOCK`
- `MODIFY_AUDIO_SETTINGS`, `BLUETOOTH_CONNECT`, `BLUETOOTH_SCAN`, `BLUETOOTH_ADVERTISE` (oraz `BLUETOOTH`/`BLUETOOTH_ADMIN` dla API <= 30)

### Uwaga instalacyjna dla LineageOS (sideloading)
Przy ręcznej instalacji APK (poza Google Play/F-Droid) Android 13–17 blokuje domyślnie dostęp do powiadomień dla aplikacji z nieznanego źródła. Aby go odblokować:
1. Otwórz **Informacje o aplikacji** (skrót dostępny bezpośrednio na ekranie głównym PhoneToLinux).
2. Kliknij menu `⋮` w prawym górnym rogu → **Zezwól na ograniczone ustawienia**.
3. Włącz przełącznik w **Dostęp do powiadomień** oraz wyłącz optymalizację baterii.

---

## 6. Budowanie, ProGuard/R8 i Testy

### Stos technologiczny
- **Język:** Kotlin `2.0.21` (JVM Target `17`)
- **AGP / Gradle:** Android Gradle Plugin `8.7.3`, Gradle `8.11.1`
- **SDK:** `minSdk = 30` (Android 11), `compileSdk = 35`, `targetSdk = 36` (z obsługą runtime dla Android 17 / API 37)
- **Kluczowe biblioteki:** Jetpack Compose (BOM `2024.06.00`, Material 3), NanoHTTPD `2.3.1`, Retrofit `2.11.0`, Gson `2.11.0`, Kotlin Coroutines

### Reguły R8 / ProGuard (`app/proguard-rules.pro`)
W kompilacjach `release` (`isMinifyEnabled = true`, `isShrinkResources = true`) zachowywane są:
- pakiety NanoHTTPD (`fi.iki.elonen.**` oraz `org.nanohttpd.**`),
- klasy DTO serializowane przez Gson (`pl.stanislawtlolka.phonetolinux.data.**`, `DeviceInfoPayload`, `FileModel`) wraz z polami oznaczonymi `@SerializedName`.

### Testy jednostkowe i kompilacja
Projekt zawiera testy JUnit w `app/src/test/`:
- `LineageNotificationClassifierTest` — weryfikacja klasyfikacji kanałów LineageOS Dialer (`phone_incoming_call`, `phone_ongoing_call`, `phone_missed_call`) oraz Messaging (`messaging_channel`, `FLAG_GROUP_SUMMARY`),
- `WebDavServerUtilsTest` — weryfikacja escapowania XML i kodowania ścieżek URI WebDAV.

Przykładowe polecenie budowania i testowania:
```bash
./gradlew testDebugUnitTest assembleDebug
```
