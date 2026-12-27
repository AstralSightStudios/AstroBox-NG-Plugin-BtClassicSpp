use std::collections::HashMap;
use std::sync::{
    atomic::{AtomicBool, Ordering},
    Arc, Mutex,
};
use std::thread;
use std::time::Duration;

use anyhow::{Context, Result};
use log::{debug, error, info, warn};
use once_cell::sync::Lazy;

use windows::core::{BOOL, GUID, PCWSTR};
use windows::Win32::Devices::Bluetooth::{
    BluetoothAuthenticateDeviceEx, BluetoothFindDeviceClose, BluetoothFindFirstDevice,
    BluetoothFindFirstRadio, BluetoothFindNextDevice, BluetoothFindRadioClose, BluetoothGetDeviceInfo,
    BluetoothRegisterForAuthenticationEx, BluetoothRemoveDevice, BluetoothSendAuthenticationResponseEx,
    BluetoothUnregisterAuthentication, MITMProtectionNotRequired, AF_BTH,
    BLUETOOTH_AUTHENTICATE_RESPONSE, BLUETOOTH_AUTHENTICATE_RESPONSE_0,
    BLUETOOTH_AUTHENTICATION_CALLBACK_PARAMS, BLUETOOTH_AUTHENTICATION_METHOD_LEGACY,
    BLUETOOTH_AUTHENTICATION_METHOD_NUMERIC_COMPARISON, BLUETOOTH_AUTHENTICATION_METHOD_PASSKEY,
    BLUETOOTH_DEVICE_INFO, BLUETOOTH_DEVICE_SEARCH_PARAMS, BLUETOOTH_FIND_RADIO_PARAMS,
    BLUETOOTH_NUMERIC_COMPARISON_INFO,
    BLUETOOTH_PASSKEY_INFO, BLUETOOTH_PIN_INFO, HBLUETOOTH_DEVICE_FIND, SOCKADDR_BTH,
};
use windows::Win32::Foundation::{
    CloseHandle, GetLastError, ERROR_NO_MORE_ITEMS, ERROR_SUCCESS, FALSE, HANDLE, TRUE,
    WAIT_OBJECT_0,
};
use windows::Win32::Networking::WinSock::{
    closesocket, connect, recv, send, setsockopt, shutdown, socket, WSACleanup, WSAGetLastError,
    WSAStartup, INVALID_SOCKET, SD_BOTH, SEND_RECV_FLAGS, SOCKET, SOCK_STREAM, SOL_SOCKET,
    SO_SNDTIMEO, WSADATA, WSAEACCES, WSAETIMEDOUT, WSAEWOULDBLOCK,
};
use windows::Win32::System::Threading::{CreateEventW, SetEvent, WaitForSingleObject};

use crate::SPPDevice;

const BTHPROTO_RFCOMM: i32 = 3;
const RFCOMM_PORT_ANY: u32 = 0;

const SPP_SERVICE_CLASS_UUID: GUID = GUID::from_u128(0x00001101_0000_1000_8000_00805F9B34FB);
const SPP_UUID_CONNECT_RETRY_COUNT: usize = 3;
const SPP_SEND_TIMEOUT_MS: u32 = 20_000;

#[derive(Debug, thiserror::Error)]
#[error("connect failed with Win32 error {code}")]
struct WsaConnectError {
    code: i32,
}

type ConnectedCallback = dyn Fn() + Send + Sync + 'static;
type DataListener = dyn FnMut(Result<Vec<u8>, String>) + Send + 'static;
type SharedConnectedCallback = Arc<ConnectedCallback>;
type SharedDataListener = Arc<Mutex<Box<DataListener>>>;

struct OwnedHandle(HANDLE);

impl OwnedHandle {
    fn new(handle: HANDLE) -> Self {
        Self(handle)
    }

    fn raw(&self) -> HANDLE {
        self.0
    }

    fn is_invalid(&self) -> bool {
        self.0.is_invalid()
    }
}

impl Drop for OwnedHandle {
    fn drop(&mut self) {
        if !self.is_invalid() {
            unsafe {
                CloseHandle(self.0).ok();
            }
        }
    }
}

unsafe impl Send for OwnedHandle {}
unsafe impl Sync for OwnedHandle {}

struct DeviceFindHandle(HBLUETOOTH_DEVICE_FIND);

impl DeviceFindHandle {
    fn raw(&self) -> HBLUETOOTH_DEVICE_FIND {
        self.0
    }
}

impl Drop for DeviceFindHandle {
    fn drop(&mut self) {
        if !self.0.is_invalid() {
            unsafe {
                BluetoothFindDeviceClose(self.0).ok();
            }
        }
    }
}

fn bth_addr_to_string(addr: u64) -> String {
    let bytes = addr.to_be_bytes();
    format!(
        "{:02X}:{:02X}:{:02X}:{:02X}:{:02X}:{:02X}",
        bytes[2], bytes[3], bytes[4], bytes[5], bytes[6], bytes[7]
    )
}

fn string_to_bth_addr(addr_str: &str) -> Result<u64> {
    let parts: Vec<&str> = addr_str.split(':').collect();
    if parts.len() != 6 {
        corelib::bail_site!("Invalid Bluetooth address format: {}", addr_str);
    }
    let mut bytes = [0u8; 8];
    for i in 0..6 {
        bytes[7 - i] = u8::from_str_radix(parts[5 - i], 16)
            .with_context(|| format!("Invalid hex byte in address: {}", parts[5 - i]))?;
    }
    Ok(u64::from_be_bytes(bytes))
}

fn string_from_utf16_char_array(chars: &[u16]) -> String {
    let len = chars.iter().take_while(|&&c| c != 0).count();
    String::from_utf16_lossy(&chars[..len])
}

fn create_manual_reset_event() -> Result<Arc<OwnedHandle>> {
    let handle = unsafe { CreateEventW(None, TRUE.into(), FALSE.into(), PCWSTR::null())? };
    if handle.is_invalid() {
        corelib::bail_site!("CreateEventW returned an invalid handle");
    }
    Ok(Arc::new(OwnedHandle::new(handle)))
}

struct ConnectedThreadHandles {
    socket: SOCKET,
    read_thread_handle: Option<thread::JoinHandle<()>>,
    stop_flag: Arc<AtomicBool>,
    socket_close_lock: Arc<Mutex<()>>,
    connection_id: u64,
}

struct DisconnectedConnection {
    socket: SOCKET,
    read_thread_handle: Option<thread::JoinHandle<()>>,
    socket_close_lock: Arc<Mutex<()>>,
    connection_id: u64,
}

struct PerDeviceConnection {
    connected_device_info: Option<SPPDevice>,
    connection_handles: Option<ConnectedThreadHandles>,
    on_connected_callback: Option<SharedConnectedCallback>,
    data_listener_callback: Option<SharedDataListener>,
}

