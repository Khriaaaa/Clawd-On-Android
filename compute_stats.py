#!/usr/bin/env python3
"""Clawd token 统计 v2：带文件级缓存，支持任意天数窗口 + 今天按小时细分。
零外部依赖，纯本地计算。输出 JSON 到 stdout，同时更新 /sdcard/OpenClaw/clawd/stats.json（默认窗口）。

用法:
  compute_stats.py [天数] [--output file] [--no-cache] [--window-min N]
  天数: 统计窗口天数，默认 1（今天 00:00 起）
  --window-min N: 最近 N 分钟（用于"近10分钟"）
"""
import json, glob, os, sys, time
from datetime import datetime, timedelta, timezone

# 路径全部支持环境变量覆盖，默认按 OpenClaw 标准家目录（~/.openclaw）解析，
# 任何 OpenClaw 环境都可用，不绑定特定用户。
#   OPENCLAW_SESSIONS_DIR: trajectory 会话目录（默认 ~/.openclaw/agents/main/sessions）
#   OPENCLAW_STATS_DIR:   统计输出目录（默认 ~/.openclaw/clawd）
# 注意：Android 版桌宠默认读 /sdcard/OpenClaw/clawd/stats_all.json，
# 如需喂给 Android 端，把 OPENCLAW_STATS_DIR 指到 /sdcard/OpenClaw/clawd 即可。
HOME_DIR = os.path.expanduser("~")
SESS_DIR = os.environ.get("OPENCLAW_SESSIONS_DIR",
                          os.path.join(HOME_DIR, ".openclaw/agents/main/sessions"))
STATS_DIR = os.environ.get("OPENCLAW_STATS_DIR",
                           os.path.join(HOME_DIR, ".openclaw/clawd"))
CACHE_FILE = os.path.join(STATS_DIR, ".filecache.json")
OUT_PATH = os.path.join(STATS_DIR, "stats.json")

def load_cache():
    try:
        with open(CACHE_FILE) as f:
            return json.load(f)
    except Exception:
        return {}

def save_cache(c):
    try:
        os.makedirs(os.path.dirname(CACHE_FILE), exist_ok=True)
        with open(CACHE_FILE, "w") as f:
            json.dump(c, f)
    except Exception:
        pass

def ts_to_ms(ts):
    """ISO 字符串或 epoch 数字 → epoch 毫秒"""
    if isinstance(ts, (int, float)):
        return int(ts * 1000) if ts < 1e12 else int(ts)
    if isinstance(ts, str):
        try:
            s = ts.strip()
            if s.endswith("Z"):
                s = s[:-1] + "+00:00"
            dt = datetime.fromisoformat(s)
            return int(dt.timestamp() * 1000)
        except (ValueError, OverflowError):
            return 0
    return 0

def parse_file_usage(path, cache, no_cache=False):
    """解析单个 trajectory 文件，优先用缓存（mtime+size 做 key）"""
    try:
        st = os.stat(path)
        key = f"{int(st.st_mtime)}:{st.st_size}"
    except OSError:
        return None, 0, 0
    if not no_cache and key in cache:
        v = cache[key]
        return (v["input"], v["output"], v["cacheRead"], v["reasoning"],
                v["total"], v["calls"], v["lastTs"], v.get("perModel", {}))
    agg = [0, 0, 0, 0, 0, 0, 0]
    per_model = {}
    try:
        with open(path, "r", errors="replace") as fh:
            for line in fh:
                if '"usage"' not in line:
                    continue
                try:
                    d = json.loads(line)
                except (ValueError, TypeError):
                    continue
                data = d.get("data") if isinstance(d, dict) else None
                if not isinstance(data, dict):
                    continue
                u = data.get("usage")
                if not isinstance(u, dict):
                    continue
                inp = int(u.get("input", 0) or 0)
                outp = int(u.get("output", 0) or 0)
                cr = int(u.get("cacheRead", 0) or 0)
                agg[0] += inp; agg[1] += outp; agg[2] += cr
                agg[3] += int(u.get("reasoningTokens", 0) or 0)
                agg[4] += int(u.get("total", 0) or 0)
                agg[5] += 1
                mid = d.get("modelId") or "unknown"
                m = per_model.setdefault(mid, {"input": 0, "output": 0, "cacheRead": 0,
                                               "peak": {"input": 0, "output": 0, "cacheRead": 0},
                                               "offpeak": {"input": 0, "output": 0, "cacheRead": 0}})
                m["input"] += inp; m["output"] += outp; m["cacheRead"] += cr
                tms = ts_to_ms(d.get("ts"))
                if PEAK_ENABLED:
                    seg_key = "peak" if is_peak_ms(tms) else "offpeak"
                    seg = m[seg_key]
                    seg["input"] += inp; seg["output"] += outp; seg["cacheRead"] += cr
                if tms > agg[6]:
                    agg[6] = tms
    except OSError:
        return None
    cache[key] = {"input": agg[0], "output": agg[1], "cacheRead": agg[2],
                  "reasoning": agg[3], "total": agg[4], "calls": agg[5], "lastTs": agg[6],
                  "perModel": per_model}
    return tuple(agg) + (per_model,)

