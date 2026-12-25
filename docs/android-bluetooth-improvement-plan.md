# Android 蓝牙实现改进与重写计划

状态  代码重写与 JVM 单元测试完成，待真机矩阵验证

日期  2026-12-25

适用仓库  `src-tauri/plugins/btclassic-spp`

基线提交  `6235991 perf(android-spp): propagate RFCOMM write backpressure and deliver RX off main thread`

## 1. 目标

重建 Android 端 SPP 和 BLE 传输层，使连接、发送、订阅、断开、扫描和权限请求都具备明确的生命周期、可取消性和错误边界。

改造需要保持现有 Rust/Tauri 公共接口兼容，涵盖以下调用。

- `startScan` / `stopScan`
- `startBleScan` / `stopBleScan`
- `connect` / `disconnect`
- `connectBle` / `disconnectBle`
- `onConnected`
- `setDataListener`
- `startSubscription` / `startBleSubscription`
- `send` / `sendBle`
- `getConnectedDeviceInfo`
- `getMaxSendLen` / `getBleMaxSendLen`

## 2. 当前实现概览

当前 Android 代码主要集中在 `android/src/main/java/BTSpp.kt`，同时承担以下职责。

- 经典蓝牙发现和广播接收
- BLE 扫描和厂商广告解析
- Android 运行时权限
- RFCOMM 配对、SDP 和 fallback channel
- RFCOMM 读写线程
- GATT 连接、MTU、服务发现、CCCD 和特征读写
- WebView 日志
- Tauri Channel 回调

`BtClassicSPPPlugin.kt` 另外按地址维护 `BTSpp` 实例，并为各个命令创建独立协程。

这个结构已经形成多个共享可变状态中心。继续添加设备兼容性分支会扩大竞态范围，后续问题很难通过单元测试覆盖。

## 3. 审查结果

### 3.1 必须优先处理的问题

| 优先级 | 位置 | 问题 | 影响 |
| --- | --- | --- | --- |
| P0 | `BtClassicSPPPlugin.kt:43-46` | 会话表没有淘汰，插件没有 `onDestroy` | Activity、WebView、socket、GATT、线程和 Channel 可能被长期持有 |
| P0 | `BtClassicSPPPlugin.kt:203,226,331,361` | 每个命令创建独立 `CoroutineScope` | 同一地址可以并发连接、断开、订阅和发送，旧操作可能覆盖新状态 |
| P0 | `BTSpp.kt:101-113,617-702` | GATT 操作使用共享 deferred，缺少操作队列和操作 ID | 回调可能完成错误的操作，GATT 操作互相阻塞或覆盖 |
| P1 | `BTSpp.kt:981-1015` | SPP 读线程读取全局 `inStream` | 重连时旧线程可能读到新连接，重复订阅也可能创建多个读线程 |
| P1 | `BTSpp.kt:704-724` | 已知 MAC 也强制扫描 12 秒 | 连接延迟固定增加，连接过程还会创建额外扫描回调 |
| P1 | `BTSpp.kt:83,267,1058-1065` | 经典扫描列表没有同步保护 | 扫描广播线程和 Tauri 命令线程存在数据竞争 |
| P1 | `BTSpp.kt:356-412` | 扫描失败和 `startDiscovery` 失败没有完整状态回传 | 上层可能收到成功结果后持续等待 |
| P1 | `BTSpp.kt:589-609` | fallback channel 只选择一种反射 socket 方法 | 设备要求 secure RFCOMM 时可能永远无法连接 |
| P1 | `BTSpp.kt:959-977` | RFCOMM 写入没有总超时 | 链路半死时发送调用可能永久阻塞 |
| P1 | `BtClassicSPPPlugin.kt:346-368` | Base64 和 Channel 异常没有统一处理 | Invoke 可能悬挂，读线程可能异常退出 |
| P2 | `BTSpp.kt:280-283`、`BtClassicSPPPlugin.kt:201,224` | 传输层依赖 WebView JavaScript 日志 | 日志线程不稳定，字符串未转义时可能造成脚本错误 |
| P2 | `SppBond.kt` | 主动配对限制在 Android 10 到 13 | Android 14 及以后没有对应回归测试 |

