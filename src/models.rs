use serde::{Deserialize, Serialize};

#[derive(Debug, Clone, Deserialize, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct SPPDevice {
    pub name: Option<String>,
    pub address: String,
}

#[derive(Debug, Deserialize, Serialize)]
pub struct ConnectArg {
    pub addr: String,
    pub remove_bond: bool,
    #[serde(default)]
    pub fallback_channels: Vec<u8>,
}

#[derive(Debug, Deserialize, Serialize)]
pub struct ConnectResult {
    pub ret: bool,
    #[cfg(target_os = "android")]
    #[serde(default)]
    pub pairing_failed: bool,
    #[cfg(target_os = "android")]
    #[serde(default)]
    pub bond_before: Option<i32>,
    #[cfg(target_os = "android")]
    #[serde(default)]
    pub bond_after: Option<i32>,
    #[cfg(target_os = "android")]
    #[serde(default)]
    pub unpair_attempted: Option<bool>,
    #[cfg(target_os = "android")]
    #[serde(default)]
    pub unpair_succeeded: Option<bool>,
    #[cfg(target_os = "android")]
    #[serde(default)]
    pub candidate: Option<String>,
}

#[derive(Debug, Deserialize, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct GetScannedDevicesResult {
    pub ret: Vec<SPPDevice>,
}

#[derive(Debug, Deserialize, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct SetDataListenerResult {
    pub ret: String,
    pub err: Option<String>,
}

#[derive(Debug, Deserialize, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct SPPSendPayload {
    pub b64data: String,
}

#[derive(Debug, Deserialize, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct GetMaxSendLenResult {
    pub ret: Option<usize>,
}
