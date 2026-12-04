# QQ 机器人接入指南 (RikkaHub Agent · Pure Fork)

本 Fork 在保留原版 `RikkaHub Agent · Pure` 全部功能（80+ 设备工具、工作流、定时任务、专家子 Agent、冷记忆、用量账本、Telegram 机器人）的基础上，新增了**双协议 QQ 机器人连接**、**通用 Bot 通道优化**以及 **GitHub Actions 自动签名出包流水线**。

## 支持的连接协议

可在 **设置 → 连接 → QQ 机器人** 中切换以下三种连接模式：

1. **OneBot v11 正向 WebSocket（推荐，适配 NapCat / Lagrange / LLOneBot）**
   - RikkaHub 主动连接至 OneBot 服务端（如 `ws://127.0.0.1:3001` 或远程服务器 `wss://...`）。
   - 支持可选 `Access Token`（`Authorization: Bearer <token>` 与 `?access_token=<token>`）。
   - 支持自动重连退避（5s → 120s）与 `25s` 心跳保活。
2. **OneBot v11 反向 WebSocket**
   - RikkaHub 在手机端启动内置 RFC 6455 WebSocket 服务端（默认端口 `8080`，路径 `/onebot/v11/ws`），等待 NapCat/Lagrange 主动连入。
   - 适合同一局域网或 Termux 内本地部署，无需公网暴露服务端。
3. **QQ 官方机器人开放平台 API (`bot.q.qq.com`)**
   - 使用 `AppID` 与 `AppSecret` 自动获取并刷新 OAuth2 `AppAccessToken`。
   - 支持 QQ 群 `@机器人` (`GROUP_AT_MESSAGE_CREATE`)、QQ 单聊 (`C2C_MESSAGE_CREATE`)、频道 (`AT_MESSAGE_CREATE`) 与频道私信 (`DIRECT_MESSAGE_CREATE`)。
   - 内置沙箱环境切换与 Gateway `Identify` / `Resume` 断线续传、`msg_seq` 自动递增。

## 权限白名单与安全机制

- **默认严格拒绝**：白名单为空时拒绝所有来源（除非手动开启「允许所有人」）。
- **一键加白**：未授权用户向机器人发送一条消息后，通知栏与设置页会显示「最近被拦截发送者」，点击**一键加入白名单**即可放行。
- **支持格式**：支持填写 QQ 号、`openid`、`group:<群号>`、`qqgroup:<group_openid>` 或完整 `chatKey`（如 `ob:p:123456`、`ob:g:987654`、`qq:c2c:...`）。
- **文本端工具审批与 `ask_user` 问答**：
  - 触发敏感工具时，QQ 端会收到编号确认卡片，直接回复 `/allow`（或 `允许` / `Y`）、`/allow_chat`（本对话允许）或 `/deny`（或 `拒绝` / `N`）即可完成审批。
  - 若模型调用 `ask_user`，直接回复选项序号（如 `1`）或自定义文本即可。

## 内置本地指令（不消耗 Token）

- `/start` — 查看欢迎信息与当前模型
- `/help` — 查看完整指令列表
- `/new` 或 `/reset` — 开启新对话并清理旧上下文/临时授权
- `/stop` 或 `/cancel` — 立即中止当前生成与等待中的任务
- `/status` — 查看 QQ 协议连接状态、机器人 ID、当前助手与模型
- `/model [序号|名称]` — 查看可用聊天模型或快速切换模型
- `/ratelimit [数字|clear]` — 设置单次最大输出 Token 上限
- `/stream [on|off]` — 开关无障碍/浏览器自动截图推送
- `/doctor` — 运行应用权限与网络环境自检

## 新增 LLM 工具（LocalToolOption: `qq_bot`）

在助手的 **本地工具 → QQ 机器人** 启用后，模型可调用：
- `qq_status` / `qq_enable` / `qq_disable`
- `qq_add_whitelist` / `qq_remove_whitelist`
- `qq_set_default_chat` / `qq_set_assistant`
- `qq_send_message` / `qq_send_photo` / `qq_send_document`

## GitHub Actions 云端打包说明

- 推送代码到 `master` / `main` 或 `v*` 标签后，`.github/workflows/build.yml` 会自动执行：
  1. `:app:assemblePure`（R8 优化构建）
  2. `:app:testPureUnitTest` 与 `:ai:testDebugUnitTest`
  3. 自动使用仓库 Secrets（`ANDROID_KEYSTORE_BASE64` 等，未配置时自动生成测试签名密钥）对 APK 签名，产出可直接安装的 `*-pure-signed.apk`。
- 若推送 `v*` 标签，会自动创建 GitHub Release 并附带已签名 APK。