### 3.2 测试缺口

当前测试只覆盖。

- `prepareSppBond` 的配对状态轮询
- 一个示例加法测试
- Instrumented test 的包名检查

缺少以下场景。

- RFCOMM socket 连接超时和 secure/insecure 候选切换
- RFCOMM 读线程和重连竞态
- BLE GATT 回调顺序变化
- MTU、服务发现、CCCD 写入超时
- BLE 无响应写入拥塞
- 扫描失败、重复启动和权限拒绝
- Activity 销毁时的资源释放
- 多地址并发连接
- 发送过程中断线
- Channel 关闭后的回调行为

## 4. 目标架构

### 4.1 BluetoothController

新增一个插件级控制器，负责。

- BluetoothAdapter 获取和状态检查
- 权限申请和权限结果等待
- SPP 扫描和 BLE 扫描
- 地址规范化和 BLE 地址解析缓存
- 地址到会话的映射
- 插件生命周期和全部资源释放

控制器只创建一个受管理的 coroutine scope。所有子任务都挂在该 scope 下，并能在插件销毁时取消。

### 4.2 DeviceSession

每个地址对应一个会话对象。会话通过 actor 或单一互斥执行器处理所有命令。

建议状态。

```text
Idle
Connecting
ConnectedSpp
ConnectedBle
Closing
Failed
```

每次连接尝试分配单调递增的 generation。所有异步回调都携带 generation，过期回调只能被丢弃。

会话必须保证。

- 同一地址同一时间只存在一个活动传输
- `disconnect` 能取消尚未完成的连接
- 新连接不会被旧连接覆盖
- 断开后会话可从控制器移除
- 回调注册与连接完成之间不会丢事件

### 4.3 SppTransport

SPP 传输层负责 RFCOMM，职责保持单一。

1. 检查连接前置条件
2. 准备配对状态
3. 获取 SPP UUID
4. 按候选顺序尝试 secure/insecure socket
5. 使用独立的读循环和写执行器
6. 在超时、读错、写错或远端关闭时结束连接

候选连接策略建议。

```text
SDP UUID insecure
SDP UUID secure
fallback channel insecure
fallback channel secure
```

每个候选都必须。

- 使用独立 socket
- 失败后关闭 socket
- 拥有明确超时
- 记录结构化失败原因
- 受当前 generation 约束

读循环只能读取连接对象自己的 `InputStream`，不能通过共享字段寻找当前流。

写入需要设置总超时。超时后将连接标记为失败，并向 Rust 层发送一次明确的断线错误。

### 4.4 GattTransport

BLE 传输层需要将 Android callback 转换成事件流，再通过单一操作队列执行。

```text
connect
requestMtu
discoverServices
subscribeNotifications
probeSecurity
write
close
```

每个操作需要拥有。

- operation ID
- 目标 GATT 实例
- 目标 characteristic 或 descriptor
- 独立 deferred
- 超时任务
- 取消处理

回调处理必须同时校验 GATT 实例、operation ID 和目标对象。断开时所有在途操作都要完成为失败并释放引用。

通知回调只接受目标通知 characteristic，其他 characteristic 的通知需要丢弃或记录调试日志。

无响应写入需要放入有界队列。队列满时向上层返回可识别的忙状态或发送失败，不能无限堆积。

### 4.5 ScanCoordinator

扫描从 `BTSpp` 会话中移出，统一由控制器管理。

要求。

- `start` 幂等
- `stop` 幂等
- 扫描器句柄和 callback 成对保存
- 扫描失败进入结果状态
- 结果集合使用线程安全的数据结构
- 经典扫描 Receiver 只注册一次
- `startDiscovery` 失败时立即注销 Receiver
- 停止扫描时清理 callback、Receiver 和缓存

BLE 连接时的设备解析策略。