def aggregate(day_cutoff, minute_cutoff=None, no_cache=False, ts_cutoff_ms=None):
    """聚合自 day_cutoff（epoch 秒）以来修改过的文件；
    minute_cutoff 非空时，只统计 usage 记录中 ts >= minute_cutoff 的条目（无缓存路径）；
    ts_cutoff_ms 非空时，按 usage 条目的真实 ts 字段过滤（用于天窗口精确切分，防跨天文件串味）"""
    cache = load_cache()
    total = [0, 0, 0, 0, 0, 0, 0]  # input, output, cacheRead, reasoning, total, calls, lastTs
    total_per_model = {}
    nfiles = 0
    use_ts_filter = ts_cutoff_ms is not None
    # 找 mtime >= day_cutoff 的 trajectory 文件（多留一点，ts 过滤收紧）
    for f in glob.glob(os.path.join(SESS_DIR, "*.trajectory.jsonl")):
        try:
            mt = os.path.getmtime(f)
        except OSError:
            continue
        if mt < day_cutoff:
            continue
        nfiles += 1
        if use_ts_filter:
            # 天窗口精确切分：逐条按真实 ts 过滤（不依赖文件 mtime）
            agg = scan_entries_since(f, ts_cutoff_ms)
            for i in range(7):
                total[i] += agg[i]
            merge_per_model(total_per_model, agg[7])
        elif minute_cutoff is None:
            agg = parse_file_usage(f, cache, no_cache)
            if agg is None:
                continue
            for i in range(7):
                total[i] += agg[i]
            merge_per_model(total_per_model, agg[7])
        else:
            # 分钟窗口：文件级聚合不够精确（缓存是文件级 lastTs），需按条目过滤
            # 优化：文件 lastTs < minute_cutoff 且缓存存在 → 整个文件无此窗口条目，跳过
            key = None
            try:
                st = os.stat(f)
                key = f"{int(st.st_mtime)}:{st.st_size}"
                v = cache.get(key)
                if v is not None and v["lastTs"] < minute_cutoff:
                    continue
            except OSError:
                pass
            agg = scan_entries_since(f, minute_cutoff)
            for i in range(7):
                total[i] += agg[i]
            merge_per_model(total_per_model, agg[7])
    save_cache(cache)
    return total, nfiles, total_per_model

def merge_per_model(dst, src):
    """把单个文件的 per_model 累加进总量"""
    if not src:
        return
    for mid, m in src.items():
        t = dst.setdefault(mid, {"input": 0, "output": 0, "cacheRead": 0,
                                 "peak": {"input": 0, "output": 0, "cacheRead": 0},
                                 "offpeak": {"input": 0, "output": 0, "cacheRead": 0}})
        t["input"] += m["input"]
        t["output"] += m["output"]
        t["cacheRead"] += m["cacheRead"]
        # 合并峰谷分段（兼容旧缓存：旧条目可能没有 peak/offpeak）
        for seg in ("peak", "offpeak"):
            if seg in m:
                tp = t[seg]
                sp = m[seg]
                tp["input"] += sp.get("input", 0)
                tp["output"] += sp.get("output", 0)
                tp["cacheRead"] += sp.get("cacheRead", 0)

