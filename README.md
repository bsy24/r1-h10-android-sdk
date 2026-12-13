# Capsule 管理台（PC / Android 共用）

零运行时第三方依赖的静态网页。Windows Chrome/Edge 支持 BLE 或 USB，Android Chrome 使用 BLE。直接连接 M5，不经过云端，不上传设备编号。

## PC 启动

在本目录运行（Node.js 20+）：

```powershell
node server.mjs
```

打开电脑版 **http://localhost:8765/** 或手机版 **http://localhost:8765/mobile.html**（也可通过 `/mobile` 访问）。电脑 Chrome/Edge 支持蓝牙或 USB，手机 Chrome 使用蓝牙连接。设备必须已烧录本项目的采集/管理固件；原厂固件不会提供该协议。

## Android 打开

Web Bluetooth 要求安全来源。不能把 PC 的 `http://192.168.x.x:8765` 当作可用的安卓蓝牙页面。

两种方式：

1. 将本目录的全部静态文件（`index.html`、`mobile.html`、`style.css`、`app.js`、`protocol.js`、`transport.js`、`manifest.webmanifest`、`sw.js`、`icon.svg`）托管到任意 HTTPS 静态站点（如 GitHub Pages），用 Android Chrome 打开 `mobile.html`，还可点浏览器菜单“添加到主屏幕”像 App 一样使用。
2. 本地开发时，手机启用 USB 调试并授权本机，执行 `adb reverse tcp:8765 tcp:8765`，再在手机 Chrome 打开 `http://localhost:8765/mobile.html`。PC 服务必须保持运行，USB 调试连接也需保持。测试结束可以执行 `adb reverse --remove tcp:8765`。
3. 如本机有可信局域网 HTTPS 证书，也可通过环境变量 `HOST=0.0.0.0 HTTPS_CERT=... HTTPS_KEY=... node server.mjs` 直接启动 HTTPS 服务。

通过 HTTPS 访问管理页后，手机可直接蓝牙管理 M5，无需 PC。管理手机无需在运动中随身携带。

## 使用

1. 连接 M5，查看实时电量、电压、预计续航分钟数（对照 100 分钟典型场次）、SD 卡状态与固件版本；可随时点“刷新电量 / 查电量”更新。
2. 填写 Polar 的 8 位编号以及戒指短编号；支持 Web Bluetooth 的浏览器也可直接点「蓝牙点选」从周边 `Polar H10 <编号>` / `RR_<编号>` 自动填入（不连接传感器）。
3. 点击“保存到 M5”。只有在写入、读回、与目标内容匹配后才显示成功。
4. 编号留空可清除对应默认设置。戒指编号保留大小写，最多 32 个 UTF-8 字节。
5. M5 正在连接、校准、采集或保存时，输入框和保存按钮禁用，编号仍可查看。固件也会拒绝写入，避免绕过页面修改。
6. 拔电重启后重新读取，验证配置持久化。

Capsule 会在第一次短按 WAKE 时按已保存的编号连接两台设备，依次匹配 `Polar H10 <编号>` 和 `RR_<短编号>`，随后按 5 次短按流程完成起始抖动、运动采集与结束抖动保存。管理页在运动过程中可以断开。[Capsule 固件源码和按键说明](https://github.com/LiuJiaqi2005/m5-capsule-capture)

连接超时后的写入结果可能不确定；重新连接并读取确认，不盲目重试写入。初版是本地开发管理接口，没有账户、BLE 加密绑定或访问控制；用于受控开发环境，正式部署前应增加管理模式和访问认证。

## 检查

```powershell
node --test test/*.test.mjs
```

测试验证编号、字节长度、碎片重组、陈旧响应过滤、失败传播、操作串行化和采集期间界面锁定。`test/browser.mjs` 使用显式模拟 BLE 响应验证 1280px/390px 布局、保存读回和采集启动竞争；截图位于被 Git 忽略的 `test-results/`。实机 BLE、ADC 标定和电源循环仍需单独验证。

2026-12-11 已完成 USB 与 BLE 管理协议实机验证，以及硬件复位后的配置读回。
