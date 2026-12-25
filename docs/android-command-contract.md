# Android 蓝牙插件命令契约

本文档冻结 `src-tauri/plugins/btclassic-spp` 的 Android 端公共 Tauri 命令契约，确保传输层重写完全兼容 `src/mobile.rs` 与上层 `modules/bluetooth/src/stdimp.rs`。

## 1. 命令清单与数据格式

| 命令 | 请求参数 | 成功响应 | 错误与特殊语义 |
| --- | --- | --- | --- |
| `startScan` | 无 | `null` | 缺权限时自动经 `PermissionBroker` 申请，批准后继续启动；拒绝返回 `PERMISSION_DENIED` / `PERMISSION_PERMANENTLY_DENIED`；蓝牙未开返回 `BLUETOOTH_DISABLED`；`startDiscovery` 失败立即注销 Receiver 并返回 `SCAN_START_FAILED`。 |
| `stopScan` | 无 | `null` | 幂等停止经典扫描与挂起的扫描权限事务；注销 Receiver；保留本次结果快照供紧随的 `getScannedDevices` 读取，直到下次 `startScan` 或插件销毁。 |
| `getScannedDevices` | 无 | `{ "ret": [{ "name": string?, "address": string }] }` | 线程安全返回规范化去重后的已发现设备列表。 |
| `startBleScan` | 无 | `null` | 幂等启动 BLE 扫描，缺权限时自动申请并在批准后继续；底层 `onScanFailed` 记录失败状态并清理句柄。 |
| `stopBleScan` | 无 | `null` | 幂等停止 BLE 扫描并释放成对保存的 scanner/callback；保留最近结果快照及设备缓存供后续连接解析，直到插件销毁或新扫描刷新。 |
| `getBleScannedDevices` | 无 | `{ "ret": [{ "name": string?, "address": string }] }` | 返回解析后的 BLE 设备列表（含 Vivo 厂商广播 2103 提取的真实 MAC 及 Vivo/iQOO 设备名匹配项）。 |
| `connect` | `{ "addr": string, "remove_bond": bool, "fallback_channels": int[] }` | `{ "ret": true }` 或配对失败时 `{ "ret": false, "pairing_failed": true }` | 仅对目标地址串行执行；新连接取消并替换该地址旧传输；按 `SDP insecure -> SDP secure -> fallback insecure -> fallback secure` 尝试；默认 fallback 为 `[5, 1]`（去重并过滤 `<=0` 或 `>30`）；缺权限时自动申请；其余失败 reject。 |
| `connectBle` | `{ "addr": string, "remove_bond": bool, "fallback_channels": int[] }` | `{ "ret": true }` | 先查真实设备缓存，再对有效 MAC 直连（不再强制扫描 12 秒），仅虚拟地址或需解析地址启动短时解析扫描；立即失败（如 GATT status 133）重试最多 2 次，15 秒超时不重试；请求 MTU 247、服务发现并提取 Xiaomi FE95 / Vivo 特征。 |
| `disconnect` | `{ "addr": string }` | `null` | 取消该地址进行中的连接，关闭活动 SPP/BLE 传输与读线程，清理状态并在空闲时从会话表淘汰。 |
| `disconnectBle` | `{ "addr": string }` | `null` | 取消该地址进行中的 BLE 连接，排空待发送写队列并关闭 GATT，清理状态并在空闲时从会话表淘汰。 |
| `onConnected` | `{ "addr": string, "channel": Channel }` | `null` | 连接就绪（或已处于连接态）时向 Channel 发送 `{ "addr": string }`；Channel 发送异常被捕获，不影响传输生命周期。 |
| `setDataListener` | `{ "addr": string, "channel": Channel }` | `null` | 收到数据时向 Channel 发送 `{ "addr": string, "ret": base64NoWrap }`；断线或读/写错误时发送一次 `{ "addr": string, "ret": "", "err": string }`；RX 投递不阻塞在主线程；Channel 异常不会杀死读线程。 |
| `startSubscription` | `{ "addr": string }` | `null` | 幂等启动绑定到当前 SPP 连接实例的独立读线程；未连接时返回 `DISCONNECTED`；重复调用绝不创建多个读线程。 |
| `startBleSubscription` | `{ "addr": string }` | `null` | 串行执行 `setCharacteristicNotification`、CCCD (`0x2902`) 写入（5 秒超时）以及 Xiaomi `0050` 特征尽力探活读取（8 秒超时，失败仅记日志不阻断）。 |
| `send` | `{ "addr": string, "b64data": string }` | `null` | 校验 Base64（无效返回 `INVALID_PAYLOAD`）；单写互斥同步写入 RFCOMM 输出流以保留背压，带总写入超时（默认 10 秒）；超时或 I/O 错误关闭连接并上报一次断线错误。 |
| `sendBle` | `{ "addr": string, "b64data": string }` | `null` | 校验 Base64 与长度上限 `(mtu - 3).coerceAtLeast(20)`；进入有界无响应写队列（队满返回 `GATT_BUSY`）；串行发送并处理短暂 GATT busy 重试与总超时。 |
| `getConnectedDeviceInfo` | `{ "addr": string }` | `{ "addr": string, "name"?: string?, "address"?: string }` | 返回当前会话已连接设备信息（SPP 或 BLE）。 |
| `getMaxSendLen` | `{ "addr": string }` | `{ "addr": string, "ret": int? }` | SPP 已连接返回 `4096`，否则 `null`。 |
| `getBleMaxSendLen` | `{ "addr": string }` | `{ "addr": string, "ret": int? }` | BLE 已连接且存在写特征返回 `(mtu - 3).coerceAtLeast(20)`，否则 `null`。 |

