# 天玑（MediaTek / Arm Mali）适配

本分支在 anland 现有 producer 架构上增加 MediaTek 天玑 SoC 的 GPU 支持路径。
骁龙（Adreno/kgsl）行为保持不变。

## 核心问题

天玑的 Mali GPU 只通过厂商 `mali_kbase` CSF 暴露为 `/dev/mali0`，**没有 DRM
render node**。原代码在启动器里写死 `ANLAND_DRM_DEVICE=/dev/dri/renderD128` 和
`MESA_LOADER_DRIVER_OVERRIDE=kgsl`，在天玑上必然失败。

天玑的正确栈是：GL → Zink → PanVK kbase（[Alhkxsj/mesa](https://github.com/Alhkxsj/mesa)）
→ `/dev/mali0`，合成器用 surfaceless EGL 渲染。

## 改动

| 文件 | 作用 |
|---|---|
| `producers/common/startup/gpu-profile.sh` | 新增。探测 `adreno-kgsl` / `mali-kbase` / `mali-panthor` / `software`，导出对应环境与能力标志（`ANLAND_GPU_HAS_DRM_NODE` 等） |
| `producers/mesa-kbase/build.sh` | 新增。拉取并构建 PanVK kbase Mesa，`--check` / `--install` / `--ref` |
| `producers/common/tests/gpu-profile-test.sh` | 新增。30 项探测单元测试（mock root） |
| `producers/common/tests/launcher-integration-test.sh` | 新增。41 项启动器接入测试（含真实执行注入块） |
| 15 个 producer 启动脚本 | 用 `gpu-profile.sh` 取代硬编码 kgsl；按能力标志决定是否要求 render node |
| `producers/kde/anland_backend/.../anland_backend.cpp` | `ANLAND_ALLOW_NO_DRM` 时不再探测不存在的节点，KWin 6.7 给出明确诊断 |
| `producers/gamescope/ArmadaOS_v5/build.sh`、`producers/denial/Ubuntu2604_v5/build.sh` | 随包安装 `gpu-profile.sh` 到 `/usr/lib/anland/`（gamescope 为同目录） |
| `doc/MediaTek.md`、用户指南中英版 | 栈说明、支持矩阵、限制、验证方法 |

## 启动器行为

探测顺序：显式 `ANLAND_GPU_PROFILE` → `/dev/kgsl-3d0` → `/dev/mali0` →
render node 的 DRM driver（`panthor`/`panfrost`/`msm`）→ 设备树 compatible
（`mediatek,mt*` / `qcom,*`）→ `software`。

`mali-kbase` 导出：

```
MESA_LOADER_DRIVER_OVERRIDE=zink   GALLIUM_DRIVER=zink
PANVK_KBASE_DEVICE=/dev/mali0      PAN_KMOD_RESTRICT_TO_BACKENDS=kbase
PANVK_KBASE_WSI_NATIVE=1           PANVK_KBASE_DRI3=raw
VK_ICD_FILENAMES=/usr/share/vulkan/icd.d/panfrost_kbase_icd.aarch64.json
ANLAND_ALLOW_NO_DRM=1              ANLAND_GPU_HAS_DRM_NODE=0
```

并清除 `ANLAND_DRM_DEVICE` / `KWIN_RENDER_NODES` / `XWAYLAND_GBM_DEVICE`。
`ANLAND_GPU_KEEP_ENV=1` 可保留调用方环境。

## 合成器支持

| 合成器 | 天玑状态 |
|---|---|
| KWin 6.8+ | 支持（surfaceless EGL） |
| KWin 6.6/6.7 | 不支持，后端明确报错 |
| niri | 支持（EGL device 枚举失败自动 surfaceless，dmabuf feedback 回退 v3） |
| denial | 支持（不传 `--render-device`） |
| gamescope | 实验（Zink + PanVK） |
| mango | 降级 pixman（`WLR_RENDERER_ALLOW_SOFTWARE=1`） |
| Hyprland | 不支持（aquamarine 强依赖 render node，启动器提示） |

## 使用

```sh
# 1. 构建并安装 Mesa
cd producers/mesa-kbase && ./build.sh --check && sudo ./build.sh --install

# 2. 启动桌面（以 KDE 为例；启动器自动探测）
producers/kde/Arch_v5/startup.sh /run/display.sock

# 3. 查看探测结果
. producers/common/startup/gpu-profile.sh && anland_gpu_report
```

## 验证

```sh
producers/common/tests/gpu-profile-test.sh          # 30 passed
producers/common/tests/launcher-integration-test.sh # 41 passed
bash -n <每个改动的启动脚本>                         # 全部通过
shellcheck -s bash <新增脚本>                        # 无新增告警
```

未在真实天玑设备上执行图形测试；渲染正确性依赖所安装的 PanVK kbase 分支，
其自身状态见 `docs/panvk-kbase/STATUS.md`。

## 后续

- 为 `producers/kde/*/build.sh`、`producers/gnome/*/build.sh` 的打包流程补装
  `gpu-profile.sh`（当前仅 denial Ubuntu 与 gamescope 打包路径已处理；仓库内运行
  或手动拷贝到 `/usr/lib/anland/` 同样生效）。
- KWin 6.7 的无 DRM 合成需要上游改动，暂以明确报错代替。
- Xwayland 在天玑上走 llvmpipe glamor；若后续 PanVK 提供可用的 GBM 后端可移除该回退。
