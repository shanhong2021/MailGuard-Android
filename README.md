# MailGuard 四分类邮件管家 · Android 版

四分类规则：**验证码 > 白名单 > 黑名单 > 灰名单**。纯 Java 原生实现，零第三方依赖，无广告、无统计 SDK。

## 下载安装

- 固定下载地址（始终指向最新正式版）：
  https://github.com/shanhong2021/MailGuard-Android/releases/latest/download/MailGuard-Android.apk
- 也可以访问 [Releases 页面](https://github.com/shanhong2021/MailGuard-Android/releases) 下载 `MailGuard-Android.apk`。
- 系统要求：Android 8.0（API 26）及以上。
- 覆盖安装会保留已添加的账号、名单和字号设置；如提示“未知来源”，请允许本次安装。

## 主要功能

- **自动四分类**：只自动识别验证码邮件；命中黑名单的进原生垃圾箱，白名单进收件箱，灰名单进灰箱；优先级为 `验证码 > 白名单 > 黑名单 > 灰名单`。
- **人工归类覆盖**：手动把邮件加入白/黑/验证码名单后覆盖发件人规则，并归拢相关邮件。
- **多账号独立管理**：各邮箱数据与筛选独立；顶部账号胶囊可一键切换只看某个账号，「全部账号」恢复合并查看。
- **电脑账号一键同步到手机**：与电脑版（MailGuard Windows）在同一 Wi-Fi 下，自动搜索电脑、经电脑弹窗确认后加密回传账号授权码与名单，无需在手机上逐个重输邮箱密码；也支持通过微信/文件传输导入加密同步包（zip）。
- **自定义文件夹浏览**：顶部「自定义文件夹」查看服务器上的自建文件夹，支持阅读全文、回复、加入白/黑名单（系统目录如已发送、草稿等自动隐藏）。
- **完整阅读与回复**：点开邮件查看全文；支持引用原文回复、添加文件附件（SMTP SSL，单封附件上限约 18MB）。
- **字号调节**：默认大字号，底部「字号」按钮或双指缩放可在 85%～165% 之间调整。

## 电脑端配合

- Windows 桌面版仓库：https://github.com/shanhong2021/MailGuard-Windows
- 电脑端「安卓版下载」弹窗里的二维码固定指向本仓库最新正式版 `MailGuard-Android.apk`。

## 隐私说明

- 邮箱授权码与名单仅保存在手机本地应用私有目录；局域网同步全程使用临时密钥加密传输，并需电脑端人工确认后才发送。
- 本应用只连接你配置的邮箱服务器（IMAP/SMTP），不经过任何第三方中转服务器。

## 本地构建

环境：JDK 17、Gradle 8.8、Android SDK 34。

```bash
gradle clean assembleDebug
# 产物位于 app/build/outputs/apk/debug/app-debug.apk
```