## 2. 特殊厂商与平台行为约定

1. **SPP 配对（`prepareSppBond`）**
   - `remove_bond = true` 且当前为 `BOND_BONDED` 时调用反射 `removeBond()`，轮询等待最多 3 秒直到不再处于 `BOND_BONDED`。
   - Android 10–13 (`SDK 29..33`) 未配对时由手机主动发起 `createBond()` 并等待最多 30 秒。
   - Android 14+ (`SDK >= 34`) 若已处于 `BOND_BONDING` 则等待其收敛；若为 `BOND_NONE` 则直接进入 RFCOMM 候选连接流程由系统栈按需拉起配对。
   - 配对失败时 `connect` resolve `{ "ret": false, "pairing_failed": true }`，由 Rust 映射为 `ConnectError::PairingFailed`。
2. **Xiaomi BLE (FE95)**
   - 服务 UUID 包含 `fe95`，接收特征包含 `005e`，发送特征包含 `005f`，可选服务探活特征包含 `0050`。
   - `startBleSubscription` 在写完 CCCD 后串行读取 `0050`（最多等 8 秒），以便在设备需要加密时等待配对完成；读取失败不阻断订阅。
3. **Vivo / iQOO BLE**
   - 厂商 ID `2103`（`0x0837`），数据长度 `>= 12` 且 `data[0] == 0`，字节 `[6..12)` 非全零时提取真实 MAC 并映射回真实 `BluetoothDevice`。
   - 设备名以 `vivo watch` 或 `iqoo watch`（忽略大小写）开头也纳入扫描结果。
   - 服务 UUID 紧凑匹配 `0000276008c211e190730e8ac72e1011`，写特征 `...0011`，通知特征 `...0012`。
4. **生命周期与错误边界**
   - 插件 `onDestroy` 取消唯一受管 `CoroutineScope`，取消挂起权限事务，停止所有扫描并释放全部会话资源。
   - 所有 Tauri `Invoke` 使用 `(message, code)` 参数顺序调用 `reject`，保证每个调用在成功、失败、取消、插件销毁路径上都恰好完成一次。
