# 闪烁问题排查流程

已用于三次修复：通知卡片模糊丢失（2026-11-26 13:00）、锁屏通知叠卡（2026-11-26 13:05）、通知刷新时后卡盖住前卡（2026-12-02，模式 C）。细节见 `HANDOFF.md` 和 `LIQUID_GLASS_PORT.md`。

## 1. 录屏，不要只靠肉眼

```bash
export MSYS_NO_PATHCONV=1          # Git Bash 会把 /data/... 改写成 Windows 路径
adb shell input keyevent KEYCODE_WAKEUP
adb shell screenrecord --time-limit 20 --bit-rate 40000000 /data/local/tmp/r.mp4
adb pull /data/local/tmp/r.mp4 r.mp4
```

- 约 120 fps，10–20 秒足够覆盖周期性刷新。触发源：FlClash 网速、媒体卡片、`GlassLab --ez ticker true`。
- 先截一张图（`adb exec-out screencap -p`），定出各区域的像素坐标。

## 2. 逐帧、分区测量亮度

`docs/tools/luma.sh r.mp4`：对每个区域 `crop` + `signalstats`，输出每帧 YAVG、range 和大于 0.8 的跳变帧号。

- 先改脚本里的 `R=( [名字]="w:h:x:y" )` 区域表。
- ffmpeg 滤镜参数里不能出现 `C:` 这种盘符冒号，所以脚本会先 `cd` 进视频所在目录，只用相对路径。
- **判读：**
  - 跳一帧又跳回来（`+15`，下一帧 `−15`）：闪烁。
  - 单向阶跃、不回来：内容真的变了（跑马灯标题、进度条），不是 bug。
  - 正常静止区域的 range 应小于 0.2。

## 3. 抽出跳变帧看清"画错了什么"

```bash
ffmpeg -i r.mp4 -vf "select='between(n\,N-2\,N)',crop=1216:700:0:Y,tile=3x1,scale=1800:-1" -frames:v 1 g.png
```

先确定错误类型，再决定往哪查：

| 那一帧看到的 | 通常意味着 |
|---|---|
| 卡片模糊或玻璃消失、变亮或变暗 | 模糊区域、alpha 被清零（detach/attach 钩子） |
| 卡片尺寸、透明度、层级回到原样，位置没变 | 系统把 View 属性重置了（`ViewState.applyToView`） |
| 位置跳动 | layout 覆盖了 `offsetTopAndBottom`，或 translation 被重写 |

## 4. 推断"谁在我们之后改了它"

两种已确认的模式：

- **A. `removeView` + `addView`：** 每次通知列表重建（`ShadeViewDiffer` → `changeViewPosition`）都会把行拆下再装回，触发 `onDetachedFromWindow` / `onVisibilityAggregated(false)`。修法：延迟处理（`hideBlursLater`），执行时若 View 已重新挂上就放弃。
- **B. 一次性 OnPreDraw 排在我们之后：** 通知更新时，`NotificationStackScrollLayout` 会注册 `mChildrenUpdater`，它排在我们常驻的 pre-draw 监听之后运行，然后由 `ViewState` / `ExpandableViewState.applyToView` 重置 alpha、scale、translation、Z。修法：hook `applyToView` 的 after，把我们记录的目标值再设回去（`LockArrange.reapplyDeck`）。
- 规律：`offsetTopAndBottom` 不受 B 的影响，View 属性会被重置。**不要依赖监听器的执行顺序**，要在最后写入者之后再写一次。
- **C. 绕过 `applyToView` 的直接写入：** Nubia 的叠卡动画直接调用 `setTranslationZ` / `setScaleX` / `setAlpha`，B 的修法拦不住，后卡会有一帧画在前卡上面。修法：在 setter 上钉住目标值（`LockArrange` 的 `DeckLock`），我们自己的写入用 `DeckLock.writing { }` 放行。`decktrace pin` 日志的条数就是被拦下的写入次数。

## 5. 动手前，在真机 SystemUI 里确认类和方法存在

```bash
p=$(adb shell pm path com.android.systemui | cut -d: -f2 | tr -d '\r')   # /system_ext/priv-app/SystemUI_MFV/SystemUI_MFV.apk
adb pull "$p" SystemUI.apk && unzip -o -q SystemUI.apk 'classes*.dex'
LC_ALL=C grep -a -c "Lcom/android/systemui/.../ViewState;" classes*.dex
```

## 6. 加可开关的 trace，证明因果

- 用 `debug.nebula.<名字>` 属性开关，读法照抄 `deckTrace()` / `SystemUiPanels.trace()`：反射调用 `SystemProperties`，每 2 秒读一次。
- 日志要同时打出"系统设的值 → 我们的值"，例如 `stock(s=1.0 a=1.0 z=3.0) -> deck(s=0.945 ...)`。
- 只在值确实不同时记录，这样日志条数就等于被拦下的闪烁次数。

## 7. 安装与验证

1. 构建：在仓库根目录 `.\gradlew.bat testDebugUnitTest assembleDebug`（PowerShell，JDK 21，见 `AGENTS.md`）。
2. 安装：`adb install -r`，等 3 秒，再 `setprop log.tag I`，然后 `su -c 'killall com.android.systemui'`。重启前先确认前台不是锁屏编辑器。
3. 确认 logcat 里有 `... hooks installed`，并且没有 `Failed to load class`。
4. 打开 trace，用相同区域重新录屏分析，对照 trace 条数和跳变数。
5. **最后一定要** `setprop log.tag S`，并关掉 trace 属性。
6. 在 `HANDOFF.md` 记下现象、机制、修法和数据。