impl PerDeviceConnection {
    fn new() -> Self {
        Self {
            connected_device_info: None,
            connection_handles: None,
            on_connected_callback: None,
            data_listener_callback: None,
        }
    }
}

struct GlobalState {
    wsa_initialized: bool,
    scanned_devices: Vec<SPPDevice>,
    is_scanning: bool,
    scan_error: Option<String>,
    scan_stop_event: Option<Arc<OwnedHandle>>,
    scan_thread_handle: Option<thread::JoinHandle<()>>,
    // 只有与当前扫描编号一致的线程可写入设备列表和扫描结果。
    scan_generation: u64,
    connections: HashMap<String, PerDeviceConnection>,
    next_connection_id: u64,
}

impl GlobalState {
    fn new() -> Self {
        GlobalState {
            wsa_initialized: false,
            scanned_devices: Vec::new(),
            is_scanning: false,
            scan_error: None,
            scan_stop_event: None,
            scan_thread_handle: None,
            scan_generation: 0,
            connections: HashMap::new(),
            next_connection_id: 1,
        }
    }
}

static BT_STATE: Lazy<Arc<Mutex<GlobalState>>> =
    Lazy::new(|| Arc::new(Mutex::new(GlobalState::new())));

pub mod core {

    use super::*;

    fn normalized_fallback_channels(fallback_channels: &[u8]) -> Vec<u8> {
        let source: Vec<u8> = if fallback_channels.is_empty() {
            vec![5, 1]
        } else {
            fallback_channels.to_vec()
        };

        let mut out = Vec::new();
        for channel in source {
            if channel != 0 && !out.contains(&channel) {
                out.push(channel);
            }
        }
        if out.is_empty() {
            out.extend([5, 1]);
        }
        out
    }

    fn remember_scanned_device(
        state: &Arc<Mutex<GlobalState>>,
        device_info: &BLUETOOTH_DEVICE_INFO,
        log_prefix: &str,
        generation: u64,
    ) {
        let name_str = string_from_utf16_char_array(&device_info.szName);
        let address_str = bth_addr_to_string(unsafe { device_info.Address.Anonymous.ullLong });
        debug!(
            "{}: Name: '{}', Address: {}, Paired: {}, Connected: {}",
            log_prefix,
            name_str,
            address_str,
            device_info.fAuthenticated == TRUE,
            device_info.fConnected == TRUE
        );

        let dev = SPPDevice {
            name: Some(name_str),
            address: address_str,
        };
        match state.lock() {
            Ok(mut state_w) => {
                if state_w.scan_generation != generation {
                    debug!(
                        "Dropping device {} from stale scan thread (gen {} != {})",
                        dev.address, generation, state_w.scan_generation
                    );
                    return;
                }
                if !state_w
                    .scanned_devices
                    .iter()
                    .any(|d| d.address == dev.address)
                {
                    state_w.scanned_devices.push(dev.clone());
                    info!("Added new device to list: {}", dev.address);
                }
            }
            Err(_) => warn!("Failed to lock BT_STATE to remember scanned device"),
        }
    }

    // Windows 的设备查询无法中途取消，已停止的扫描线程可能仍在等待查询返回。
    fn reap_scan_thread(handle: thread::JoinHandle<()>) {
        thread::spawn(move || {
            handle
                .join()
                .unwrap_or_else(|e| warn!("Scan thread join error: {:?}", e));
            debug!("Scan thread reaped in background");
        });
    }

    fn init_winsock_if_needed() -> Result<()> {
        let mut state = BT_STATE
            .lock()
            .map_err(|_| corelib::anyhow_site!("Failed to lock BT_STATE for winsock init"))?;
        if !state.wsa_initialized {
            let mut wsa_data = WSADATA::default();
            let result = unsafe { WSAStartup(0x0202, &mut wsa_data) };
            if result != 0 {
                corelib::bail_site!("WSAStartup failed with error: {}", result);
            }
            state.wsa_initialized = true;
            info!("WinSock initialized.");
        }
        Ok(())
    }

    fn notify_data_listener(addr: &str, connection_id: u64, result: Result<Vec<u8>, String>) {
        let callback = match BT_STATE.lock() {
            Ok(state) => state.connections.get(addr).and_then(|connection| {
                // 同一地址重连后，旧连接的消息失效。
                connection
                    .connection_handles
                    .as_ref()
                    .filter(|handles| handles.connection_id == connection_id)
                    .and_then(|_| connection.data_listener_callback.clone())
            }),
            Err(_) => {
                warn!("Failed to lock BT_STATE for data listener callback");
                None
            }
        };

        if let Some(callback) = callback {
            match callback.lock() {
                Ok(mut cb) => cb(result),
                Err(_) => warn!("Data listener callback mutex is poisoned"),
            }
        }
    }

    fn close_disconnected_socket(disconnected: DisconnectedConnection) {
        let DisconnectedConnection {
            socket,
            read_thread_handle,
            socket_close_lock,
            connection_id,
        } = disconnected;

        if let Some(handle) = read_thread_handle {
            if thread::current().id() != handle.thread().id() {
                handle
                    .join()
                    .unwrap_or_else(|e| warn!("Read thread join error: {:?}", e));
            }
        }

        match socket_close_lock.lock() {
            Ok(_guard) => unsafe {
                if closesocket(socket) != 0 {
                    warn!(
                        "closesocket failed for connection {}: {}",
                        connection_id,
                        WSAGetLastError().0
                    );
                }
            },
            Err(_) => warn!(
                "Socket close lock poisoned for connection {}; socket may leak",
                connection_id
            ),
        };
    }

    fn finish_disconnect(disconnected: Option<DisconnectedConnection>) {
        if let Some(disconnected) = disconnected {
            close_disconnected_socket(disconnected);
        }
    }

    fn finish_disconnects(disconnected: Vec<DisconnectedConnection>) {
        for connection in disconnected {
            close_disconnected_socket(connection);
        }
    }

    pub fn bluetooth_stack_cleanup() {
        let (scan_stop_event_opt, scan_thread_handle_opt, disconnected, need_wsa_cleanup) = {
            let mut state = match BT_STATE.lock() {
                Ok(s) => s,
                Err(_) => {
                    warn!("Failed to lock BT_STATE for cleanup. WSA might not be cleaned up.");
                    return;
                }
            };

            let scan_thread_handle_opt = state.scan_thread_handle.take();
            let scan_stop_event_opt = if state.is_scanning || scan_thread_handle_opt.is_some() {
                state.is_scanning = false;
                state.scan_generation = state.scan_generation.wrapping_add(1);
                state.scan_stop_event.take()
            } else {
                None
            };

            let disconnected = disconnect_all_impl(&mut state);
            state.connections.clear();

            let need_wsa_cleanup = state.wsa_initialized;
            if need_wsa_cleanup {
                state.wsa_initialized = false;
            }

            (
                scan_stop_event_opt,
                scan_thread_handle_opt,
                disconnected,
                need_wsa_cleanup,
            )
        };

        if let Some(stop_event) = scan_stop_event_opt {
            unsafe {
                SetEvent(stop_event.raw()).ok();
            }
        }
        if let Some(handle) = scan_thread_handle_opt {
            reap_scan_thread(handle);
        }
        finish_disconnects(disconnected);
        if need_wsa_cleanup {
            unsafe { WSACleanup() };
            info!("WinSock cleaned up.");
        }
    }

