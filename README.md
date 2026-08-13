# Clawd on Desk (Android)

把 Clawd 螃蟹桌宠搬到 Android 悬浮窗。它实时反映 OpenClaw 智能体的工作状态（思考 / 跑工具 / 打字 / 休息），并显示 DeepSeek 的缓存命中率与今日成本徽章。

本仓库是桌面版 [rullerzhou-afk/clawd-on-desk](https://github.com/rullerzhou-afk/clawd-on-desk)（AGPL-3.0）的 Android 移植版。Clawd 形象版权归 Anthropic。

## 组成

- `src/` — Android 悬浮窗服务（WebView 桌宠 + 状态机 + 徽章）
- `assets/` — SVG 动效前端（pet.html + 50+ 状态动画）
- `openclaw-plugin/` — OpenClaw 侧插件：把 agent 事件推送给桌宠（原版移植 + `CLAWD_HOST` 远程支持）
- `compute_stats.py` — OpenClaw 侧统计脚本：算 DeepSeek 缓存命中率 / 成本 / 余额，喂给徽章
- `build.sh` — 纯命令行构建（aapt2 + javac + d8 + apksigner）

## 快速开始

### 1. 装 App

构建（需要 Android SDK build-tools 34 + qemu 转译）：

```bash
./build.sh
# 产物: output/clawd-on-desk-android.apk
```

或直接用 release 的 APK。安装后授予悬浮窗权限，开启服务。

### 2. 装 OpenClaw 插件

把 `openclaw-plugin/` 装进 OpenClaw（要求 OpenClaw ≥ 2026.5.0）：

```bash
cp -r openclaw-plugin ~/.openclaw/plugins/clawd-on-desk
# 重启 gateway 或热重载插件
```

插件把 OpenClaw 事件映射成桌宠状态：

| 事件 | 桌宠状态 |
|---|---|
| session_start | idle |
| model_call_started | thinking |
| before/after_tool_call | working |
| model_call_ended | attention / error |
| before_compaction | sweeping |
| session_end | sleeping |

**同机场景**（OpenClaw 和桌宠在同一台设备）：默认走 `127.0.0.1:23333`，零配置。

**跨机场景**（OpenClaw 在 NAS/PC，桌宠在手机）：设置环境变量指向手机局域网 IP：

```bash
CLAWD_HOST=192.168.x.x  # 手机在局域网内的 IP
```

桌宠会尝试 23333~23337 端口，任一可用即连接成功。

### 3. 配统计徽章（可选）

`compute_stats.py` 读 OpenClaw 的 trajectory 日志，算缓存命中率与成本：

```bash
# 默认读 ~/.openclaw，输出到 ~/.openclaw/clawd/
python3 compute_stats.py --all

# 自定义环境
OPENCLAW_SESSIONS_DIR=/path/to/sessions \
OPENCLAW_STATS_DIR=/sdcard/OpenClaw/clawd \
OPENCLAW_CONFIG=/path/to/openclaw.json \
python3 compute_stats.py --all
```

配一个 cron 每 10 分钟跑一次，App 徽章自动刷新。

## 价格 / 命中率口径（重要）

**所有统计仅限 DeepSeek 模型**（`deepseek/` provider 及已知代理前缀如 `ywd/deepseek-ai/`）。其他模型（mimo、minimax、glm、gpt-oss、本地模型等）既不参与价格计算，也不参与命中率计算。

- **命中率** = 缓存命中 token ÷ (命中 + 未命中输入)，分模型（flash / pro）单独算，另有综合值
- **价格**：按 DeepSeek 官方价（元 / 百万 token）：

| 模型 | 缓存命中 | 输入未命中 | 输出 |
|---|---|---|---|
| deepseek-v4-flash | ¥0.02 | ¥1.0 | ¥2.0 |
| deepseek-v4-pro | ¥0.025 | ¥3.0 | ¥6.0 |

- **今日已用**：调 DeepSeek 官方 `/user/balance` 用余额差值法算（`OPENCLAW_CONFIG` 指向含 DeepSeek apiKey 的 openclaw.json）
- 非 DeepSeek 模型一律 0 价，不虚增成本

## 协议

AGPL-3.0。基于 [rullerzhou-afk/clawd-on-desk](https://github.com/rullerzhou-afk/clawd-on-desk) 修改。

- 原版代码与素材：AGPL-3.0（原作者 rullerzhou-afk）
- Clawd 形象：版权归 Anthropic（粉丝项目，非官方）
- 本项目新增代码：AGPL-3.0 + 禁止商业使用（仅个人/学习用途）
