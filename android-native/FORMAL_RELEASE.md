# 蜉蝣基金 Android 正式渠道准备

这份配置提供正式渠道的无签名构建和验收门禁，不代表可发布。当前未完成端内离线 OCR、分设备 Gist 同步或签名候选真机验收。

## 渠道矩阵

| 变体 | Application ID | 启用方式 | 默认首页 |
| --- | --- | --- | --- |
| `previewDebug` | `io.github.aureliuswu.fundval.nativepreview` | 默认；保留原调试签名配置和预览身份 | 原离线演示和固定公开例子 |
| `productionRelease` | `io.github.aureliuswu.fundval.native` | 仅显式启用；非 debuggable，无签名 | “蜉蝣基金（原生）”，入口为我的持仓、我的自选、持仓备份与迁移 |

不生成 `productionDebug` 或 `previewRelease`。演示数据、固定例子及其界面文本只在 `src/preview` 编译。新正式渠道不使用演示或预览同意状态；持仓、自选和备份均从自己的沙盒开始。旧正式包 `io.github.aureliuswu.fundval` 及预览可以并存，均不覆盖。迁移仅通过所选 Schema 3 JSON，不读取其他应用沙盒。

## 构建与核验

从本目录使用本机已批准的 JDK 17 和 Android SDK（API 35，Build Tools 35.0.0）。例如：

```sh
./gradlew :app:assemblePreviewDebug :app:testPreviewDebugUnitTest :app:lintPreviewDebug
./gradlew -PfundvalProduction=true -PfundvalProductionVersionName=17.0.0 -PfundvalProductionVersionCode=17000000 -PfundvalProductionPreviousVersionCode=0 :app:assembleProductionRelease :app:testProductionReleaseUnitTest :app:lintProductionRelease
python -B -m unittest discover -s tools -p test_verify_production_apk.py
```

Windows 使用 `gradlew.bat` 或 `.\gradlew.bat`。上面的 17.0.0/17000000 只是构建示例，不声明发布版本。正式版本名必须是非占位的稳定 X.Y.Z；versionCode 必须大于此前批准发布的 **.native** 版本号，首次才可用前序 0。构建只会验证调用方传入的前序值，所以 release 负责人须用上一份已签版的发布记录或清单核对它，不将旧正式包或预览的编号混入。

正式构建输出位于 `app/build/outputs/apk/production/release/`，应用 label 为“蜉蝣基金（原生）”。对**实际 APK**核验，示例：

```sh
python tools/verify_production_apk.py app/build/outputs/apk/production/release/app-production-release-unsigned.apk --build-tools /path/to/android-sdk/build-tools/35.0.0 --version-name 17.0.0 --version-code 17000000 --previous-version-code 0 --signature unsigned
```

本仓代码不会签名，既不接受也不读取签名私钥、口令或密钥库。仅在通过产品发布门禁且获准时，在受控 Windows 环境对对齐后的同一无签名候选使用专用正式密钥签名。留存未签名与已签 APK 的 SHA-256，已签产物用相同参数再跑上述命令，改为其实际文件路径和 `--signature windows-signed`。脚本要求 Android v2 验证通过，且只有一位签名者，证书 SHA-256 与批准的下列公开指纹完全一致：

`9016e314d040d8002d028ab1a6ad65f43c71eb8b8ee05ae7129d1bac16d48fe1`

核验同时要求包名、label、版本、SDK、非 debuggable、非 testOnly，排除已知演示数据和文本，从“无签名”输入拒绝 v1/V2/V3 签名块及旁置 v4 签名。本脚本不代替真机、安装或产品功能验收；不会把签名材料传进仓库或云构建。

## 未完成的能力与验收

- **离线 OCR**：从系统文件选择器或照片选择器接收用户主动选图，完全在进程内识别。先用有来源和许可证的固定中文模型在真实 Android 环境比对一个可维护的原生离线运行时；按原版行布局与 A/C、人民币/外币规则回归。长截图逐块串行、限制尺寸和内存，照旧不跨行猜字段、不上传截图或记录原文。核对识别候选并手填真实份额、明确确认后才走受保护的持仓事务。先用合成长截图和差错样例，不用真实账户验证。
- **Gist 同步**：默认关闭。先复刻仓内 Schema 3 和原设备分片合同，旧文件永久只读。首次仅前台手动连接；令牌默认仅保存在内存，需要记住时才使用 Android Keystore 保护的加密存储，不使用明文配置、WebView、日志或备份传递凭据。预览更新范围，保留本机设备 ID；只写本设备 V3 分片，写后读回，不确定时保留待同步状态，不宣称成功。用本地假服务模拟冲突、令牌撤回和写后失败，再用独立测试 Gist 验证；不要用用户真实持仓或生产 Gist。
- **正式候选**：合成持仓手工新增、退出重启、导出再导入、空备份、冲突、离线/刷新、状态恢复、窄屏与屏幕阅读器；Android 系统文件选择器真实运行；同时核验和旧包并存，旧应用及数据未动。通过后才讨论发布；不做卸载、清除数据或重签旧应用。