def scan_entries_since(path, cutoff_ms):
    """逐条扫描 ts >= cutoff_ms 的 usage 条目"""
    agg = [0, 0, 0, 0, 0, 0, 0]
    per_model = {}
    try:
        with open(path, "r", errors="replace") as fh:
            for line in fh:
                if '"usage"' not in line:
                    continue
                try:
                    d = json.loads(line)
                except (ValueError, TypeError):
                    continue
                ts = d.get("ts")
                tms = ts_to_ms(ts)
                if tms and tms < cutoff_ms:
                    continue
                data = d.get("data") if isinstance(d, dict) else None
                if not isinstance(data, dict):
                    continue
                u = data.get("usage")
                if not isinstance(u, dict):
                    continue
                inp = int(u.get("input", 0) or 0)
                outp = int(u.get("output", 0) or 0)
                cr = int(u.get("cacheRead", 0) or 0)
                agg[0] += inp; agg[1] += outp; agg[2] += cr
                agg[3] += int(u.get("reasoningTokens", 0) or 0)
                agg[4] += int(u.get("total", 0) or 0)
                agg[5] += 1
                mid = d.get("modelId") or "unknown"
                m = per_model.setdefault(mid, {"input": 0, "output": 0, "cacheRead": 0,
                                               "peak": {"input": 0, "output": 0, "cacheRead": 0},
                                               "offpeak": {"input": 0, "output": 0, "cacheRead": 0}})
                m["input"] += inp; m["output"] += outp; m["cacheRead"] += cr
                # 按 ts 划分峰谷时段（北京时间，影响计费）
                if PEAK_ENABLED:
                    seg_key = "peak" if is_peak_ms(tms) else "offpeak"
                    seg = m[seg_key]
                    seg["input"] += inp; seg["output"] += outp; seg["cacheRead"] += cr
    except OSError:
        pass
    return agg + [per_model]

# 各模型官方单价（人民币 / 100万 tokens，官方定价页 RMB 平峰价）
# 缓存命中价 / 输入未命中价 / 输出价（元）
MODEL_PRICES = {
    "deepseek-v4-flash": {"cacheHit": 0.02, "cacheMiss": 1.0, "output": 2.0},
    "deepseek-v4-pro":   {"cacheHit": 0.025, "cacheMiss": 3.0, "output": 6.0},
    # 别名/第三方代理前缀的 DeepSeek 模型（价同官方）
    "ywd/deepseek-ai/deepseek-v4-flash": {"cacheHit": 0.02, "cacheMiss": 1.0, "output": 2.0},
    # 非 DeepSeek 模型：一律 0 价（不参与价格/命中率统计）
    "mimo-v2.5-pro":    {"cacheHit": 0, "cacheMiss": 0, "output": 0},
    "ywd/minimaxai/minimax-m3": {"cacheHit": 0, "cacheMiss": 0, "output": 0},
    "openai/gpt-oss-120b":      {"cacheHit": 0, "cacheMiss": 0, "output": 0},
}

# DeepSeek 模型白名单：只有这些模型参与价格与命中率统计。
# 判定依据 = provider 前缀（deepseek/ 或代理前缀 ywd/deepseek-ai/），
# 不按“名字含 flash/pro”猜——那会误伤 mimo-v2.5-pro、glm-4.6v-flash 等其他厂商模型。
DEEPSEEK_MODEL_IDS = {"deepseek-v4-flash", "deepseek-v4-pro",
                      "ywd/deepseek-ai/deepseek-v4-flash"}


def is_deepseek_model(model_id):
    """判断 modelId 是否属于 DeepSeek 模型。
    白名单精确匹配，或 provider 前缀命中（deepseek/ 及已知代理前缀）。"""
    if not model_id:
        return False
    if model_id in DEEPSEEK_MODEL_IDS:
        return True
    m = model_id.lower()
    # OpenClaw 标准 provider 前缀
    if m.startswith("deepseek/"):
        return True
    # 已知第三方代理前缀（api7749/ywd 等转发 DeepSeek 的渠道）
    if "/deepseek-ai/" in m or "/deepseek/" in m:
        return True
    return False

# 峰谷定价开关：官方说"即将采用"（8/6公告），但实测后台仍按平峰扣费，故默认关闭
# 待官方正式生效峰谷后再开。高峰时段：北京时间 9-12、14-18，2 倍价
PEAK_ENABLED = False
PEAK_MULTIPLIER = 2.0

