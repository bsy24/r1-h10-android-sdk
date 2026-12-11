# Capsule 管理台（PC / Android 共用）

零运行时第三方依赖的静态网页。Windows Chrome/Edge 支持 BLE 或 USB，Android Chrome 使用 BLE。直接连接 M5，不经过云端，不上传设备编号。

## PC 启动

在本目录运行（Node.js 20+）：

```powershell
node server.mjs
```

打开 **http://localhost:8765**。选择“蓝牙连接”，或者用 USB 数据线连接 Capsule 后选择“USB 连接”。设备必须已烧录本项目的管理固件；原厂固件不会提供该协议。

## Android 打开

Web Bluetooth 要求安全来源。不能把 PC 的 `http://192.168.x.x:8765` 当作可用的安卓蓝牙页面。

两种方式：

1. 将本目录的 `index.html`、`style.css`、`app.js`、`protocol.js`、`transport.js` 放在你管理的 HTTPS 静态站点上，用 Android Chrome 打开。当前未发布站点。
2. 本地开发时，手机启用 USB 调试并授权本机，执行 `adb reverse tcp:8765 tcp:8765`，再在手机 Chrome 打开 `http://localhost:8765`。PC 服务必须保持运行，USB 调试连接也需保持。测试结束可以执行 `adb reverse --remove tcp:8765`。

通过 HTTPS 访问管理页后，手机可直接蓝牙管理 M5，无需 PC。管理手机无需在运动中随身携带。

## 使用

1. 连接 M5，读取电压、估算电量、SD 状态和配置。
2. 填写 Polar 的 8 位编号，以及戒指的短编号。页面不扫描、不连接 Polar/戒指。
3. 点击“保存到 M5”。只有在写入、读回、与目标内容匹配后才显示成功。
4. 编号留空可清除对应默认设置。戒指编号保留大小写，最多 32 个 UTF-8 字节。
5. M5 正在连接、校准、采集或保存时，输入框和保存按钮禁用，编号仍可查看。固件也会拒绝写入，避免绕过页面修改。
6. 拔电重启后重新读取，验证配置持久化。

Capsule 会在第一次短按 WAKE 时按已保存的编号连接两台设备，依次匹配 `Polar H10 <编号>` 和 `RR_<短编号>`。后续三次按键用于起始对时与录制、结束对时、停止并保存。管理页在运动过程中可以断开。[Capsule 固件源码和按键说明](https://github.com/LiuJiaqi2005/m5-capsule-capture)

连接超时后的写入结果可能不确定；重新连接并读取确认，不盲目重试写入。初版是本地开发管理接口，没有账户、BLE 加密绑定或访问控制；用于受控开发环境，正式部署前应增加管理模式和访问认证。

## 检查

```powershell
node --test test/*.test.mjs
```

测试验证编号、字节长度、碎片重组、陈旧响应过滤、失败传播、操作串行化和采集期间界面锁定。`test/browser.mjs` 使用显式模拟 BLE 响应验证 1280px/390px 布局、保存读回和采集启动竞争；截图位于被 Git 忽略的 `test-results/`。实机 BLE、ADC 标定和电源循环仍需单独验证。

2026-12-11 已完成 USB 与 BLE 管理协议实机验证，以及硬件复位后的配置读回。
