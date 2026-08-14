#!/usr/bin/env python3
"""Clawd token 统计 v3：纯命中率版，通用所有模型。

带文件级缓存，支持任意天数窗口 + 今天按小时细分。零外部依赖，纯本地计算。
输出 JSON 到 stdout，同时更新 /sdcard/OpenClaw/clawd/stats.json（默认窗口）。

本版本相较 v2 的变化：
- 命中率改为「通用」：所有模型都参与统计（不再限 DeepSeek 白名单）。
- 移除全部金钱/余额/费用逻辑（cost_cny/cost_usd/balance/today_spend 不再输出）。
- 新增「缓存健康」统计：从 promptCache.observation 提取缓存断裂次数及最常断因，
  用于诊断命中率变化（注入文件/工具列表变动都会 break 缓存）。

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
                m = per_model.setdefault(mid, {"input": 0, "output": 0, "cacheRead": 0})
                m["input"] += inp; m["output"] += outp; m["cacheRead"] += cr
                tms = ts_to_ms(d.get("ts"))
                if tms > agg[6]:
                    agg[6] = tms
    except OSError:
        return None
    cache[key] = {"input": agg[0], "output": agg[1], "cacheRead": agg[2],
                  "reasoning": agg[3], "total": agg[4], "calls": agg[5], "lastTs": agg[6],
                  "perModel": per_model}
    return tuple(agg) + (per_model,)

def scan_cache_health(path, cutoff_ms, agg_health):
    """逐条扫描 promptCache.observation，统计缓存健康（断裂次数 + 断裂原因）。
    agg_health: 就地累加的 dict，包含 broke/reasons/cacheRead。"""
    try:
        with open(path, "r", errors="replace") as fh:
            for line in fh:
                if '"promptCache"' not in line:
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
                pc = data.get("promptCache")
                if not isinstance(pc, dict):
                    continue
                o = pc.get("observation")
                if not isinstance(o, dict):
                    continue
                agg_health["cacheRead"] += int(o.get("cacheRead", 0) or 0)
                if o.get("broke"):
                    agg_health["broke"] += 1
                    for ch in o.get("changes", []) or []:
                        if isinstance(ch, dict) and ch.get("detail"):
                            det = ch["detail"]
                            agg_health["reasons"][det] = agg_health["reasons"].get(det, 0) + 1
                elif o.get("cacheRead", 0):
                    # 未断裂但有命中的记录：也算作“正常命中”次数
                    agg_health["hit"] += 1
    except OSError:
        pass


def aggregate(day_cutoff, minute_cutoff=None, no_cache=False, ts_cutoff_ms=None,
              with_health=False):
    """聚合自 day_cutoff（epoch 秒）以来修改过的文件；
    minute_cutoff 非空时，只统计 usage 记录中 ts >= minute_cutoff 的条目（无缓存路径）；
    ts_cutoff_ms 非空时，按 usage 条目的真实 ts 字段过滤（用于天窗口精确切分，防跨天文件串味）
    with_health 为真时，额外统计缓存健康（promptCache.observation）。"""
    cache = load_cache()
    total = [0, 0, 0, 0, 0, 0, 0]  # input, output, cacheRead, reasoning, total, calls, lastTs
    total_per_model = {}
    health = {"broke": 0, "hit": 0, "cacheRead": 0, "reasons": {}}
    nfiles = 0
    use_ts_filter = ts_cutoff_ms is not None
    eff_cutoff = ts_cutoff_ms if ts_cutoff_ms is not None else None
    min_cutoff = minute_cutoff
    # 找 mtime >= day_cutoff 的 trajectory 文件（多留一点，ts 过滤收紧）
    for f in glob.glob(os.path.join(SESS_DIR, "*.trajectory.jsonl")):
        try:
            mt = os.path.getmtime(f)
        except OSError:
            continue
        if mt < day_cutoff:
            continue
        nfiles += 1
        if with_health:
            scan_cache_health(f, eff_cutoff if eff_cutoff else (min_cutoff or 0), health)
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
    return total, nfiles, total_per_model, health

def merge_per_model(dst, src):
    """把单个文件的 per_model 累加进总量"""
    if not src:
        return
    for mid, m in src.items():
        t = dst.setdefault(mid, {"input": 0, "output": 0, "cacheRead": 0})
        t["input"] += m["input"]
        t["output"] += m["output"]
        t["cacheRead"] += m["cacheRead"]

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
                m = per_model.setdefault(mid, {"input": 0, "output": 0, "cacheRead": 0})
                m["input"] += inp; m["output"] += outp; m["cacheRead"] += cr
    except OSError:
        pass
    return agg + [per_model]

def build_result(total, nfiles, label, per_model=None, health=None):
    """命中率通用计算：对所有模型的 token 求 cacheRead/(cacheRead+input)。
    per_model 为空时退化为全局 input/cacheRead 计算。
    health: 缓存健康统计（broke/hit/cacheRead/reasons），用于诊断命中率变化原因。"""
    inp, out, cr, rs, tot, calls, last = total
    denom = cr + inp
    hit = (cr / denom) if denom > 0 else None
    result = {
        "label": label,
        "hit_rate": round(hit, 4) if hit is not None else None,
        "cache_read": cr, "input": inp, "output": out,
        "reasoning": rs, "total_tokens": tot, "calls": calls,
        "files": nfiles,
        "updated": datetime.now().strftime("%H:%M:%S"),
        "date": datetime.now().strftime("%Y-%m-%d"),
    }
    if health is not None:
        # 缓存健康：断裂次数 + 原因排名（observ.cacheRead 与 usage.cacheRead 互相印证）
        top = sorted(health.get("reasons", {}).items(), key=lambda kv: -kv[1])[:5]
        result["cache_health"] = {
            "broke": health.get("broke", 0),
            "hit_ok": health.get("hit", 0),
            "health_cache_read": health.get("cacheRead", 0),
            "break_rate": round(health.get("broke", 0) / max(1, health.get("broke", 0) + health.get("hit", 0)), 4),
            "top_break_reasons": [{"reason": k, "count": v} for k, v in top],
        }
    if per_model:
        # 分模型命中率：所有模型各自单独算
        pmh = {}
        for mid, m in per_model.items():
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
            total, nfiles, pm, health = aggregate(day_cutoff, minute_cutoff=cutoff_ms, no_cache=no_cache, with_health=True)
            results[key] = build_result(total, nfiles, f"近{mins}分钟", per_model=pm, health=health)
        for d, key, label in ((1, "today", "今天"), (3, "3d", "近3天"),
                              (7, "7d", "近7天"), (30, "30d", "近30天")):
            # mtime 粗判往前多留一天防漏（含昨天活跃文件），由 ts 精扫收紧
            cutoff = time.mktime(day_start.timetuple()) - d * 86400
            # 精确窗口起点：今天00:00 - (d-1)天（d天窗口含今天，即 d-1 天前 00:00）
            ts_cutoff_ms = int((time.mktime(day_start.timetuple()) - (d - 1) * 86400) * 1000)
            total, nfiles, pm, health = aggregate(cutoff, no_cache=no_cache, ts_cutoff_ms=ts_cutoff_ms, with_health=True)
            results[key] = build_result(total, nfiles, label, per_model=pm, health=health)
        out = out_path or os.path.join(STATS_DIR, "stats_all.json")
        try:
            os.makedirs(os.path.dirname(out), exist_ok=True)
            with open(out, "w") as f:
                json.dump({"windows": results,
                           "updated": datetime.now().strftime("%H:%M:%S")},
                          f, ensure_ascii=False)
            # 兼容旧版 App：同步写 stats.json（today 窗口）
            with open(OUT_PATH, "w") as f:
                json.dump(results.get("today", {}), f, ensure_ascii=False)
        except Exception as e:
            print(json.dumps({"error": str(e)}, ensure_ascii=False), file=sys.stderr)
        # stdout 只打摘要
        summary = {k: (v["hit_rate"], v["calls"]) for k, v in results.items()}
        print(json.dumps(summary, ensure_ascii=False))
        return

    day_cutoff = time.mktime(day_start.timetuple()) - days * 86400

    if minute_window:
        cutoff_ms = int((now - minute_window * 60) * 1000)
        total, nfiles, pm, health = aggregate(day_cutoff, minute_cutoff=cutoff_ms, no_cache=no_cache, with_health=True)
        result = build_result(total, nfiles, f"近{minute_window}分钟", per_model=pm, health=health)
    else:
        # 精确窗口起点：今天00:00 - (days-1)天；mtime 粗判(day_cutoff)多留一天防漏
        ts_cutoff = int((time.mktime(day_start.timetuple()) - (days - 1) * 86400) * 1000)
        total, nfiles, pm, health = aggregate(day_cutoff, no_cache=no_cache, ts_cutoff_ms=ts_cutoff, with_health=True)
        label = "今天" if days == 1 else f"近{days}天"
        result = build_result(total, nfiles, label, per_model=pm, health=health)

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