# 向后兼容默认价（遇到未知模型时用 flash 价）
DEFAULT_PRICE = MODEL_PRICES["deepseek-v4-flash"]


def is_peak_hour(dt):
    """判断是否为高峰时段（北京时间 9:00-12:00、14:00-18:00）"""
    h = dt.hour
    return (9 <= h < 12) or (14 <= h < 18)


def is_peak_ms(tms):
    """按 epoch 毫秒（trajectory ts，UTC）判断是否高峰时段（北京时间）"""
    if not tms:
        return False
    try:
        # 显式按 UTC 转北京，不依赖本机时区（可移植到 NAS 等 UTC 机器）
        dt = (datetime.fromtimestamp(tms / 1000, tz=timezone.utc)
              + timedelta(hours=8)).replace(tzinfo=None)
        return is_peak_hour(dt)
    except (ValueError, OverflowError, OSError):
        return False


def price_for(model_id, dt=None):
    """按 modelId 取单价；非 DeepSeek 模型一律 0 价；dt 非空时叠加峰谷翻倍。"""
    if not model_id or not is_deepseek_model(model_id):
        base = {"cacheHit": 0, "cacheMiss": 0, "output": 0}
    else:
        base = None
        for key in MODEL_PRICES:
            if model_id == key:
                base = MODEL_PRICES[key]
                break
        if base is None:
            # 子串匹配：别名/前缀命中（仅限 DeepSeek 类）
            for key in MODEL_PRICES:
                if key in model_id or model_id in key:
                    if "flash" in model_id and "flash" in key:
                        base = MODEL_PRICES[key]
                        break
                    if "pro" in model_id and "pro" in key:
                        base = MODEL_PRICES[key]
                        break
        if base is None:
            base = DEFAULT_PRICE
    if PEAK_ENABLED and dt is not None and is_peak_hour(dt):
        return {k: v * PEAK_MULTIPLIER for k, v in base.items()}
    return base


def fetch_balance():
    """调 DeepSeek 官方 /user/balance 拿真实余额（元）。失败返回 None。
    key 从 OpenClaw 配置读取（OPENCLAW_CONFIG 环境变量指定，
    默认 ~/.openclaw/openclaw.json 的 models.providers.deepseek.apiKey）。"""
    import urllib.request
    try:
        cfg_path = os.environ.get("OPENCLAW_CONFIG",
                                  os.path.join(HOME_DIR, ".openclaw/openclaw.json"))
        cfg = json.load(open(cfg_path))
        key = cfg["models"]["providers"]["deepseek"]["apiKey"]
        req = urllib.request.Request(
            "https://api.deepseek.com/user/balance",
            headers={"Authorization": "Bearer " + key})
        with urllib.request.urlopen(req, timeout=15) as r:
            d = json.loads(r.read().decode())
        for bi in d.get("balance_infos", []):
            if bi.get("currency") == "CNY":
                return {
                    "total": float(bi.get("total_balance", 0)),
                    "granted": float(bi.get("granted_balance", 0)),
                    "topped_up": float(bi.get("topped_up_balance", 0)),
                    "is_available": bool(d.get("is_available")),
                }
    except Exception:
        return None
    return None


def compute_today_spend(balance):
    """基于余额快照算今日已用（元）。
    原理：今日已用 = 今天起点余额 + 今日充值 - 当前余额。
    检测到余额异常上涨视为充值，自动计入 topup。
    返回 (spend, snapshot)，并持久化到 balance_snapshot.json。"""
    SNAP = os.path.join(STATS_DIR, "balance_snapshot.json")
    today = datetime.now().strftime("%Y-%m-%d")
    snap = {}
    try:
        with open(SNAP) as f:
            snap = json.load(f)
    except Exception:
        pass
    cur = balance["total"]
    if snap.get("day") != today:
        # 新的一天：现在余额作为今天起点，今日已用从 0 起算
        snap = {"day": today, "start": cur, "topup": 0.0, "spend": 0.0}
    else:
        expected = snap.get("start", cur) + snap.get("topup", 0.0) - snap.get("spend", 0.0)
        if cur > expected + 0.01:
            # 余额异常上涨 = 充值
            snap["topup"] = snap.get("topup", 0.0) + (cur - expected)
        snap["spend"] = max(0.0, snap.get("start", cur) + snap.get("topup", 0.0) - cur)
    try:
        with open(SNAP, "w") as f:
            json.dump(snap, f)
    except Exception:
        pass
    return snap.get("spend", 0.0), snap


