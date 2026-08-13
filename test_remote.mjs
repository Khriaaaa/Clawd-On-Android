// 验证 clawd-on-desk OpenClaw 插件的远程推送功能（CLAWD_HOST）
// 模拟：OpenClaw 侧跑插件 → HTTP POST 状态 → Android 桌宠 StateServer
// 用法: CLAWD_HOST=<host> node test_remote.mjs
import { createOpenClawRuntime, postStateToClawd, PLUGIN_ID } from "./openclaw-plugin/index.js";
import http from "http";

const PORT = 23334;
const HOST = process.env.CLAWD_HOST || "127.0.0.1";

let received = [];
let pass = 0, fail = 0;
const ok = (cond, msg) => { if (cond) { pass++; console.log(`  ✅ ${msg}`); } else { fail++; console.log(`  ❌ ${msg}`); } };

// 1. 模拟 Android 桌宠 StateServer（带 x-clawd-server 响应头）
const server = http.createServer((req, res) => {
  let body = "";
  req.on("data", (c) => (body += c));
  req.on("end", () => {
    received.push({ path: req.url, method: req.method, body });
    res.writeHead(200, {
      "Content-Type": "application/json",
      "x-clawd-server": "clawd-on-desk",
    });
    res.end('{"ok":true}');
  });
});

server.listen(PORT, "0.0.0.0", async () => {
  console.log(`[测试] 模拟桌宠服务器已启动: ${HOST}:${PORT}`);
  console.log(`[测试] CLAWD_HOST 实际生效值: ${HOST}`);
  console.log();

  // 2. 等 200ms 确保服务器就绪
  await new Promise((r) => setTimeout(r, 200));

  // 3. 测试 createOpenClawRuntime 的 handleHook 完整链路
  console.log("=== 测试 1: handleHook 完整链路 (model_call_started → thinking) ===");
  const runtime = createOpenClawRuntime();
  runtime.handleHook("model_call_started", { runId: "test-run-1" }, { sessionKey: "agent:main:webchat:xxx" });
  await new Promise((r) => setTimeout(r, 600));

  ok(received.length >= 1, "收到至少 1 个 POST");
  if (received.length) {
    const r = received[0];
    ok(r.method === "POST", `方法为 POST (实际 ${r.method})`);
    ok(r.path === "/state", `路径为 /state (实际 ${r.path})`);
    try {
      const j = JSON.parse(r.body);
      ok(j.state === "thinking", `state=thinking (实际 ${j.state})`);
      ok(j.event === "UserPromptSubmit", `event=UserPromptSubmit (实际 ${j.event})`);
      ok(j.agent_id === "openclaw", `agent_id=openclaw (实际 ${j.agent_id})`);
      ok(j.hook_source === "openclaw-plugin", `hook_source 正确 (实际 ${j.hook_source})`);
      console.log(`  📦 payload: ${JSON.stringify(j)}`);
    } catch (e) {
      fail++; console.log(`  ❌ payload 不是合法 JSON: ${e.message}`);
    }
  }

  // 4. 测试 postStateToClawd 直接调用
  console.log();
  console.log("=== 测试 2: postStateToClawd 直接推送 (sleeping) ===");
  received = [];
  postStateToClawd({ state: "sleeping", event: "SessionEnd", agent_id: "openclaw" });
  await new Promise((r) => setTimeout(r, 600));
  ok(received.length === 1, "收到 1 个 POST");
  if (received.length) {
    const j = JSON.parse(received[0].body);
    ok(j.state === "sleeping", `state=sleeping (实际 ${j.state})`);
  }

  // 5. 验证 hostname 确实用了 CLAWD_HOST（不是硬编码 127.0.0.1）
  console.log();
  console.log("=== 测试 3: hostname 是否使用 CLAWD_HOST ===");
  const src = await import("fs").then((fs) =>
    fs.readFileSync("./openclaw-plugin/index.js", "utf8"));
  ok(src.includes("hostname: CLAWD_HOST"), "代码使用 hostname: CLAWD_HOST");
  ok(!src.includes('hostname: "127.0.0.1"'), "无硬编码 hostname: \"127.0.0.1\"");

  // 6. 验证插件能跳过“非 Clawd”服务（真实环境 23333 无 x-clawd-server 头），
  //    命中正确响应头的 Clawd 服务器（23334）
  console.log();
  console.log("=== 测试 4: 跳过非 Clawd 服务，找到正确端口 ===");
  received = [];
  postStateToClawd({ state: "idle", event: "SessionStart", agent_id: "openclaw" });
  await new Promise((r) => setTimeout(r, 900));
  const hitGood = received.some((r) => r && r.body.includes("idle"));
  ok(hitGood, "带正确响应头的 Clawd 服务器(23334)最终收到状态");
  console.log(`  ℹ️ 23334 收到请求数: ${received.length} (23333 若被跳过则为预期)`);

  server.close();
  console.log();
  console.log(`========== 结果: ${pass} 通过, ${fail} 失败 ==========`);
  process.exit(fail > 0 ? 1 : 0);
});
