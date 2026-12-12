# v1.5.3 — Final Phase 5: Testing, Security Hardening & Documentation

**Version:** `1.5.3` (`versionCode = 11`)  
**Scope:** Audit remediation on v1.5.2 + Final Phase 5 (Android JVM unit test suite & CI gating, transport/storage/crypto security hardening, and documentation sync).

---

## 1. Testing (Android + Backend + CI)

### Android JVM Unit Tests (`android/app/src/test/`)
Added JUnit 4 (`junit:junit:4.13.2`) and automated JVM unit test coverage for core domain & security logic:
- `SafetyRulesTest`: Verifies English & Bahasa Indonesia danger keywords always force `MANUAL_DANGER` even when Auto-Approve is ON, verifies low-risk gating, and tests CSV normalization/deduplication.
- `TicketQueueUseCaseTest`: Verifies guarded 7-state `TicketState.canTransition` (including `STAMPED` immutability), 4-eyes `canApprove` default enforcement, approval-gated queueing, 3-attempt exponential retry exhaustion, and room-owner anti-lockout.
- `MentionParserTest`: Verifies `@ai` co-manager/moderator fallback, `@all` disabled in DM rooms, provider-group routing (`@suno`, `@openai`, etc.), ambiguous name rejection, and `@name(provider)` disambiguation.
- `BackupLanOfferTest`: Verifies `BackupManager.LanOffer.parse()` valid codes, port bounds (`1..65535`), and short-token rejection.

### CI Pipeline (`.github/workflows/android_build.yml`)
- **Backend Unit Tests:** `python -m unittest discover -s backend/tests -v` + `test_broadcast_monitor_keepalive.py`.
- **Android Unit Tests (New):** `gradle :app:testDebugUnitTest --stacktrace` runs automatically on every push and PR before assembling the Debug APK.
- **Android APK Build:** `gradle :app:assembleDebug --stacktrace`.

---

## 2. Security Hardening

1. **Android Auto Backup Disabled (`AndroidManifest.xml`)**
   - `android:allowBackup="false"` prevents Room SQLite data (chat, knowledge, audit logs) from leaking via Android Auto Backup or `adb backup`. Backups are exclusively performed via passphrase-encrypted `BackupManager`.
2. **Network Security Config (`res/xml/network_security_config.xml`)**
   - Enforces HTTPS (`cleartextTrafficPermitted="false"`) and trusts **system CAs only** (blocking user-installed MITM CA certificates).
   - Permits cleartext strictly on loopback/emulator local dev hosts (`localhost`, `127.0.0.1`, `10.0.2.2`).
3. **Encrypted Backup & LAN Sync Hardening (`BackupManager.kt`, `EnterpriseViewModel.kt`)**
   - Export checkpoints WAL via Room's live writable database (`PRAGMA wal_checkpoint(TRUNCATE)`) instead of an `OPEN_READONLY` handle so recent transactions are never dropped.
   - Import closes the live `AppDatabase` before deleting `-wal`/`-shm` and replacing the DB file, and `EnterpriseViewModel.importBackup()` no longer writes to Room after restore.
   - `deriveKey()` clears the `PBEKeySpec` password buffer in `finally`.
   - LAN sync validates port range (`1..65535`), reads tokens with a strict 256-byte cap (`readBoundedToken`) to prevent LAN OOM/DoS, and compares tokens using constant-time `MessageDigest.isEqual`.
4. **ProGuard / R8 Hardening (`proguard-rules.pro`)**
   - Preserves Room entities, domain/remote DTOs, and Hilt `@EntryPoint` interfaces while stripping `Log.v`/`Log.d` calls in minified release builds.
5. **Proxy & Adapter Lifecycle Hardening (`EnterpriseViewModel.kt`, `AgentDao.kt`)**
   - `clearAgentProxy` and `clearAgentsForProxy` wipe all proxy columns (`proxyId`, `proxyHost`, `proxyPort`, `proxyUsername`, `proxyUrl`), remove `proxypass_<agentId>` from Keystore, and unregister the cached adapter in `AdapterRegistry` so updated `OkHttpClient` settings take effect immediately.

---

## 3. Audit Bug Fixes Included in v1.5.3

- **OfficeViewModel duplicate collector removed:** Eliminated the second `agentDao.allAgents().collect` that overwrote `OfficeUiState.agents` with empty `hasApiKey`/`isModerator`/`rolePrompt`/`modelName`/`proxyUrl` fields.
- **Unified ticket queueing & immediate worker trigger:** `queueTicketToAi()` now delegates to `queueTicket()` (ensuring `SafetyRules` + `EnterprisePrefs.autoApprove` are never bypassed) and `queueTicket()` calls `QueueWorker.enqueueNow(appContext)` immediately.
- **BootReceiver Hilt EntryPoint:** Replaced manual `Room.databaseBuilder` + hardcoded migration list with `EntryPointAccessors` (`BootReceiverEntryPoint`).
- **WebView ProxyController & StateFlow safety:** Replaced no-op `{}` executors with `Executor { it.run() }` and migrated `EnterpriseViewModel` mutations to atomic `_state.update { ... }`.
