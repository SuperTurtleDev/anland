# MediaTek 天玑（Arm Mali）适配说明

本文说明 anland 如何在不使用厂商闭源图形栈的前提下驱动天玑 SoC 的 Mali GPU，
以及它与骁龙（Adreno/kgsl）路径的差别。

## 1. 为什么需要单独一层

| | 骁龙 / Adreno | 天玑 / Mali（kbase） |
|---|---|---|
| 内核接口 | `/dev/kgsl-3d0` + `msm` DRM render node | 仅厂商 `mali_kbase` CSF：`/dev/mali0` |
| DRM render node | 有（`/dev/dri/renderD128`） | **没有**（显示控制器只有 card 节点） |
| OpenGL | Mesa freedreno 直连 | 只能 Zink（Vulkan 之上的 GL） |
| Vulkan | 无 | PanVK kbase（[Alhkxsj/mesa](https://github.com/Alhkxsj/mesa) 分支） |
| dmabuf 分配 | msm/GBM | `/dev/dma_heap/system` |
| modifier | 线性（含 1274 怪值） | ARM AFBC 16×16 / U-interleaved / LINEAR |

因此 anland 原有的 `ANLAND_DRM_DEVICE=/dev/dri/renderD128` 硬编码、以及各启动器
里写死的 `MESA_LOADER_DRIVER_OVERRIDE=kgsl`，在天玑上都会指向不存在的设备。

## 2. 组件栈

```
应用 (GL/GLES)          Xwayland / 桌面客户端
      │                        │
   Zink (Gallium)         glamor → llvmpipe（无 GBM 节点时的回退）
      │
 PanVK kbase  ── /dev/mali0 (mali_kbase CSF) ── Mali-G925/Immortalis
      │
 anland 合成器（KWin 6.8 / niri / denial）：EGL surfaceless + dmabuf 导入
```

关键点：合成器**不**通过 DRM render node 渲染，而是创建 surfaceless EGL display
（`EGL_PLATFORM_SURFACELESS_MESA`），由 PanVK 分配 dmabuf，再交给 anland daemon。

## 3. 构建并安装 Mesa

```sh
cd producers/mesa-kbase
./build.sh --check          # 检查 meson/ninja/mako/yaml
./build.sh                  # 产出 mesa-panvk-kbase_*_arm64.deb
sudo ./build.sh --install   # 安装并 apt-mark hold
```

默认跟随 `Alhkxsj/mesa` 的 `main` 分支，可用 `--ref dimensity-9300` 切换。
安装后应存在：

```
/usr/lib/aarch64-linux-gnu/libvulkan_panfrost_kbase.so
/usr/share/vulkan/icd.d/panfrost_kbase_icd.aarch64.json
```

## 4. 启动器行为

所有 producer 启动脚本（KDE / GNOME / niri / mango / Hyprland / denial / gamescope）
统一调用 `producers/common/startup/gpu-profile.sh`：

```sh
. /usr/lib/anland/gpu-profile.sh   # 或与启动脚本同目录
anland_gpu_apply                   # 探测并导出环境
anland_gpu_report                  # 诊断输出
```

检测顺序：

1. `ANLAND_GPU_PROFILE` 显式指定（非法值会被忽略）
2. `/dev/kgsl-3d0` → `adreno-kgsl`
3. `/dev/mali0` → `mali-kbase`
4. render node 的 DRM driver 为 `panthor`/`panfrost` → `mali-panthor`
5. 设备树 compatible 含 `mediatek,mt*` → `mali-kbase`；含 `qcom,*` → `adreno-kgsl`
6. 否则 `software`

`mali-kbase` 导出的环境：

```
MESA_LOADER_DRIVER_OVERRIDE=zink
GALLIUM_DRIVER=zink
PANVK_KBASE_DEVICE=/dev/mali0
PAN_KMOD_RESTRICT_TO_BACKENDS=kbase
PANVK_KBASE_WSI_NATIVE=1
PANVK_KBASE_DRI3=raw
VK_ICD_FILENAMES=/usr/share/vulkan/icd.d/panfrost_kbase_icd.aarch64.json
ANLAND_ALLOW_NO_DRM=1
ANLAND_GPU_HAS_DRM_NODE=0
```

同时清除继承来的 `ANLAND_DRM_DEVICE` / `KWIN_RENDER_NODES` / `XWAYLAND_GBM_DEVICE`，
避免指向不存在的节点。`ANLAND_GPU_KEEP_ENV=1` 可保留调用方已有的 Mesa 环境。

## 5. 合成器支持矩阵（天玑）

| 合成器 | 状态 | 说明 |
|---|---|---|
| KWin 6.8+ | 支持 | 走 surfaceless EGL；`createOpenGLBackend(RenderDevice*)` 可为空 |
| KWin 6.6/6.7 | 不支持 | 上游在 OpenGL 初始化时解引用 `drmDevice()`，无节点会崩；后端会明确报错 |
| niri | 支持 | `egl_device_for_env()` 枚举不到设备时自动 surfaceless；dmabuf feedback 回退 v3 |
| denial | 支持 | 不传 `--render-device` 时后端自建 surfaceless EGL |
| gamescope | 实验 | Zink + PanVK 可用；Steam 的 ANGLE 时间戳 workaround 保留 |
| mango (wlroots) | 降级 | 无 DRM 节点时用 pixman 渲染（`WLR_RENDERER_ALLOW_SOFTWARE=1`） |
| Hyprland (aquamarine) | 不支持 | `start()` 强依赖 render node，启动器直接给出提示 |

## 6. 已知限制

- **Xwayland 走软件 glamor**：没有 GBM 设备，X11 应用（含 Wine/Steam 的 X11 路径）
  由 llvmpipe 渲染。Wayland 原生客户端不受影响。
- **KWin 6.7 及更早不可用**：见上表。
- **AFBC**：PanVK 导出的 dmabuf 可能带 ARM AFBC modifier；anland 的导入路径按
  modifier 原样传递，若客户端（如某些 Xwayland 版本）不接受，会回退到线性。
- **性能**：GL 经 Zink 有一层转换开销；参考 mesa 分支在 G925 上的实测见其
  `docs/panvk-kbase/STATUS.md`。
- **内核**：需要厂商 `mali_kbase` CSF 驱动（UAPI 1.30）与 `/dev/mali0` 权限；
  chroot/容器需把该节点和 `/dev/dma_heap/system` 一起挂进去。

## 7. 验证

```sh
# 驱动与 ICD
vulkaninfo --summary | grep -E 'driverName|deviceName'
# GL 栈（应为 zink / PanVK）
glxinfo -B | grep -E 'OpenGL renderer|OpenGL version'
# 探测结果
ANLAND_GPU_QUIET=0 anland_gpu_report
# 设备节点
ls -l /dev/mali0 /dev/dma_heap/system
```

`gpu-profile.sh` 与启动器的回归测试：

```sh
producers/common/tests/gpu-profile-test.sh
producers/common/tests/launcher-integration-test.sh
```