1. 先查真实设备缓存
2. 输入是有效 MAC 时直接尝试连接
3. 只有虚拟地址或厂商广告地址才启动短时解析扫描
4. 解析超时后返回明确错误

### 4.6 PermissionBroker

权限申请应由一个独立对象负责。用户发起连接或扫描后。

- 缺少权限时创建挂起操作
- 请求权限
- 权限结果返回后继续原操作
- 拒绝时返回明确错误码
- 永久拒绝时返回打开系统设置的提示
- 同一时间只允许一个权限请求事务

传输层不直接显示 `AlertDialog`，也不通过 WebView 打印权限状态。

### 4.7 Tauri 适配层

Tauri 插件层只负责参数解析和结果转换。

- 所有命令使用统一 scope
- 所有 Invoke 都有成功、失败和取消路径
- Base64 解码失败返回结构化错误
- Channel 发送异常不会杀死读循环
- `onDestroy` 取消 scope 并断开全部会话
- 断开后的会话从 map 移除

## 5. 分阶段实施计划

### 阶段 0，冻结行为和接口

目标是确定重写不能改变的公共行为。

任务。

- 整理 Rust/Tauri 命令和返回结构
- 记录 SPP、BLE、Vivo、Xiaomi 当前特殊逻辑
- 确认 `remove_bond` 和 fallback channel 的预期语义
- 增加结构化错误码定义
- 建立 fake Bluetooth facade 接口

完成标准。

- 形成命令契约文档
- 所有现有命令都有成功、失败和取消用例
- 不需要真实蓝牙即可运行状态机测试

### 阶段 1，会话控制器和生命周期

任务。

- 新建 `BluetoothController`
- 新建 `DeviceSession`
- 引入 generation
- 统一 coroutine scope
- 实现 `onDestroy`
- 实现会话淘汰
- 禁止同一地址并发连接

完成标准。

- 并发 connect/disconnect 测试通过
- 旧连接不能覆盖新连接
- Activity 销毁后所有任务和资源结束

### 阶段 2，SPP 传输层

任务。

- 重写 SDP 和 fallback 候选逻辑
- secure/insecure 都可尝试
- 为连接和写入增加超时
- 绑定独立读循环到连接对象
- 断线统一上报

完成标准。

- Android 10、12、14、15/16 真机连接成功
- 已配对和未配对设备都能处理
- 主动解绑后等待状态收敛
- 连接失败不会遗留 socket 或线程

### 阶段 3，BLE GATT 传输层

任务。

- 引入 GATT 事件适配器
- 实现操作队列
- 实现 MTU、服务发现、CCCD 和 probe 的独立超时
- 实现有界 BLE 写队列
- 只处理目标通知 characteristic
- 复用扫描缓存和真实设备对象

完成标准。

- Xiaomi 和 Vivo 设备连接、订阅、发送、断开完整通过
- 状态 133、服务发现超时、CCCD 失败可恢复
- 并发发送不会出现 GATT busy 竞态

### 阶段 4，扫描、权限和错误收敛

任务。

- 引入 `ScanCoordinator`
- 引入 `PermissionBroker`
- 统一蓝牙未启用、权限拒绝、扫描失败错误
- 移除 WebView 日志依赖
- 为 Channel 关闭和 Base64 错误增加测试

完成标准。

- 权限批准后原操作自动继续
- 权限拒绝后 Invoke 必定结束
- 扫描失败不再伪装成扫描成功
- WebView 销毁后无回调访问

### 阶段 5，切换与清理

任务。

- 保持 Rust API 不变并切换到新实现
- 运行真机回归矩阵
- 删除旧 `BTSpp.kt` 共享状态实现
- 更新插件 README 和测试说明
- 在子仓库单独提交和推送

## 6. 测试矩阵

### JVM 测试

- 地址规范化
- fallback channel 去重和过滤
- 连接候选排序
- session 状态转换
- generation 过滤旧回调
- 权限状态转换
- 扫描状态转换
- 错误码映射

