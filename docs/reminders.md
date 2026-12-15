# Notes & Reminders (Agent Guide)

AgentsTerm includes a persistent Keep-style **Notes & Reminders** store managed by `agentsterm-daemon`. Every note can optionally carry a multi-rule reminder schedule (delivered on the phone as a standard notification or a Clock-style ringing alarm) and own attached images or self-contained HTML artifacts.

Always interact with notes and reminders through `agentsterm-daemon reminder` (never edit files under `~/.agents-term/reminders/` directly). Run `agentsterm-daemon reminder --help` or `agentsterm-daemon reminder <command> --help` for exact flags.

## Data Model & Storage

Permanent notes and their media live **on the phone** (offline-capable and portable across hosts). The VM daemon under `$HOME/.agents-term/reminders/` (overridable via `AGENTSTERM_HOME`) stores **only temporary working copies** for notes currently checked out to an open agent tab or awaiting phone handoff acknowledgement:

- `notes.jsonl` — temporary checked-out and pending-handoff notes (`0600`, one JSON `ReminderNote` per line, max `1000` notes). Once detached/closed and acknowledged by the phone (`POST /api/reminders/{id}/ack-handoff`), the host removes its temporary copy.
- `pending_deletes.json` — IDs of notes deleted by an agent tab whose deletion has not yet been acknowledged by the phone.
- `media/` — temporary copies of attached images and HTML artifacts (`0700` dir, `0600` files, max `16` items per note, `8 MB` per image, `2 MB` per HTML artifact) until synced to the phone and acknowledged on handoff.

### `ReminderNote` Fields

- **Identity & content:** `id` (`note_<hex>`), `title` (required, ≤ 200 chars), `body` (Markdown, ≤ 256 KB), `status` (`"active"` | `"completed"` | `"archived"`), `pinned` (bool), `tags` (string array, ≤ 32 unique tags), `location` (optional string), `durationMinutes` (optional integer used for conflict overlap detection; defaults to `30` min when omitted), `metadata` (optional `string -> string` map, ≤ 64 entries).
- **Media (`media[]`):** `NoteMediaItem` entries with `id` (`med_<hex>`), `kind` (`"image"` | `"html_artifact"`), `name`, `title?`, `mimeType`, `bytes`, `sha256`, `createdAt`.
- **Scheduling & delivery:** `schedule` (optional `ReminderSchedule`; omit for a plain note), `alert` (`AlertConfig`), `snoozedUntilMs?`, `lastTriggeredAtMs?`, `lastDismissedAtMs?`, `occurrenceCount`, plus daemon-computed `nextTriggerAtMs?` and `scheduleSummary?`.
- **Ownership & provenance:** `lockedByTabId?` (open agent tab holding the exclusive write lock), `sourceTabId?`, `sourceMessageId?`, `createdAt`, `updatedAt`.

## Lock & Visibility Model

1. **Full live read visibility when phone is connected:** Every agent in every tab can read, list, search, inspect upcoming occurrences, and run conflict checks across **all** phone notes and host checkouts via live daemon-to-phone WebSocket RPC (`PhoneNotesRequest` / `PhoneNotesResponse`). When the phone is offline/disconnected, read queries fall back to currently checked-out host notes and flag `phoneOffline: true`.
2. **Strict attached-only writes (temporary checkout):** An agent tab can only edit, attach/remove media on, complete/archive, or delete notes that are **checked out and locked to that tab** (`lockedByTabId == $AGENTSTERM_TAB_ID`).
   - Editing an unlocked note from an agent tab fails with `409` (`note_not_attached`). Ask the user to attach the note to this tab via `+` → **Notes** or **Agent edit**.
   - Editing a note locked by another open tab fails with `409` (`note_locked`, naming the owning tab).
3. **Auto-attach on create:** Creating a new note from an agent tab automatically attaches and locks that note to the creating tab (`sourceTabId = $AGENTSTERM_TAB_ID`) and streams it to the phone immediately.
4. **Autosave & safe handoff lifecycle:** Human edits in the phone UI autosave directly to the phone store (no manual Save or Preview toggle) and work fully offline. While a note is locked by an open tab, it is read-only in the phone's Notes UI and updates live as the agent edits; alarm/notification acknowledgements (`dismiss`, `snooze`, `complete`) remain allowed. Closing the tab or detaching the note unlocks it on the host; once the phone saves the final revision and any new media and sends `ack-handoff`, the host deletes its temporary copy. Reviving a closed tab strips `attachedNoteIds` so revived tabs never steal locks.

