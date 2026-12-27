# Android IME 开关（android_ime）

## 目标

给宿主提供全局开关，控制是否允许 wayland 窗口使用 Android 输入法（软键盘）链路。
关闭后客户端仍可绑定 `zwp_text_input_v1/v3` 并上报状态，但 daemon 不再驱动宿主 Activity
弹出 Android 软键盘；物理键盘的 `wl_keyboard` 路径不受影响。

## 配置接口

daemon 配置项，位于 `/data/adb/modules/anland-awl/config.json`：

```json
"android_ime": 1
```

- 取值：`0` 关闭、`1` 开启；
- 默认：`1`（配置缺失或非法时保持开启，兼容已有配置）；
- 读写：复用现有 binder `AWL_T_CFG_GET` / `AWL_T_CFG_SET`，键为 `"android_ime"`；
- 持久化：与其他 daemon 配置一起由 `cfg_save_locked()` 原子写回；
- 设置页：`WlSettingsActivity` 提供“使用 Android 输入法”开关，写入成功后才应用新值。

## 生效语义（惰性）

开关不实时收起或重放当前软键盘，只在 daemon 处理后续输入法请求时生效：

- `android_ime=0` 时：
  - `cb_ime_show` 记录日志后直接忽略，不更新窗口的 IME active 状态，也不向
    Activity 发送 `C_IME_SHOW`；
  - `cb_ime_state` 忽略客户端状态上报，不向 Activity 发送 `C_IME_STATE`；
  - `ime_reopen_on_attach` 不再向新 attach 的 Activity 重放 `C_IME_SHOW/C_IME_STATE`；
  - v1 客户端激活或重新获得焦点时仍收到 enter，面板状态为隐藏；
  - 已经弹出的软键盘不会立即收起；失焦、切换窗口或 Activity 重建后消失；
  - 客户端之后再次聚焦/启用 text-input 时，仍被忽略，直到开关重新打开。
- `android_ime=1` 时：
  - 恢复现有行为；
  - 若 text-input 客户端之后重新请求（焦点/使能变化），正常弹出并同步状态；
  - 不主动为当前已存在的输入框重放 show；仍属于“下一次客户端请求生效”。
- 物理键盘：不受 `android_ime` 影响，`wl_keyboard` 事件照常转发。
- Activity 在暂停、销毁 Surface 或切换窗口时清除本地显示请求并停用隐藏输入框。
  重新连接时只响应当前窗口的新请求，避免旧的请求在恢复焦点时重新弹出键盘。

## 参数与错误

- 非法值（非 `0/1`）在启动读取时忽略并使用默认值 `1`；
- `CFG_SET` 拒绝范围外取值并返回错误，不修改当前值；
- daemon 不可达或不支持该配置时，设置页禁用开关并提示不可用；
- 写入失败时恢复上一次确认的值并提示用户。保存文件失败时 daemon 不应用新值；
- 关闭开关不销毁已有的 text-input 协议对象，也不断开 wayland 客户端。

## 验收

- `config.json` 无 `android_ime` 时行为与原先一致；
- `CFG_GET("android_ime")` 默认返回 `1`，设置 `0/1` 后返回值与持久化文件一致；
- `android_ime=0` 时新聚焦文本框不弹 Android 软键盘，Activity 日志无 `C_IME_SHOW`；
- `android_ime=0` 时物理键盘按键（含 ESC）继续经 `wl_keyboard` 转发；
- 打开开关后下一次文本框聚焦/重新 enable 可正常弹出软键盘；
- 已弹出键盘期间关闭开关，键盘不立即收起（惰性语义）；
- `ime_mode` 的 inset/overlay 布局开关继续可用，仅影响键盘显示时的窗口布局。

### 回归检查

1. 打开软键盘，进入设置关闭开关，返回同一 Activity。分别覆盖暂停先于失焦和失焦先于暂停，确认键盘保持隐藏。销毁并重建 Surface 后重复检查。
2. 使用 v1 客户端激活输入框、切换焦点再返回。关闭时应收到 `input_panel_state(0)`，重新开启再激活应收到 `input_panel_state(1)`。
3. 设置页读取成功后让 daemon 不可达，再切换开关。确认界面回到原值并显示失败提示。模拟文件写入失败时，确认重新读取仍为原值。