def build_result(total, nfiles, label, per_model=None):
    inp, out, cr, rs, tot, calls, last = total
    # 命中率仅统计 DeepSeek 模型（非 DeepSeek 的 token 不参与，避免污染指标）
    ds_cr = cr
    ds_inp = inp
    if per_model:
        ds_cr = sum(m.get("cacheRead", 0) for mid, m in per_model.items() if is_deepseek_model(mid))
        ds_inp = sum(m.get("input", 0) for mid, m in per_model.items() if is_deepseek_model(mid))
    denom = ds_cr + ds_inp
    hit = (ds_cr / denom) if denom > 0 else None
    # 成本（人民币）：仅 DeepSeek 模型计价（price_for 对非 DeepSeek 返回 0 价）
    cost_cny = 0.0
    if per_model:
        for model_id, m in per_model.items():
            if not is_deepseek_model(model_id):
                continue
            peak = price_for(model_id)
            if PEAK_ENABLED:
                # 启用高峰：offpeak 段按平峰价，peak 段按 2 倍价，输出/输入/缓存命中全部翻倍
                peak_price = {k: v * 2 for k, v in peak.items()}
                pkm = m.get("peak", {})
                opm = m.get("offpeak", None) or m  # 兼容无 offpeak 的旧缓存
                cost_cny += (pkm.get("cacheRead", 0) * peak_price["cacheHit"]
                             + pkm.get("input", 0) * peak_price["cacheMiss"]
                             + pkm.get("output", 0) * peak_price["output"]) / 1_000_000
                if opm is not m:
                    cost_cny += (opm.get("cacheRead", 0) * peak["cacheHit"]
                                 + opm.get("input", 0) * peak["cacheMiss"]
                                 + opm.get("output", 0) * peak["output"]) / 1_000_000
            else:
                cost_cny += (m["cacheRead"] * peak["cacheHit"]
                             + m["input"] * peak["cacheMiss"]
                             + m["output"] * peak["output"]) / 1_000_000
    else:
        # 兼容旧调用：无 per_model 时按 flash 统一算（已弃用）
        cost_cny = (cr * DEFAULT_PRICE["cacheHit"]
                    + inp * DEFAULT_PRICE["cacheMiss"]
                    + out * DEFAULT_PRICE["output"]) / 1_000_000
    result = {
        "label": label,
        "hit_rate": round(hit, 4) if hit is not None else None,
        "cache_read": cr, "input": inp, "output": out,
        "reasoning": rs, "total_tokens": tot, "calls": calls,
        "files": nfiles,
        # 成本：大数精确到块（本地日志反推有固有误差，不显示假精确的小数位）
        "cost_usd": round(cost_cny / 7.2, 0),
        "cost_cny": round(cost_cny),   # 取整到元，供徽章“约¥X”
        "cost_cny_exact": round(cost_cny, 2),  # 精确值保留，App 若要可读
        "updated": datetime.now().strftime("%H:%M:%S"),
        "date": datetime.now().strftime("%Y-%m-%d"),
    }
    if per_model:
        # 分模型命中率：仅 DeepSeek 模型（flash/pro 各自单独算，不混在一起）
        pmh = {}
        for mid, m in per_model.items():
            if not is_deepseek_model(mid):
                continue
            d2 = m.get("cacheRead", 0) + m.get("input", 0)
            pmh[mid] = round(m.get("cacheRead", 0) / d2, 4) if d2 > 0 else None
        result["per_model"] = per_model
        result["per_model_hit"] = pmh
    return result

