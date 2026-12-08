# R1 与 Polar H10 联合采集

Android 工程包含 R1 戒指采集 SDK 和配套的「场记」App。当前基线为 1.0.16。应用支持蓝牙采集、抖动校准、本地导出和可选的清华云盘上传。

## 工程结构

| 目录 | 内容 |
| --- | --- |
| `sdk/` | R1 蓝牙客户端、离线记录格式解析和单元测试 |
| `demo/src/main/java/com/ringfitness/capture/demo/` | 戒指在线推流、Polar H10 数据采集、重连、校准、裁剪和上传 |
| `demo/src/main/assets/` | 采集台和记录页的 HTML、CSS 和 JavaScript |
| `demo/src/test/` | 采集流程、重连、导出及模拟云盘测试 |

Polar H10 采集协议由 App 中的 `PolarRecorder.kt` 和 `H10Pmd.kt` 实现。构建无需安装 Python 或另行下载 Polar AAR。

## 构建

使用 JDK 17 或 21、Android SDK Platform 36 和项目自带的 Gradle Wrapper。最低支持 Android 11（API 30）。可在 Android Studio 中打开仓库根目录，或配置好 Android SDK 后在 PowerShell 运行以下命令。

```powershell
.\gradlew.bat :demo:assembleDebug :demo:testDebugUnitTest :sdk:testDebugUnitTest
```

首次构建需要下载 Gradle 和测试依赖。调试 APK 位于 `demo/build/outputs/apk/debug/demo-debug.apk`。在新电脑上生成的调试签名可能与原设备上的安装包不同。

## 本机配置

不提供配置也能构建。首次使用时在手机上分别选择设备。未配置云盘目录时，应用保留本机记录并在上传时显示原因，不会把采集文件发到云盘。

如需设置默认设备或上传目录，在仓库根目录复制一份配置模板。

```powershell
Copy-Item capture.local.properties.example capture.local.properties
```

- `CLOUD_SHARE` 填写清华云盘共享目录链接中 `/d/` 后的标识，不含斜杠。目录需允许上传。
- `RING_ADDRESS` 和 `POLAR_ADDRESS` 可填写设备蓝牙地址。手机已保存的选择优先。

修改配置后重新构建。配置值会写入 APK，请限制安装包的分发范围。切勿将本机配置、签名密钥、个人采集记录或 APK 提交到仓库。

## 采集和校准

双设备在线模式采集戒指 IMU 与 PPG，以及 H10 加速度、ECG、心率和 RR。开始和结束时按提示完成共同抖动。单端断连时另一端继续采集，双端断连时会话等待用户手动结束。两端都恢复采样后，App 再次提示抖动并记录确认窗口。1.0.16 的首尾拟合不使用重连窗口自动分段。

配置云盘后，新双设备会话自动上传校准后的共同区间。首尾动作无法可靠配对时，上传带 `_unpaired_raw_` 标识的原始包，包内注明失败原因。单设备会话和旧记录由用户手动选择上传。