### Android Instrumented 测试

- Receiver 重复注册和注销
- 插件销毁后的资源释放
- Channel 关闭后的数据回调
- 权限批准、拒绝和永久拒绝
- 蓝牙关闭和重新打开
- 多地址会话隔离

### 真机测试

| 系统 | 设备类型 | 重点 |
| --- | --- | --- |
| Android 10 | Pixel 或同级设备 | 定位权限、主动配对、SPP |
| Android 12 | Pixel | Nearby Devices 权限、SPP、BLE |
| Android 14 | Pixel | 配对、GATT 状态 133、权限行为 |
| Android 15/16 | Pixel | 新版系统回归 |
| 国产 ROM | Xiaomi/Oppo/Vivo 任选 | 反射 channel、后台限制、GATT 行为 |
| Xiaomi 手表 | BLE | FE95 服务、probe、通知和分片 |
| Vivo 手表 | BLE | 厂商广播地址映射、服务和通知 |
| 经典 SPP 手表 | RFCOMM | SDP、secure/insecure、fallback channel |

每台设备至少验证。

- 首次连接
- 已配对重连
- 主动解绑后连接
- 发送大包
- 高速连续发送
- 远端断电
- 手机蓝牙关闭
- Activity 重建
- 应用切后台再回来
- 主动断开后再次连接

## 7. 交付验收标准

重写版本满足以下条件后才能替换旧实现。

- `./gradlew test --no-daemon` 通过
- 关键状态机和错误路径有 JVM 测试
- Android Instrumented 测试通过
- 真机矩阵完成并保留日志
- 没有未管理的 `CoroutineScope`
- 没有未关闭的 socket、GATT、Receiver、ScanCallback 或线程
- 同一地址没有并发连接状态
- 所有连接、发送、订阅和断开操作都有明确超时
- 插件销毁后不会再访问 Activity、WebView 或 Tauri Channel
- Rust/Tauri 现有公共接口保持兼容

## 8. 当前验证记录

执行命令如下

```bash
cd src-tauri/plugins/btclassic-spp/android
./gradlew test --no-daemon --rerun-tasks
```

构建结果为 `BUILD SUCCESSFUL`（Debug 与 Release 变体均编译通过且零插件模块编译警告，35 个 JVM 单元测试全部通过）。

已完成事项：
- 阶段 0：产出命令契约文档 `docs/android-command-contract.md`、结构化错误码 `BluetoothErrors.kt`、地址与解析工具 `BluetoothAddress.kt`、可测平台抽象 `BluetoothFacade.kt`
- 阶段 1：实现 `BluetoothController.kt`、`DeviceSession.kt`（generation、生命周期串行、会话淘汰、`onDestroy`）
- 阶段 2：实现 `SppTransport.kt`（SDP 与 fallback 均尝试 insecure/secure、连接与写入总超时、绑定连接对象的独立读循环）并扩充 `SppBondTest.kt` Android 14–16 回归测试
- 阶段 3：实现 `GattTransport.kt`（事件流 + 操作队列 + 操作 ID + 独立超时 + 有界无响应写队列 + 目标特征过滤 + 缓存复用与已知 MAC 免扫直连）
- 阶段 4：实现 `ScanCoordinator.kt`、`PermissionBroker.kt`、移除 WebView 日志依赖、统一 `SafeInvoke` / `PayloadCodec` / Channel 异常隔离
- 阶段 5：切换 `BtClassicSPPPlugin.kt` 至新架构、删除旧 `BTSpp.kt`、补充 `androidTest` 用例、更新 `README.md` 并在 `gradle.properties` 中消除 AGP 与 `compileSdk = 36` 版本提示

待真机环境补跑：
- Android Instrumented 测试（需升级 AGP 或连接真机在目标环境执行 `connectedAndroidTest`）
- 第 6 节真机回归矩阵（Android 10 / 12 / 14 / 15-16、国产 ROM、Xiaomi/Vivo BLE 手表、经典 SPP 手表）
