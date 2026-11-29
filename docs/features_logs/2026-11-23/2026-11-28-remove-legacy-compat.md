# Remove legacy backward-compatibility code ([#240](https://github.com/AppEvol/agents-term/issues/240))

- **VM daemon (`daemon-rs/`)**:
  - Removed retired `herdr-mobile.service` disabling, `herdr-mobile/start-daemon.sh` crontab pruning, `/proc` Python/Node legacy daemon killing, and `AGENTSTERM_KEEP_LEGACY`.
  - Removed unused `app_state_cli` / `app-state-cli` / `agents-term-app-cli` symlink dispatch and undocumented `HERDR_PORT` / `AGENT_TERMINAL_HOST` env fallbacks.
  - Switched `pairing_uri()` to emit `agentsterm://connect?...` instead of `herdr://connect?...`.
  - Removed lenient float-timestamp deserializers (`de_*_lenient`), `AttachmentRef::Object` untagged parsing, missing-`state` `tabs.jsonl` fallback, `prior_session_usage_for_tab()` message-history backfill, and legacy `agy` result-only usage & flat `access_token` fallbacks.
- **Android app (`app/`)**:
  - Removed pre-self-update SSH update fallback (`onUpdateLegacySsh`, `openOrStartUpdate(onFallbackSsh)`, and legacy SSH outdated-daemon UI/copy), while preserving initial SSH Auto-Setup and breakglass SSH rollback.
  - Removed `SettingsStore.migrateLegacyConnectionIfNeeded()` and the pre-Rust parent-directory probing fallback in `resolveInitialDirectoryListing()`.
- **Docker E2E (`e2e/`, `scripts/`)**:
  - Removed the `vm-minimal` Docker target alias and standardized callers on `vm-ubuntu-2404`, and updated `fake-bin/agy` to emit per-step usage.