## Schedule & Alert Schema

Run `agentsterm-daemon reminder schema` to print the canonical schema at any time.

### `ReminderSchedule`

| Field | Required | Description |
| :--- | :--- | :--- |
| `timezone` | Yes | Valid IANA timezone ID (e.g. `"America/Denver"`, `"America/Los_Angeles"`, `"UTC"`). |
| `rules` | Yes | Non-empty array of `ScheduleRule` objects (1..32 rules). Multiple rules merge onto one deduplicated chronological timeline. |
| `startDate` | No | Inclusive start date (`"YYYY-MM-DD"`) in `timezone`. |
| `endDate` | No | Inclusive end date (`"YYYY-MM-DD"`) in `timezone`. Must be `>= startDate` when both are set. |
| `maxOccurrences` | No | Maximum total occurrences before the series completes. |
| `excludeDates` | No | Array of `"YYYY-MM-DD"` local dates skipped without ending the series (e.g. holidays). |

### `ScheduleRule` Variants (`"type"` tag)

All wall-clock times use 24-hour `"HH:MM"` strings in `timezone`. `interval` defaults to `1` (`1..=366`).

| `type` | Fields | Behavior |
| :--- | :--- | :--- |
| `"once"` | `date` (`"YYYY-MM-DD"`), `time` (`"HH:MM"`) | Single one-shot trigger. |
| `"dates"` | `entries`: `[{"date": "YYYY-MM-DD", "time": "HH:MM"}, ...]` | Explicit irregular date/time list. |
| `"daily"` | `interval?`, `times`: `["HH:MM", ...]` | Every `interval` days at each listed time. |
| `"weekly"` | `interval?`, `days`: `["mon"\|"tue"\|"wed"\|"thu"\|"fri"\|"sat"\|"sun"]`, `times`: `["HH:MM", ...]` | Every `interval` weeks on matching weekdays. |
| `"monthly_day"` | `interval?`, `daysOfMonth`: `[1..31 \| -1]`, `times`: `["HH:MM", ...]` | Every `interval` months on those days (`-1` = last day of month; values beyond month length clamp to the last day). |
| `"monthly_nth_weekday"` | `interval?`, `nth`: `1..5 \| -1`, `weekday`: `"mon".."sun"`, `times`: `["HH:MM", ...]` | Every `interval` months on the `nth` occurrence of `weekday` (`-1` = last occurrence in the month). |
| `"yearly"` | `interval?`, `month`: `1..12`, `day`: `1..31`, `times`: `["HH:MM", ...]` | Every `interval` years on `month`/`day` (Feb 29 clamps to Feb 28 in non-leap years). |

**Determinism rules:**
- **DST:** Spring-forward nonexistent local times shift forward by the gap; fall-back repeated times use the earlier offset.
- **Intervals > 1:** Anchor from `startDate` when set (for `weekly`, Monday of the anchor week), otherwise `2026-01-01`.

### `AlertConfig` (`alert`)

| Field | Default | Description |
| :--- | :--- | :--- |
| `alertType` | `"notification"` | `"notification"` (standard Android notification with Done / Snooze / Open actions) or `"alarm"` (Clock-style full-screen ringing alarm over lock screen). |
| `snoozeMinutes` | `10` | Default snooze duration in minutes. |
| `autoSilenceMinutes` | `10` | Safety timeout before an unanswered alarm stops ringing and leaves a missed-alarm notification. |
| `vibrate` | `true` | Whether to vibrate when firing. |
| `leadMinutes` | `[]` | Optional advance heads-up notification offsets in minutes before the main trigger (e.g. `[15, 60]`). |

### Concrete Example: Summer Camp Pickup

3:00 PM Tue & Thu plus 5:00 PM Fri, June 15 – August 14, excluding July 4, delivered as a ringing alarm with a 15-minute heads-up:

```json
{
  "title": "Summer camp pickup",
  "body": "Pick up at North Entrance. Bring signed pickup card on Fridays.",
  "tags": ["camp", "kids"],
  "location": "Boulder Community Park — North Entrance",
  "durationMinutes": 30,
  "schedule": {
    "timezone": "America/Denver",
    "startDate": "2026-06-15",
    "endDate": "2026-08-14",
    "excludeDates": ["2026-07-04"],
    "rules": [
      {
        "type": "weekly",
        "interval": 1,
        "days": ["tue", "thu"],
        "times": ["15:00"]
      },
      {
        "type": "weekly",
        "interval": 1,
        "days": ["fri"],
        "times": ["17:00"]
      }
    ]
  },
  "alert": {
    "alertType": "alarm",
    "snoozeMinutes": 10,
    "autoSilenceMinutes": 10,
    "vibrate": true,
    "leadMinutes": [15]
  }
}
```

## CLI Reference (`agentsterm-daemon reminder`)

The daemon automatically injects `$AGENTSTERM_TAB_ID` (and `$AGENTSTERM_MESSAGE_ID`) into every spawned agent process. `agentsterm-daemon reminder` reads these environment variables automatically and sends `sourceTabId` (on `create`) and `actorTabId` (on mutations) to the daemon HTTP API, enforcing strict attached-only write locks without extra flags. Pass `--json` for machine-readable JSON output.

### Read Commands (Allowed From Any Tab)

```bash
agentsterm-daemon reminder list                  # List all notes and reminders (supports status/tag/type filters)
agentsterm-daemon reminder get <note_id>         # Fetch one note with full body, schedule, and media metadata
agentsterm-daemon reminder search <query>        # Search titles, bodies, tags, and locations across all notes
agentsterm-daemon reminder upcoming              # Expand upcoming scheduled occurrences & active snoozes
agentsterm-daemon reminder conflicts ...         # Check a proposed schedule JSON against all active reminders
agentsterm-daemon reminder schema                # Print the canonical ReminderSchedule / AlertConfig JSON schema
```

### Write Commands (Strict Lock Enforced via `$AGENTSTERM_TAB_ID`)

```bash
agentsterm-daemon reminder create ...            # Create a note/reminder (auto-attaches & locks to current tab)
agentsterm-daemon reminder update <note_id> ...  # Edit title, body, schedule, alert, tags, location, etc. (must be locked to this tab)
agentsterm-daemon reminder complete <note_id>    # Mark a reminder completed (must be locked to this tab)
agentsterm-daemon reminder archive <note_id>     # Archive a note/reminder (must be locked to this tab)
agentsterm-daemon reminder delete <note_id>      # Delete a note and its owned media (must be locked to this tab)
agentsterm-daemon reminder snooze <note_id> ...  # Snooze a reminder (uses ack; allowed even when locked)
agentsterm-daemon reminder attach-image <note_id> --file <path>
agentsterm-daemon reminder attach-artifact <note_id> --artifact <artifact_id>
agentsterm-daemon reminder attach-artifact <note_id> --html-file <path>
```

> **Note:** Attached notes for the current tab are also injected into each turn prompt inside an `<attached_notes>` block with their IDs, titles, status, schedule summaries, media lists, and body excerpts.

## Conflict Detection Workflow

Before creating or modifying any scheduled reminder, always check for both **time conflicts** and **semantic conflicts**:

1. **Inspect existing schedules & context notes:**
   - Run `agentsterm-daemon reminder upcoming` over the target date window to see all scheduled events.
   - Run `agentsterm-daemon reminder list` (or `search`) to check unscheduled notes that may affect availability (e.g. vacation plans, travel itineraries, school holidays, appointments noted in plain text).
2. **Run deterministic conflict detection:**
   - Run `agentsterm-daemon reminder conflicts` with the proposed `ReminderSchedule` JSON (and `durationMinutes` / `ignoreNoteId` when editing an existing note).
   - The daemon expands both the proposed schedule and all `active` scheduled reminders over a bounded horizon (default `60` days, max `366` days) and flags:
     - `overlap` (`gapMinutes == 0`): intervals `[start, start + duration)` intersect (default duration `30` min if unset).
     - `proximity` (`0 < gapMinutes < bufferMinutes`): back-to-back events tighter than the buffer (default `15` min).
3. **Create or update & surface conflicts:**
   - `create` and `update` run conflict detection by default and return any detected `conflicts[]` alongside the saved note (or reject with `409 schedule_conflict` when strict conflict checking is requested).
   - Always report any time overlaps, tight proximity warnings, or semantic conflicts (such as overlapping travel dates in another note) clearly to the user and offer adjustments (`excludeDates`, shifted times, or alert changes).