    pub fn start_scan_impl() -> Result<()> {
        init_winsock_if_needed()?;
        stop_scan_impl()?;
        // 扫描前须确认 Windows 能访问至少一个蓝牙适配器。
        let params = BLUETOOTH_FIND_RADIO_PARAMS {
            dwSize: std::mem::size_of::<BLUETOOTH_FIND_RADIO_PARAMS>() as u32,
        };
        let mut radio_handle = HANDLE::default();
        let radio_find_handle = unsafe { BluetoothFindFirstRadio(&params, &mut radio_handle) }.context(
            "No accessible Windows Bluetooth radio; check the adapter, driver and radio state",
        )?;
        let radio_handle = OwnedHandle::new(radio_handle);
        unsafe { BluetoothFindRadioClose(radio_find_handle) }
            .context("Failed to close Bluetooth radio search")?;
        if radio_handle.is_invalid() {
            corelib::bail_site!("BluetoothFindFirstRadio returned an invalid radio handle");
        }

        // 每轮连续扫描独占停止信号和结果集。
        let state_clone_for_thread = Arc::clone(&BT_STATE);
        let mut state_guard = BT_STATE
            .lock()
            .map_err(|_| corelib::anyhow_site!("Failed to lock BT_STATE for start_scan"))?;

        if state_guard.is_scanning {
            info!("Scan already in progress.");
            return Ok(());
        }
        state_guard.scanned_devices.clear();
        state_guard.scan_error = None;

        let stop_event_handle = create_manual_reset_event()?;
        state_guard.scan_stop_event = Some(Arc::clone(&stop_event_handle));
        state_guard.is_scanning = true;
        state_guard.scan_generation = state_guard.scan_generation.wrapping_add(1);
        let scan_generation = state_guard.scan_generation;

        let stop_event_for_thread = Arc::clone(&stop_event_handle);

        state_guard.scan_thread_handle = Some(thread::spawn(move || {
            let stop_event_handle = stop_event_for_thread.raw();
            const INQUIRY_CYCLE_PAUSE_MS: u32 = 3000;
            let mut scan_error = None;

            // 停止信号在每轮查询前以及轮次间的等待期生效。
            'outer_scan_loop: loop {
                let initial_wait_result = unsafe { WaitForSingleObject(stop_event_handle, 0) };
                if initial_wait_result == WAIT_OBJECT_0 {
                    info!("Continuous scan: Stop signal received before new inquiry cycle.");
                    break 'outer_scan_loop;
                }

                // 同时收集系统已知设备和本轮新发现的设备。
                let params = BLUETOOTH_DEVICE_SEARCH_PARAMS {
                    dwSize: std::mem::size_of::<BLUETOOTH_DEVICE_SEARCH_PARAMS>() as u32,
                    fReturnAuthenticated: TRUE,
                    fReturnRemembered: TRUE,
                    fReturnUnknown: TRUE,
                    fReturnConnected: TRUE,
                    fIssueInquiry: TRUE,
                    cTimeoutMultiplier: 3,
                    hRadio: HANDLE::default(),
                };
                let mut device_info = BLUETOOTH_DEVICE_INFO {
                    dwSize: std::mem::size_of::<BLUETOOTH_DEVICE_INFO>() as u32,
                    ..Default::default()
                };

                info!(
                    "Continuous scan: Starting new inquiry cycle (timeout ~{}s)...",
                    params.cTimeoutMultiplier as f32 * 1.28
                );

                let find_handle_result =
                    unsafe { BluetoothFindFirstDevice(&params, &mut device_info) };

                let find_handle: HBLUETOOTH_DEVICE_FIND = match find_handle_result {
                    Ok(h) if !h.is_invalid() => h,
                    Ok(invalid_h) => {
                        let message = format!(
                            "BluetoothFindFirstDevice returned an invalid handle: {:?}. Win32 Error: {:?}",
                            invalid_h,
                            unsafe { GetLastError() }
                        );
                        error!("Continuous scan: {message}. Stopping discovery.");
                        scan_error = Some(message);
                        break 'outer_scan_loop;
                    }
                    Err(e) if e.code() == ERROR_NO_MORE_ITEMS.to_hresult() => {
                        // 本轮未发现设备时仍保留连续扫描。
                        debug!("Continuous scan: No devices found in this inquiry cycle.");
                        let pause_wait = unsafe {
                            WaitForSingleObject(stop_event_handle, INQUIRY_CYCLE_PAUSE_MS)
                        };
                        if pause_wait == WAIT_OBJECT_0 {
                            break 'outer_scan_loop;
                        }
                        continue 'outer_scan_loop;
                    }
                    Err(e) => {
                        let message = format!("BluetoothFindFirstDevice failed: {e:?}");
                        error!("Continuous scan: {message}. Stopping discovery.");
                        scan_error = Some(message);
                        break 'outer_scan_loop;
                    }
                };
                // 首个设备随查询句柄返回，后续结果由同一句柄逐个枚举。
                let find_handle = DeviceFindHandle(find_handle);

                remember_scanned_device(
                    &state_clone_for_thread,
                    &device_info,
                    "Continuous scan found",
                    scan_generation,
                );

                'inner_device_loop: loop {
                    let inner_wait_result = unsafe { WaitForSingleObject(stop_event_handle, 0) };
                    if inner_wait_result == WAIT_OBJECT_0 {
                        info!("Continuous scan: Stop signal received during inner device loop.");
                        break 'outer_scan_loop;
                    }

                    device_info = BLUETOOTH_DEVICE_INFO {
                        dwSize: std::mem::size_of::<BLUETOOTH_DEVICE_INFO>() as u32,
                        ..Default::default()
                    };

                    match unsafe { BluetoothFindNextDevice(find_handle.raw(), &mut device_info) } {
                        Ok(_) => {
                            remember_scanned_device(
                                &state_clone_for_thread,
                                &device_info,
                                "Continuous scan found next",
                                scan_generation,
                            );
                        }
                        Err(e) => {
                            if e.code() == ERROR_NO_MORE_ITEMS.to_hresult() {
                                debug!(
                                    "Continuous scan: BluetoothFindNextDevice: No more items in this cycle."
                                );
                            } else {
                                let message = format!("BluetoothFindNextDevice failed: {e:?}");
                                error!("Continuous scan: {message}. Stopping discovery.");
                                scan_error = Some(message);
                                break 'outer_scan_loop;
                            }
                            break 'inner_device_loop;
                        }
                    }
                }
                info!("Continuous scan: Finished one inquiry cycle.");

                let pause_wait_result =
                    unsafe { WaitForSingleObject(stop_event_handle, INQUIRY_CYCLE_PAUSE_MS) };
                if pause_wait_result == WAIT_OBJECT_0 {
                    info!("Continuous scan: Stop signal received during pause between cycles.");
                    break 'outer_scan_loop;
                }
            }

            // 扫描任务重启后，旧线程无权改写新一轮的结束状态。
            info!("Continuous Bluetooth device scan thread finished.");
            if let Ok(mut state_w) = state_clone_for_thread.lock() {
                if state_w.scan_generation == scan_generation {
                    state_w.is_scanning = false;
                    state_w.scan_error = scan_error;
                }
            } else {
                warn!("Failed to lock BT_STATE when scan thread finished");
            }
        }));
        Ok(())
    }

    pub fn stop_scan_impl() -> Result<()> {
        stop_scan_inner(false)
    }

    // 建立 RFCOMM 连接前须等待当前蓝牙查询结束。
    fn stop_scan_and_wait() -> Result<()> {
        stop_scan_inner(true)
    }

    fn stop_scan_inner(wait: bool) -> Result<()> {
        let (stop_event_opt, thread_handle_opt) = {
            let mut state = BT_STATE
                .lock()
                .map_err(|_| corelib::anyhow_site!("Failed to lock BT_STATE for stop_scan"))?;

            if !state.is_scanning && state.scan_thread_handle.is_none() {
                return Ok(());
            }

            let stop_evt = state.scan_stop_event.take();
            let th_handle = state.scan_thread_handle.take();
            state.is_scanning = false;
            state.scan_generation = state.scan_generation.wrapping_add(1);
            (stop_evt, th_handle)
        };

        if let Some(stop_event) = stop_event_opt {
            info!("Signaling scan thread to stop...");
            unsafe { SetEvent(stop_event.raw()).context("Failed to set scan stop event")? };
        }

        if let Some(handle) = thread_handle_opt {
            if wait {
                info!("Waiting for scan thread to join...");
                handle
                    .join()
                    .map_err(|e| corelib::anyhow_site!("Failed to join scan thread: {:?}", e))?;
                info!("Scan thread joined successfully.");
            } else {
                reap_scan_thread(handle);
            }
        }

        Ok(())
    }

    pub fn get_scanned_devices_impl() -> Result<Vec<SPPDevice>> {
        let state = BT_STATE.lock().map_err(|_| {
            corelib::anyhow_site!("Failed to lock BT_STATE for get_scanned_devices")
        })?;
        if let Some(error) = &state.scan_error {
            corelib::bail_site!("Bluetooth discovery failed: {error}");
        }
        Ok(state.scanned_devices.clone())
    }

    /// 返回 Windows 配对记录中的经典蓝牙地址和设备名称。
    pub fn paired_bluetooth_devices() -> Vec<(String, String)> {
        let params = BLUETOOTH_DEVICE_SEARCH_PARAMS {
            dwSize: std::mem::size_of::<BLUETOOTH_DEVICE_SEARCH_PARAMS>() as u32,
            fReturnAuthenticated: TRUE,
            fReturnConnected: TRUE,
            ..Default::default()
        };
        let mut device = BLUETOOTH_DEVICE_INFO {
            dwSize: std::mem::size_of::<BLUETOOTH_DEVICE_INFO>() as u32,
            ..Default::default()
        };
        let Ok(search) = (unsafe { BluetoothFindFirstDevice(&params, &mut device) }) else {
            return Vec::new();
        };
        let search = DeviceFindHandle(search);
        let mut found = Vec::new();
        loop {
            if device.fAuthenticated == TRUE {
                let address = bth_addr_to_string(unsafe { device.Address.Anonymous.ullLong });
                let name = string_from_utf16_char_array(&device.szName);
                found.push((address, name));
            }
            if unsafe { BluetoothFindNextDevice(search.raw(), &mut device) }.is_err() {
                break;
            }
        }
        found
    }

    /// 手表的配对记录归属于建立绑定的本机蓝牙适配器。
    pub fn paired_watch(address: &str) -> Result<(String, String)> {
        use windows::Win32::Devices::Bluetooth::{
            BLUETOOTH_RADIO_INFO, BluetoothFindNextRadio, BluetoothGetRadioInfo,
        };
        let remote = string_to_bth_addr(address)?;
        let params = BLUETOOTH_FIND_RADIO_PARAMS {
            dwSize: std::mem::size_of::<BLUETOOTH_FIND_RADIO_PARAMS>() as u32,
        };
        let mut handle = HANDLE::default();
        let search = unsafe { BluetoothFindFirstRadio(&params, &mut handle) }
            .context("无法访问 Windows 蓝牙适配器")?;
        let result = loop {
            let radio = OwnedHandle::new(handle);
            let mut local = BLUETOOTH_RADIO_INFO {
                dwSize: std::mem::size_of::<BLUETOOTH_RADIO_INFO>() as u32,
                ..Default::default()
            };
            let mut info = BLUETOOTH_DEVICE_INFO {
                dwSize: std::mem::size_of::<BLUETOOTH_DEVICE_INFO>() as u32,
                ..Default::default()
            };
            info.Address.Anonymous.ullLong = remote;
            if unsafe { BluetoothGetDeviceInfo(Some(radio.raw()), &mut info) } == ERROR_SUCCESS.0
                && info.fAuthenticated == TRUE
                && unsafe { BluetoothGetRadioInfo(radio.raw(), &mut local) } == ERROR_SUCCESS.0
            {
                break Ok((
                    bth_addr_to_string(unsafe { local.address.Anonymous.ullLong }),
                    string_from_utf16_char_array(&info.szName),
                ));
            }
            if unsafe { BluetoothFindNextRadio(search, &mut handle) }.is_err() {
                break Err(anyhow::anyhow!("未找到手表配对记录。在 Windows 蓝牙设置中配对手表后重试。"));
            }
        };
        unsafe { BluetoothFindRadioClose(search) }.context("无法结束蓝牙适配器搜索")?;
        result
    }

    /// OPPO Watch S 通过指定的 RFCOMM 服务标识打开加密通道。
    pub fn open_watch_service(address: &str, uuid: [u8; 16]) -> Result<std::net::TcpStream> {
        use std::os::windows::io::FromRawSocket;
        let service = u128::from_be_bytes(uuid);
        anyhow::ensure!(
            matches!(service,
                0x0000aaff_0000_1000_8000_00805f9b34fb |
                0xa49ebb15_cb06_495c_9f4f_bb80a90cdf00 |
                0xa49eaa15_cb06_495c_9f4f_bb80a90cdf00),
            "不支持此手表服务"
        );
        init_winsock_if_needed()?;
        stop_scan_and_wait()?;
        paired_watch(address)?;
        let socket = attempt_connect(string_to_bth_addr(address)?, Some(GUID::from_u128(service)), None)?;
        // 连接成功后，流独占套接字并负责关闭句柄。
        Ok(unsafe { std::net::TcpStream::from_raw_socket(socket.0 as _) })
    }

    fn attempt_connect(
        device_addr: u64,
        service_guid: Option<GUID>,
        port_channel: Option<u32>,
    ) -> Result<SOCKET> {
        // 指定服务标识时，Windows 根据服务记录解析 RFCOMM 通道号。
        let mut sockaddr = SOCKADDR_BTH {
            addressFamily: AF_BTH,
            btAddr: device_addr,
            serviceClassId: GUID::default(),
            port: 0,
        };

        if let Some(guid) = service_guid {
            sockaddr.serviceClassId = guid;
            sockaddr.port = RFCOMM_PORT_ANY;
        } else if let Some(ch) = port_channel {
            sockaddr.port = ch;
        } else {
            corelib::bail_site!(
                "Either service_guid or port_channel must be specified for connect attempt"
            );
        }

        let sock = unsafe { socket(AF_BTH.into(), SOCK_STREAM.into(), BTHPROTO_RFCOMM.into())? };
        if sock == INVALID_SOCKET {
            corelib::bail_site!("Failed to create socket: {}", unsafe {
                WSAGetLastError().0
            });
        }

        // 手表专用服务要求在发起连接前启用链路加密。
        if service_guid.is_some_and(|id| id != SPP_SERVICE_CLASS_UUID) {
            use windows::Win32::Devices::Bluetooth::{SOL_RFCOMM, SO_BTH_ENCRYPT};
            let enabled = 1u32.to_ne_bytes();
            let result = unsafe {
                setsockopt(sock, SOL_RFCOMM as i32, SO_BTH_ENCRYPT as i32, Some(&enabled))
            };
            if result != 0 {
                let code = unsafe { WSAGetLastError().0 };
                unsafe { closesocket(sock) };
                anyhow::bail!("无法启用手表蓝牙连接加密（错误码 {code}）");
            }
        }

        let log_service_class_id = sockaddr.serviceClassId;
        let log_port = sockaddr.port;
        info!(
            "Attempting to connect to addr {} with service_guid {:032X} and port/channel {}",
            bth_addr_to_string(device_addr),
            log_service_class_id.to_u128(),
            log_port
        );

        // 连接失败时保留原始错误码，配对流程据此识别认证请求。
        let connect_result = unsafe {
            connect(
                sock,
                &sockaddr as *const SOCKADDR_BTH as _,
                std::mem::size_of::<SOCKADDR_BTH>() as i32,
            )
        };
        if connect_result != 0 {
            let err_code = unsafe { WSAGetLastError().0 };
            unsafe { closesocket(sock) };
            let bail_service_class_id = sockaddr.serviceClassId;
            let bail_port = sockaddr.port;
            return Err(
                anyhow::Error::new(WsaConnectError { code: err_code }).context(format!(
                    "Connection failed for service {:032X}/port {}",
                    bail_service_class_id.to_u128(),
                    bail_port
                )),
            );
        }
        let success_service_class_id = sockaddr.serviceClassId;
        let success_port = sockaddr.port;
        info!(
            "Successfully connected using service {:032X}/port {}",
            success_service_class_id.to_u128(),
            success_port
        );

        // 发送超时涵盖等待对端补充 RFCOMM 发送额度的时间。
        let timeout_bytes = SPP_SEND_TIMEOUT_MS.to_ne_bytes();
        let setopt_result =
            unsafe { setsockopt(sock, SOL_SOCKET, SO_SNDTIMEO, Some(&timeout_bytes)) };
        if setopt_result != 0 {
            warn!("Failed to set SO_SNDTIMEO: {}", unsafe {
                WSAGetLastError().0
            });
        }
        Ok(sock)
    }

    struct ConnectSequenceFailure {
        auth_required: bool,
        last_error: Option<anyhow::Error>,
    }

    impl ConnectSequenceFailure {
        fn note(&mut self, e: anyhow::Error) {
            if e.downcast_ref::<WsaConnectError>()
                .is_some_and(|w| w.code == WSAEACCES.0)
            {
                self.auth_required = true;
            }
            self.last_error = Some(e);
        }
    }

    fn try_connect_sequence(
        target_bth_addr: u64,
        addr_str: &str,
        fallback_channels: &[u8],
    ) -> std::result::Result<SOCKET, ConnectSequenceFailure> {
        let mut failure = ConnectSequenceFailure {
            auth_required: false,
            last_error: None,
        };

        for attempt in 1..=SPP_UUID_CONNECT_RETRY_COUNT {
            match attempt_connect(target_bth_addr, Some(SPP_SERVICE_CLASS_UUID), None) {
                Ok(sock) => return Ok(sock),
                Err(e) => {
                    warn!(
                        "SPP Service UUID attempt {}/{} failed for {}: {:?}",
                        attempt, SPP_UUID_CONNECT_RETRY_COUNT, addr_str, e
                    );
                    failure.note(e);
                    if attempt < SPP_UUID_CONNECT_RETRY_COUNT {
                        thread::sleep(Duration::from_millis(250 * attempt as u64));
                    }
                }
            }
        }

        info!(
            "Windows RFCOMM fallback channel attempt order for {}: {:?}",
            addr_str, fallback_channels
        );
        for channel in fallback_channels {
            warn!(
                "Trying RFCOMM channel {} for {} after SPP UUID failure...",
                channel, addr_str
            );
            match attempt_connect(target_bth_addr, None, Some(*channel as u32)) {
                Ok(sock) => return Ok(sock),
                Err(e) => {
                    warn!(
                        "RFCOMM Channel {} failed for {}: {:?}",
                        channel, addr_str, e
                    );
                    failure.note(e);
                }
            }
        }

        Err(failure)
    }

    // 配对回调仅在目标设备的认证请求期间有效。
    unsafe extern "system" fn auto_accept_auth_callback(
        _pvparam: *const std::ffi::c_void,
        pauthcallbackparams: *const BLUETOOTH_AUTHENTICATION_CALLBACK_PARAMS,
    ) -> BOOL {
        if pauthcallbackparams.is_null() {
            return FALSE;
        }
        let params = &*pauthcallbackparams;

        let mut response = BLUETOOTH_AUTHENTICATE_RESPONSE::default();
        response.bthAddressRemote = params.deviceInfo.Address;
        response.authMethod = params.authenticationMethod;
        response.negativeResponse = 0;

        match params.authenticationMethod {
            BLUETOOTH_AUTHENTICATION_METHOD_NUMERIC_COMPARISON => {
                response.Anonymous = BLUETOOTH_AUTHENTICATE_RESPONSE_0 {
                    numericCompInfo: BLUETOOTH_NUMERIC_COMPARISON_INFO {
                        NumericValue: params.Anonymous.Numeric_Value,
                    },
                };
            }
            BLUETOOTH_AUTHENTICATION_METHOD_PASSKEY => {
                response.Anonymous = BLUETOOTH_AUTHENTICATE_RESPONSE_0 {
                    passkeyInfo: BLUETOOTH_PASSKEY_INFO {
                        passkey: params.Anonymous.Passkey,
                    },
                };
            }
            BLUETOOTH_AUTHENTICATION_METHOD_LEGACY => {
                let mut pin_info = BLUETOOTH_PIN_INFO::default();
                pin_info.pin[..4].copy_from_slice(b"0000");
                pin_info.pinLength = 4;
                response.Anonymous = BLUETOOTH_AUTHENTICATE_RESPONSE_0 { pinInfo: pin_info };
            }
            _ => {}
        }

        let send_result = BluetoothSendAuthenticationResponseEx(None, &response);
        if send_result != ERROR_SUCCESS.0 {
            warn!(
                "BluetoothSendAuthenticationResponseEx failed: {} (method {:?})",
                send_result, params.authenticationMethod
            );
        } else {
            info!(
                "Auto-confirmed pairing request (method {:?})",
                params.authenticationMethod
            );
        }
        TRUE
    }

    fn pair_device_headless(device_info: &mut BLUETOOTH_DEVICE_INFO, addr_str: &str) -> Result<()> {
        let mut reg_handle: isize = 0;
        let reg_result = unsafe {
            BluetoothRegisterForAuthenticationEx(
                Some(device_info as *const BLUETOOTH_DEVICE_INFO),
                &mut reg_handle,
                Some(auto_accept_auth_callback),
                None,
            )
        };
        if reg_result != ERROR_SUCCESS.0 {
            warn!(
                "BluetoothRegisterForAuthenticationEx failed for {} (error {}); pairing may fall back to the system wizard",
                addr_str, reg_result
            );
        }

        let auth_result = unsafe {
            BluetoothAuthenticateDeviceEx(None, None, device_info, None, MITMProtectionNotRequired)
        };

        if reg_result == ERROR_SUCCESS.0 {
            if let Err(e) = unsafe { BluetoothUnregisterAuthentication(reg_handle) } {
                warn!("BluetoothUnregisterAuthentication failed: {:?}", e);
            }
        }

        if auth_result == ERROR_SUCCESS.0 || auth_result == ERROR_NO_MORE_ITEMS.0 {
            info!(
                "Headless pairing finished for {} (result {})",
                addr_str, auth_result
            );
            thread::sleep(Duration::from_millis(500));
            let refresh_result = unsafe { BluetoothGetDeviceInfo(None, device_info) };
            if refresh_result != ERROR_SUCCESS.0 {
                warn!(
                    "BluetoothGetDeviceInfo refresh after pairing for {} failed: {}",
                    addr_str, refresh_result
                );
            }
            Ok(())
        } else {
            corelib::bail_site!(
                "BluetoothAuthenticateDeviceEx failed for {}: {}",
                addr_str,
                auth_result
            );
        }
    }

    fn normalize_addr(addr: &str) -> Result<(u64, String)> {
        let bth_addr = string_to_bth_addr(addr)?;
        Ok((bth_addr, bth_addr_to_string(bth_addr)))
    }

    fn is_connected(connection: &PerDeviceConnection) -> bool {
        connection.connected_device_info.is_some() && connection.connection_handles.is_some()
    }

    fn disconnect_internal(connection: &mut PerDeviceConnection) -> Option<DisconnectedConnection> {
        let disconnected = if let Some(handles) = connection.connection_handles.take() {
            info!(
                "Disconnecting connection {} socket {:?}",
                handles.connection_id, handles.socket
            );
            handles.stop_flag.store(true, Ordering::Release);
            unsafe {
                if shutdown(handles.socket, SD_BOTH) != 0 {
                    warn!("socket shutdown failed: {}", WSAGetLastError().0);
                }
            }
            Some(DisconnectedConnection {
                socket: handles.socket,
                read_thread_handle: handles.read_thread_handle,
                socket_close_lock: handles.socket_close_lock,
                connection_id: handles.connection_id,
            })
        } else {
            None
        };
        connection.connected_device_info = None;
        if disconnected.is_some() {
            info!("Disconnected.");
        }
        disconnected
    }

    fn disconnect_connection(
        state: &mut GlobalState,
        addr: &str,
    ) -> Option<DisconnectedConnection> {
        state
            .connections
            .get_mut(addr)
            .and_then(disconnect_internal)
    }

    fn disconnect_all_impl(state: &mut GlobalState) -> Vec<DisconnectedConnection> {
        let mut disconnected = Vec::new();
        for connection in state.connections.values_mut() {
            if let Some(connection) = disconnect_internal(connection) {
                disconnected.push(connection);
            }
        }
        disconnected
    }

    pub fn connect_impl(addr_str: &str, fallback_channels: &[u8]) -> Result<bool> {
        // 同一蓝牙地址的连接请求共用已建立的 SPP 通道。
        let (target_bth_addr, addr_key) = normalize_addr(addr_str)?;
        init_winsock_if_needed()?;
        stop_scan_and_wait()?;
        let fallback_channels = normalized_fallback_channels(fallback_channels);

        {
            let state = BT_STATE
                .lock()
                .map_err(|_| corelib::anyhow_site!("Failed to lock BT_STATE for connect"))?;
            if state.connections.get(&addr_key).is_some_and(is_connected) {
                info!("Already connected to this device.");
                return Ok(true);
            }
        }

        let mut device_info_struct = BLUETOOTH_DEVICE_INFO {
            dwSize: std::mem::size_of::<BLUETOOTH_DEVICE_INFO>() as u32,
            ..Default::default()
        };
        device_info_struct.Address.Anonymous.ullLong = target_bth_addr;

        let get_device_info_err = unsafe { BluetoothGetDeviceInfo(None, &mut device_info_struct) };
        if get_device_info_err != ERROR_SUCCESS.0 {
            debug!(
                "BluetoothGetDeviceInfo for {} failed (code {}); device not remembered by Windows, proceeding with direct connect",
                addr_key, get_device_info_err
            );
        } else {
            info!(
                "Device {} name: '{}', authenticated: {}",
                addr_key,
                string_from_utf16_char_array(&device_info_struct.szName),
                device_info_struct.fAuthenticated == TRUE
            );
        }

        // 只有 SPP 连接返回认证错误时才启动系统配对。
        let mut connect_outcome =
            try_connect_sequence(target_bth_addr, &addr_key, &fallback_channels);

        if let Err(ref failure) = connect_outcome {
            if failure.auth_required {
                warn!(
                    "Peer {} requires authentication (WSAEACCES); pairing headlessly and retrying",
                    addr_key
                );
                if device_info_struct.fAuthenticated == TRUE {
                    // 已配对设备拒绝认证时，重新配对会替换原绑定记录。
                    let remove_result =
                        unsafe { BluetoothRemoveDevice(&device_info_struct.Address) };
                    info!(
                        "Removed stale bond for {} (result {})",
                        addr_key, remove_result
                    );
                }
                if let Err(e) = pair_device_headless(&mut device_info_struct, &addr_key) {
                    warn!("Headless pairing failed for {}: {:?}", addr_key, e);
                }
                connect_outcome =
                    try_connect_sequence(target_bth_addr, &addr_key, &fallback_channels);
            }
        }

        let sock = connect_outcome.map_err(|failure| {
            corelib::anyhow_site!(
                "SPP Service UUID and fallback RFCOMM channels failed for {}: {:?}",
                addr_key,
                failure.last_error
            )
        })?;
        info!("SPP Connection successful to {}", addr_key);

        let stop_flag = Arc::new(AtomicBool::new(false));
        let socket_close_lock = Arc::new(Mutex::new(()));
        let device_info = SPPDevice {
            name: Some(string_from_utf16_char_array(&device_info_struct.szName)),
            address: addr_key.clone(),
        };

        // 每次建立连接都分配新编号，零值保留。
        let (connected_callback, displaced_connection) = match BT_STATE.lock() {
            Ok(mut state) => {
                let connection_id = state.next_connection_id;
                state.next_connection_id = state.next_connection_id.wrapping_add(1);
                if state.next_connection_id == 0 {
                    state.next_connection_id = 1;
                }
                let (connected_callback, displaced_connection) = {
                    let connection = state
                        .connections
                        .entry(addr_key.clone())
                        .or_insert_with(PerDeviceConnection::new);
                    // 重连时沿用该地址已注册的连接和数据回调。
                    let registered_on_connected = connection.on_connected_callback.clone();
                    let registered_data_listener = connection.data_listener_callback.clone();
                    let displaced_connection = disconnect_internal(connection);
                    connection.on_connected_callback = registered_on_connected;
                    connection.data_listener_callback = registered_data_listener;
                    connection.connection_handles = Some(ConnectedThreadHandles {
                        socket: sock,
                        read_thread_handle: None,
                        stop_flag: Arc::clone(&stop_flag),
                        socket_close_lock: Arc::clone(&socket_close_lock),
                        connection_id,
                    });
                    connection.connected_device_info = Some(device_info);
                    (
                        connection.on_connected_callback.clone(),
                        displaced_connection,
                    )
                };
                (connected_callback, displaced_connection)
            }
            Err(_) => {
                unsafe { closesocket(sock) };
                return Err(corelib::anyhow_site!(
                    "Failed to lock BT_STATE post connection"
                ));
            }
        };

        // 旧连接的清理与新连接的通知均在释放全局锁后执行。
        finish_disconnect(displaced_connection);
        if let Some(callback) = connected_callback {
            callback();
        }
        Ok(true)
    }

    pub fn get_connected_device_info_impl(addr: &str) -> Result<Option<SPPDevice>> {
        let (_, addr_key) = normalize_addr(addr)?;
        let state = BT_STATE.lock().map_err(|_| {
            corelib::anyhow_site!("Failed to lock BT_STATE for get_connected_device_info")
        })?;
        Ok(state
            .connections
            .get(&addr_key)
            .and_then(|connection| connection.connected_device_info.clone()))
    }

    pub fn get_max_send_len_impl(addr: &str) -> Result<Option<usize>> {
        let _ = normalize_addr(addr)?;
        Ok(None)
    }

    pub fn on_connected_impl(addr: &str, cb: Box<dyn Fn() + Send + Sync + 'static>) -> Result<()> {
        let (_, addr_key) = normalize_addr(addr)?;
        let cb: SharedConnectedCallback = Arc::from(cb);
        let should_call_now = {
            let mut state = BT_STATE
                .lock()
                .map_err(|_| corelib::anyhow_site!("Failed to lock BT_STATE for on_connected"))?;
            let connection = state
                .connections
                .entry(addr_key)
                .or_insert_with(PerDeviceConnection::new);
            let should_call_now = connection.connected_device_info.is_some();
            connection.on_connected_callback = Some(Arc::clone(&cb));
            should_call_now
        };
        if should_call_now {
            cb();
        }
        Ok(())
    }

    pub fn set_data_listener_impl(
        addr: &str,
        cb: Box<dyn FnMut(Result<Vec<u8>, String>) + Send + 'static>,
    ) -> Result<()> {
        let (_, addr_key) = normalize_addr(addr)?;
        let mut state = BT_STATE
            .lock()
            .map_err(|_| corelib::anyhow_site!("Failed to lock BT_STATE for set_data_listener"))?;
        let connection = state
            .connections
            .entry(addr_key)
            .or_insert_with(PerDeviceConnection::new);
        connection.data_listener_callback = Some(Arc::new(Mutex::new(cb)));
        Ok(())
    }

    pub fn start_subscription_impl(addr: &str) -> Result<()> {
        let (_, addr_key) = normalize_addr(addr)?;
        // 订阅归属于当前连接编号，每条连接只保留一个读取线程。
        let (sock_copy, stop_flag, connection_id) = {
            let state_guard = BT_STATE.lock().map_err(|_| {
                corelib::anyhow_site!(
                    "Failed to lock BT_STATE for start_subscription (initial check)"
                )
            })?;
            let connection = state_guard.connections.get(&addr_key).ok_or_else(|| {
                corelib::anyhow_site!("Not connected. Cannot start subscription.")
            })?;
            let handles = connection.connection_handles.as_ref().ok_or_else(|| {
                corelib::anyhow_site!("Not connected. Cannot start subscription.")
            })?;
            if handles.read_thread_handle.is_some() {
                warn!("Subscription already active or read thread handle exists.");
                return Ok(());
            }
            (
                handles.socket,
                Arc::clone(&handles.stop_flag),
                handles.connection_id,
            )
        };

        let state_clone_for_thread = Arc::clone(&BT_STATE);
        let stop_flag_for_thread = Arc::clone(&stop_flag);
        let addr_for_thread = addr_key.clone();
        let read_thread_handle = thread::spawn(move || {
            info!(
                "Read thread started for connection {} socket {:?}",
                connection_id, sock_copy
            );
            let mut buffer = [0u8; 1024];

            loop {
                if stop_flag_for_thread.load(Ordering::Acquire) {
                    info!(
                        "Read thread received stop signal before recv for connection {}.",
                        connection_id
                    );
                    break;
                }

                // 本地主动关闭套接字时，零字节返回不触发远端断开通知。
                let bytes_received = unsafe { recv(sock_copy, &mut buffer, SEND_RECV_FLAGS(0)) };

                if bytes_received > 0 {
                    let data = buffer[..bytes_received as usize].to_vec();
                    notify_data_listener(&addr_for_thread, connection_id, Ok(data));
                } else if bytes_received == 0 {
                    if stop_flag_for_thread.load(Ordering::Acquire) {
                        info!(
                            "Read thread observed local shutdown for connection {}.",
                            connection_id
                        );
                    } else {
                        info!("Connection closed by peer (socket {:?}).", sock_copy);
                        notify_data_listener(
                            &addr_for_thread,
                            connection_id,
                            Err("Connection closed by peer".to_string()),
                        );
                    }
                    break;
                } else {
                    let error_code = unsafe { WSAGetLastError() };
                    if stop_flag_for_thread.load(Ordering::Acquire) {
                        info!(
                            "recv stopped after local shutdown for connection {}: {}",
                            connection_id, error_code.0
                        );
                        break;
                    }
                    // 暂无可读数据时保持订阅，其他接收错误结束当前连接。
                    if error_code.0 == WSAEWOULDBLOCK.0 {
                        thread::sleep(Duration::from_millis(10));
                        continue;
                    }
                    error!(
                        "recv failed with error: {} (socket {:?})",
                        error_code.0, sock_copy
                    );
                    notify_data_listener(
                        &addr_for_thread,
                        connection_id,
                        Err(format!("Socket error: {}", error_code.0)),
                    );
                    break;
                }
            }

            info!(
                "Read thread stopped for connection {} socket {:?}",
                connection_id, sock_copy
            );

            // 套接字句柄可能被复用，清理时连接编号也必须匹配。
            let disconnected = match state_clone_for_thread.lock() {
                Ok(mut st_lock) => {
                    let owns_current_connection = st_lock
                        .connections
                        .get(&addr_for_thread)
                        .and_then(|connection| connection.connection_handles.as_ref())
                        .is_some_and(|handles| {
                            handles.connection_id == connection_id && handles.socket == sock_copy
                        });
                    if owns_current_connection {
                        disconnect_connection(&mut st_lock, &addr_for_thread)
                    } else {
                        None
                    }
                }
                Err(_) => {
                    warn!("Failed to lock BT_STATE when read thread stopped");
                    None
                }
            };
            finish_disconnect(disconnected);
        });

        // 线程启动期间设备可能已经重连，只有原连接能接收此订阅。
        let mut read_thread_handle = Some(read_thread_handle);
        let mut state_guard = BT_STATE.lock().map_err(|_| {
            corelib::anyhow_site!("Failed to lock BT_STATE for start_subscription (update handle)")
        })?;
        let installed = state_guard
            .connections
            .get_mut(&addr_key)
            .and_then(|connection| connection.connection_handles.as_mut())
            .is_some_and(|handles| {
                if handles.socket == sock_copy
                    && handles.connection_id == connection_id
                    && handles.read_thread_handle.is_none()
                {
                    handles.read_thread_handle = read_thread_handle.take();
                    true
                } else {
                    false
                }
            });
        if installed {
            info!("Subscription started successfully.");
        } else {
            stop_flag.store(true, Ordering::Release);
            unsafe {
                if shutdown(sock_copy, SD_BOTH) != 0 {
                    warn!(
                        "socket shutdown failed after subscription race: {}",
                        WSAGetLastError().0
                    );
                }
            }
            drop(state_guard);
            if let Some(handle) = read_thread_handle {
                handle
                    .join()
                    .unwrap_or_else(|e| warn!("Read thread join error after race: {:?}", e));
            }
            warn!("Could not start subscription, state might have changed or connection is different.");
        }
        Ok(())
    }

    pub fn send_impl(addr: &str, data: &[u8]) -> Result<()> {
        let (_, addr_key) = normalize_addr(addr)?;
        // 发送请求绑定到发起时的连接，重连后旧请求失效。
        let (socket, stop_flag, socket_close_lock) = {
            let state = BT_STATE
                .lock()
                .map_err(|_| corelib::anyhow_site!("Failed to lock BT_STATE for send"))?;
            let connection = state
                .connections
                .get(&addr_key)
                .ok_or_else(|| corelib::anyhow_site!("Not connected. Cannot send data."))?;
            let handles = connection
                .connection_handles
                .as_ref()
                .ok_or_else(|| corelib::anyhow_site!("Not connected. Cannot send data."))?;
            (
                handles.socket,
                Arc::clone(&handles.stop_flag),
                Arc::clone(&handles.socket_close_lock),
            )
        };

        if stop_flag.load(Ordering::Acquire) {
            corelib::bail_site!("Connection is closing. Cannot send data.");
        }

        let _close_guard = socket_close_lock
            .lock()
            .map_err(|_| corelib::anyhow_site!("Socket close lock poisoned during send"))?;

        if stop_flag.load(Ordering::Acquire) {
            corelib::bail_site!("Connection is closing. Cannot send data.");
        }

        // 同一数据包分多次写入时，发送锁覆盖整个写入过程。
        let mut total_sent = 0;
        while total_sent < data.len() {
            let sent = unsafe { send(socket, &data[total_sent..], SEND_RECV_FLAGS(0)) };
            if sent > 0 {
                total_sent += sent as usize;
            } else {
                let err_code = unsafe { WSAGetLastError().0 };
                // 发送失败后由读取线程统一处理断开和资源释放。
                unsafe {
                    let _ = shutdown(socket, SD_BOTH);
                }
                if err_code == WSAETIMEDOUT.0 {
                    corelib::bail_site!(
                        "send timed out after {}ms; connection torn down",
                        SPP_SEND_TIMEOUT_MS
                    );
                }
                corelib::bail_site!("send failed with error {}; connection torn down", err_code);
            }
        }
        Ok(())
    }

    pub fn disconnect_impl(addr: &str) -> Result<()> {
        let (_, addr_key) = normalize_addr(addr)?;
        let disconnected = {
            let mut state = BT_STATE
                .lock()
                .map_err(|_| corelib::anyhow_site!("Failed to lock BT_STATE for disconnect"))?;
            let disconnected = disconnect_connection(&mut state, &addr_key);
            // 主动断开时同时注销该地址的回调。
            state.connections.remove(&addr_key);
            disconnected
        };
        finish_disconnect(disconnected);
        Ok(())
    }
}

pub fn cleanup_bluetooth_resources() {
    core::bluetooth_stack_cleanup();
}
