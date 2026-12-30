# 闪烁问题排查流程

已用于通知卡片模糊丢失、锁屏叠卡、后卡盖前卡（模式 C）等修复，细节见 `HANDOFF.md` 与 `LIQUID_GLASS_PORT.md`。

## 1. 录屏，不要靠肉眼

```bash
export MSYS_NO_PATHCONV=1
adb shell input keyevent KEYCODE_WAKEUP
adb shell screenrecord --time-limit 20 --bit-rate 40000000 /data/local/tmp/r.mp4
adb pull /data/local/tmp/r.mp4 r.mp4
```

- 120 fps 录 10–20 s 覆盖周期刷新（网速、媒体卡片、`GlassLab --ez ticker true`）；先用 `adb exec-out screencap -p` 定区域坐标。

## 2. 逐帧测亮度并抽帧

- 改 `docs/tools/luma.sh` 的 `R=( [名]="w:h:x:y" )` 后运行 `docs/tools/luma.sh r.mp4`（相对路径避免盘符冒号）。
- 单帧跳变并回弹（`+15` → `−15`）= 闪烁；单向阶跃 = 内容变化；静止区 range 应 `< 0.2`。
- 抽跳变帧：
  `ffmpeg -i r.mp4 -vf "select='between(n\,N-2\,N)',crop=1216:700:0:Y,tile=3x1,scale=1800:-1" -frames:v 1 g.png`

| 现象 | 常见原因 |
|---|---|
| 模糊/玻璃消失、明暗跳变 | 模糊区域或 alpha 被清零（detach/attach） |
| 尺寸/透明度/层级回原样 | `ViewState.applyToView` 或直接 setter 重置 |
| 位置跳动 | layout 覆盖 `offsetTopAndBottom` 或重写 translation |

## 3. 已确认的覆盖模式

- **A. `removeView` + `addView`：** 列表重建（`ShadeViewDiffer` → `changeViewPosition`）触发瞬态 detach/hide。修法：延迟执行（`hideBlursLater`），执行时若已重新挂载则放弃。
- **B. 排在后面的 OnPreDraw：** `mChildrenUpdater` 在我们的监听后运行，`ViewState.applyToView` 重置属性。修法：hook `applyToView` 的 `after` 再写回（`LockArrange.reapplyDeck`），不要依赖监听顺序。
- **C. 直接 setter 写入：** 动画直接调 `setTranslationZ/ScaleX/Alpha`，绕过 `applyToView`。修法：在 setter 上钉住目标值（`DeckLock`），自写时用 `DeckLock.writing { }` 放行。

## 4. 校验目标类与加 trace

- 核对真机 dex：拉取 `/system_ext/priv-app/SystemUI_MFV/SystemUI_MFV.apk`，解压 `classes*.dex` 后 `LC_ALL=C grep -a -c "L.../类名;" classes*.dex`。
- 用 `debug.nebula.<名>`（每 2 s 反射读 `SystemProperties`）开关 trace，仅在值不同时打印 `系统值 -> 目标值`，日志条数即拦截次数。

## 5. 安装与验证

1. 构建：`./gradlew testDebugUnitTest assembleDebug`（JDK 21）。
2. `adb install -r`，等 3 s，`adb shell setprop log.tag I`，确认前台非锁屏编辑器后 `su -c 'killall com.android.systemui'`。
3. 确认 logcat 含 `hooks installed` 且无 `Failed to load class`，复录对比跳变数与 trace 条数。
4. **务必还原：** `setprop log.tag S` 并关闭所有 `debug.nebula.*` 属性，在 `HANDOFF.md` / `MERGE_PLAN.md` 记录结果。
