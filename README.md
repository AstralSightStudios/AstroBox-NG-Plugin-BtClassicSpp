# Tauri Plugin btclassic-spp

此项目为AstroBox的一部分，此库使用 AGPL 3.0 授权

This project is part of AstroBox, and this library is licensed under AGPL 3.0

## Android 传输层架构

Android 端代码位于 `android/src/main/java/`，按职责划分为独立组件（兼容既有 Rust/Tauri 公共命令，详见 [android-command-contract.md](docs/android-command-contract.md)）：

- `BtClassicSPPPlugin.kt`：薄 Tauri 插件适配层，统一调度命令、处理 Base64/Channel 异常边界并在 `onDestroy` 释放资源。
- `BluetoothController.kt`：插件级控制器，持有唯一受管 `CoroutineScope`、地址到 `DeviceSession` 映射及空闲会话淘汰。
- `DeviceSession.kt`：按规范化地址串行管理生命周期状态机与单调递增 `generation`，确保同一地址无并发传输、旧连接和过期回调不覆盖新状态。
- `SppTransport.kt` / `SppBond.kt`：经典蓝牙 RFCOMM 传输层，按 `SDP insecure -> SDP secure -> fallback insecure -> fallback secure` 尝试连接，带独立连接/写入超时和绑定连接实例的独立读循环。
- `GattTransport.kt`：BLE GATT 传输层，将回调转为结构化事件流，通过操作队列 + 操作 ID 串行执行握手、MTU、服务发现、CCCD、安全探活和有界无响应写队列。
- `ScanCoordinator.kt`：统一管理经典蓝牙与 BLE 扫描状态、线程安全结果集、Vivo 厂商广播映射缓存及按需短时解析扫描。
- `PermissionBroker.kt`：单事务运行时权限申请与挂起恢复，区分普通拒绝与永久拒绝。
- `BluetoothFacade.kt` / `AndroidBluetoothPlatform.kt`：可测平台抽象接口与 Android SDK 实现。

### 运行 Android 单元测试

```bash
cd android
./gradlew test --no-daemon
```

## 额外条款 / Additional Terms
根据AGPL 3.0所述可选附加条款，本项目额外附加署名要求，使用此项目需在遵守AGPL 3.0条款后额外为此项目添加署名，署名包括但不限于本项目仓库地址，作者名等。

注: 附加条款以中文版为准，其他语言仅供参考！

According to the optional additional terms stated in AGPL 3.0, this project includes an additional attribution requirement. When using this project, after complying with the terms of AGPL 3.0, you must also add attribution for this project, which includes but is not limited to the project repository address, the author's name, etc.

Note: The additional terms are based on the Chinese version. Other languages are for reference only!