def main():
    args = [a for a in sys.argv[1:]]
    days = 1
    out_path = None
    no_cache = "--no-cache" in args
    all_windows = "--all" in args
    minute_window = None
    if "--window-min" in args:
        i = args.index("--window-min")
        if i + 1 < len(args):
            try:
                minute_window = int(args[i + 1])
            except ValueError:
                pass
    if "--output" in args:
        i = args.index("--output")
        if i + 1 < len(args):
            out_path = args[i + 1]
    for a in args:
        if a.isdigit():
            days = max(1, int(a))
            break

    now = time.time()
    now_dt = datetime.now()
    day_start = datetime(now_dt.year, now_dt.month, now_dt.day)

    if all_windows:
        # 预计算全部窗口，写 stats_all.json 供 App 对话框零延迟切换
        day_cutoff = time.mktime(day_start.timetuple()) - 30 * 86400
        results = {}
        # 分钟窗口（逐条扫，先跑以便填充缓存）
        for mins, key in ((2, "2m"), (10, "10m"), (60, "1h")):
            cutoff_ms = int((now - mins * 60) * 1000)
            total, nfiles, pm = aggregate(day_cutoff, minute_cutoff=cutoff_ms, no_cache=no_cache)
            results[key] = build_result(total, nfiles, f"近{mins}分钟", per_model=pm)
        for d, key, label in ((1, "today", "今天"), (3, "3d", "近3天"),
                              (7, "7d", "近7天"), (30, "30d", "近30天")):
            # mtime 粗判往前多留一天防漏（含昨天活跃文件），由 ts 精扫收紧
            cutoff = time.mktime(day_start.timetuple()) - d * 86400
            # 精确窗口起点：今天00:00 - (d-1)天（d天窗口含今天，即 d-1 天前 00:00）
            ts_cutoff_ms = int((time.mktime(day_start.timetuple()) - (d - 1) * 86400) * 1000)
            total, nfiles, pm = aggregate(cutoff, no_cache=no_cache, ts_cutoff_ms=ts_cutoff_ms)
            results[key] = build_result(total, nfiles, label, per_model=pm)
        out = out_path or os.path.join(STATS_DIR, "stats_all.json")
        try:
            os.makedirs(os.path.dirname(out), exist_ok=True)
            balance = fetch_balance()
            spend = 0.0
            snap = None
            if balance:
                spend, snap = compute_today_spend(balance)
            with open(out, "w") as f:
                json.dump({"windows": results,
                           "balance": balance,
                           "today_spend": round(spend, 2) if balance else None,
                           "spend_snapshot": snap,
                           "updated": datetime.now().strftime("%H:%M:%S")},
                          f, ensure_ascii=False)
            # 兼容旧版 App：同步写 stats.json（today 窗口）
            with open(OUT_PATH, "w") as f:
                today = results.get("today", {})
                if balance:
                    today["balance"] = balance
                    today["today_spend"] = round(spend, 2)
                json.dump(today, f, ensure_ascii=False)
        except Exception as e:
            print(json.dumps({"error": str(e)}, ensure_ascii=False), file=sys.stderr)
        # stdout 只打摘要
        summary = {k: (v["hit_rate"], v["calls"]) for k, v in results.items()}
        print(json.dumps(summary, ensure_ascii=False))
        return

    day_cutoff = time.mktime(day_start.timetuple()) - days * 86400

    if minute_window:
        cutoff_ms = int((now - minute_window * 60) * 1000)
        total, nfiles, pm = aggregate(day_cutoff, minute_cutoff=cutoff_ms, no_cache=no_cache)
        result = build_result(total, nfiles, f"近{minute_window}分钟", per_model=pm)
    else:
        # 精确窗口起点：今天00:00 - (days-1)天；mtime 粗判(day_cutoff)多留一天防漏
        ts_cutoff = int((time.mktime(day_start.timetuple()) - (days - 1) * 86400) * 1000)
        total, nfiles, pm = aggregate(day_cutoff, no_cache=no_cache, ts_cutoff_ms=ts_cutoff)
        label = "今天" if days == 1 else f"近{days}天"
        result = build_result(total, nfiles, label, per_model=pm)

    # 输出
    out = out_path or OUT_PATH
    try:
        os.makedirs(os.path.dirname(out), exist_ok=True)
        with open(out, "w") as f:
            json.dump(result, f, ensure_ascii=False)
    except Exception as e:
        print(json.dumps({"error": str(e)}, ensure_ascii=False), file=sys.stderr)
    print(json.dumps(result, ensure_ascii=False))

if __name__ == "__main__":
    main()
