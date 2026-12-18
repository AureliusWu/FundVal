# 蜉蝣基金原生 Android 筹备与 ADB 验收

## 版本现状

- Web/PWA 仍由 `main` 独立维护；筹备基线为 `4fea1325deb6`（Web 16.0.3）。本方案不依赖市场改动草稿 #57/#58，也不更新 Pages。
- [现有 Android 正式包](https://github.com/AureliusWu/FundVal/releases/tag/v16.0.1-android.7) 是 v16.0.1、构建 `16000107`，包名 `io.github.aureliuswu.fundval`，最低 Android 8.0（API 26）；该包已在隔离 MuMu Android 15 上通过部分验收，不能算红米实机通过。
- [现有 Android 源码](https://github.com/AureliusWu/FundVal/tree/7e42b88e504152a1318f664a78734b7878a78f31/android) 使用 Java 原生容器 + 随 APK 打包的网页界面与 OCR，包含 Android 系统文件选择器和原生持仓检查点。它不是全原生界面。发行标签指向 `24c592861b83`，维护分支在其上一提交；维护分支不能直接合到当前 Web 主线。

## 下一版：先并行预览，再决定正式升级

| 阶段 | 做什么 | 才算完成 |
| --- | --- | --- |
| R0 筹备 | 保留现有 APK。明确数据边界和独立预览包名；准备只读 ADB 预检。 | 本文与预检可复用；不冒充真机测试。 |
| R1 原生预览 | 在独立的 `android-native/` 候选中使用 Kotlin + Jetpack Compose，全原生列表和详情；预览包使用独立应用 ID `io.github.aureliuswu.fundval.nativepreview`。先用合成数据核对自选、基金卡和详情。 | 空状态不填 0；正式净值、盘中估算分开，带日期与来源；飞行模式下缓存标旧、无缓存显示不可用；不启动 WebView。 |
| R2 联机与实机 | 给预览接公开只读行情，保留 R1 规则。先验证预览包可并存，再用合成数据验证冷启动、旋转、字体、前后台、强停后恢复和联网/断网。 | 记录候选版本、APK SHA-256、机型/系统版本和各测试结果；需要实际设备才标通过。 |
| R3 数据迁移与正式发布 | 持仓、迁移与 OCR 单独立项。用合成备份验证 Schema 3、份额、成本、版本不兼容、事务失败不覆盖与无重复迁移；确认版本与签名之后，再决定迁移路径和发布。 | 真实数据仅由用户发起导出、选择文件和确认迁移；任何一项证据缺失都保留旧版。 |

### 预览范围

- 预览为独立沙盒：不读取旧 APK 或浏览器数据，不填充真实持仓，不接 Gist/Token，不自动恢复原持仓，不迁移旧 WebView/检查点。
- 行情以现有公开只读数据契约为基线：`/estimates` 只读估值、`/holdings` 为公开披露的基金重仓（不等于用户持仓），本地基金目录为 `data/fund-catalog.json`。数字缺失保留为空；0% 与负数保留，部分响应不能覆盖未返回的成功缓存。净值基期、源报价时刻与本机获取时间分开；错误、过期交易日历或离线不得伪装成当天行情。先用合成样本对照 `test/fixtures/worker-contract-v16.js` 与 `test/valuation-period-v16.test.js`，再接线上行情。OCR、同步和持仓不进入 R1。
- 预览使用独立测试签名和独立应用 ID；不得把 debug APK、预览签名或新生成的 key 当作旧 APK 的覆盖升级。验收记录不含设备序列号、个人截图、金额、Token 或 Gist 标识。

## 红米 USB：分开做预检和安装

1. 用可信电脑与可传数据的 USB 线、解锁手机，打开开发者选项中的 USB 调试，并在手机上核对后接受该电脑的 RSA 授权。先不启用无线调试或 USB 安装；若实际安装时手机另有明确权限提示，再单独决定。检查不到手机时，优先检查线、USB 口、驱动与手机授权，避免先改电脑或手机配置。
2. 使用同一个官方 [SDK Platform-Tools](https://developer.android.com/tools/releases/platform-tools) 的 `adb.exe`。先手动断开、重连比对，确认哪条设备是红米；有其他 USB 设备时先断开，不能凭列表第一条猜测。示例（PowerShell）：

   ```powershell
   $adb = 'C:\AndroidTools\sdk\platform-tools\adb.exe'
   & $adb devices -l
   node scripts/android-adb-preflight.mjs $adb '<核对后的USB序列号>'
   ```

3. 预检只执行 ADB 设备枚举、核对唯一 USB 传输、读取 Android API 和当前用户下两个指定包的版本。它不装 APK、不读取应用数据、不输出序列号、不修改设备设置，也不尝试恢复或重启 ADB。设备 `unauthorized`、`offline`、只有 MuMu、设备未匹配或 API 不足时停止；USB 可用仍不等于 APK 可安装，也不证明签名或数据迁移。
4. 只有明确授权安装、候选 APK 已核对本地哈希、包名、签名及读取的最低 API 后，才用同一个 ADB 路径与显式 `-s <序列号>` 安装**独立预览包**。这一步不执行旧应用卸载、覆盖、清数据、强制降级或绕过系统限制。若预览包名意外与旧版相同，停止。

## 原包与数据保护

- 浏览器/PWA、原 APK 与原生预览包的本地数据分开。先确认用户实际使用的是哪一个；安装前不取用户文件、不拉取应用私有目录、不写云端。未来导出/回导先用合成 JSON，真实备份只由用户通过应用内导出保存到其选择的位置。
- 原 APK 的更新门槛：包名不变、沿用已发布签名、`versionCode` 严格高于已发布及设备安装版本、原生迁移已验证。现有 Windows 构建文档说明发布签名与 Windows 用户 DPAPI 关联；不使用 `-InitializeSigning` 重建、也不复制/提交私钥或密码。用 [apksigner](https://developer.android.com/tools/apksigner) 离线比较已发布 APK 与候选的证书，再核对目标设备安装版本的来源；无法确认就不上原包。保留旧 APK 供对照，不把降级覆盖当成回滚。
- 对现有 release 记录：APK SHA-256 为 `ac71e2e548c7132568a999eac458b0199df9b7083dbb0d8ed133f59c3eb576ba`（GitHub 发行记录；下载后用 `Get-FileHash -Algorithm SHA256` 本地复核）。本轮不生成、不签名、不上传 APK。

官方参考：[ADB](https://developer.android.com/tools/adb?hl=zh-CN) · [应用签名](https://developer.android.com/studio/publish/app-signing) · [版本号与降级限制](https://developer.android.com/studio/publish/versioning)。

本轮预检未在 Windows 或手机执行；无设备自检使用合成 ADB 响应，不访问任何设备：`node scripts/android-adb-preflight.mjs --self-test`。
