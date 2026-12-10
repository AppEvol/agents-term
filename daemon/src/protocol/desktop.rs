//! Wire models of the virtual desktop (`/api/desktop`, the `desktop_status` event).

use serde::{Deserialize, Serialize};

/// Lifecycle of the daemon-managed virtual display. `unavailable` means the VM has no
/// supported display server installed; `DesktopStatus::detail` then says what to install.
// Variants carry no doc comments: the Kotlin generator only handles plain string enums.
#[cfg_attr(test, derive(schemars::JsonSchema))]
#[derive(Clone, Copy, Debug, Default, PartialEq, Eq, Hash, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum DesktopState {
    #[default]
    Unavailable,
    Stopped,
    Starting,
    Running,
}

/// Current state of the virtual desktop, as returned by `/api/desktop` and broadcast in
/// `desktop_status`.
#[cfg_attr(test, derive(schemars::JsonSchema))]
#[derive(Clone, Debug, Default, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct DesktopStatus {
    #[serde(default)]
    pub state: DesktopState,
    /// A sentence for the user: what is missing, why the last start failed, or what could not
    /// be started next to the display.
    #[serde(default)]
    pub detail: Option<String>,
    /// Screen size in pixels. Zero unless `state` is `running`.
    #[serde(default)]
    pub width: u16,
    #[serde(default)]
    pub height: u16,
    /// X display of the desktop (`:1`), for `DISPLAY`.
    #[serde(default)]
    pub display: Option<String>,
    /// Path of the X authority file, for `XAUTHORITY`.
    #[serde(default)]
    pub xauthority: Option<String>,
    /// DevTools endpoint of the managed browser (`http://127.0.0.1:9222`), when it is running.
    #[serde(default)]
    pub browser_debug_url: Option<String>,
}

/// Body of `POST /api/desktop/start`. Both fields are optional; they only apply when the
/// desktop is not running yet.
#[cfg_attr(test, derive(schemars::JsonSchema))]
#[derive(Debug, Default, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct DesktopStartRequest {
    #[serde(default)]
    pub width: Option<u16>,
    #[serde(default)]
    pub height: Option<u16>,
}
