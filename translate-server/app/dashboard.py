"""Self-contained live progress tracker and local WebUI dashboard."""

from __future__ import annotations

import ipaddress
import logging
import socket
import threading
import time
from collections import deque
from datetime import datetime
from typing import Any

import httpx

_MAX_HISTORY = 60
_MAX_LOGS = 150


class _DashboardLogHandler(logging.Handler):
    """Ring-buffer logging handler feeding live logs into DashboardTracker."""

    def __init__(self, tracker: DashboardTracker) -> None:
        super().__init__(level=logging.INFO)
        self._tracker = tracker
        self.setFormatter(logging.Formatter("%(asctime)s [%(levelname)s] %(message)s", "%H:%M:%S"))

    def emit(self, record: logging.LogRecord) -> None:
        try:
            msg = self.format(record)
            self._tracker.append_log(msg)
        except Exception:
            pass


class DashboardTracker:
    """Thread-safe tracker for active translation/glossary jobs, history, and logs."""

    def __init__(self) -> None:
        self._lock = threading.Lock()
        self._started_at = time.time()
        self._active_task: dict[str, Any] | None = None
        self._history: deque[dict[str, Any]] = deque(maxlen=_MAX_HISTORY)
        self._logs: deque[str] = deque(maxlen=_MAX_LOGS)
        self._stats = {
            "total_pages_translated": 0,
            "total_cache_hits": 0,
            "total_notext": 0,
            "total_glossaries_built": 0,
            "total_errors": 0,
        }
        self._log_handler = _DashboardLogHandler(self)

    def attach_logger(self, logger_name: str = "app") -> None:
        target = logging.getLogger(logger_name)
        if self._log_handler not in target.handlers:
            target.addHandler(self._log_handler)
            if target.level == logging.NOTSET or target.level > logging.INFO:
                target.setLevel(logging.INFO)

    def detach_logger(self, logger_name: str = "app") -> None:
        target = logging.getLogger(logger_name)
        if self._log_handler in target.handlers:
            target.removeHandler(self._log_handler)

    def append_log(self, line: str) -> None:
        with self._lock:
            self._logs.append(line)

    def start_task(
        self,
        kind: str,
        gallery_id: str = "",
        stage: str = "",
        current: int = 0,
        total: int = 0,
        detail: str = "",
    ) -> None:
        with self._lock:
            self._active_task = {
                "kind": kind,
                "gallery_id": gallery_id or "-",
                "stage": stage,
                "current": int(current),
                "total": int(total),
                "detail": detail,
                "started_at": time.time(),
            }

    def update_task(
        self,
        stage: str | None = None,
        current: int | None = None,
        total: int | None = None,
        detail: str | None = None,
    ) -> None:
        with self._lock:
            if self._active_task is None:
                return
            if stage is not None:
                self._active_task["stage"] = stage
            if current is not None:
                self._active_task["current"] = int(current)
            if total is not None:
                self._active_task["total"] = int(total)
            if detail is not None:
                self._active_task["detail"] = detail

    def finish_task(
        self,
        kind: str,
        gallery_id: str = "",
        detail: str = "",
        status: str = "ok",
        elapsed_ms: int = 0,
        cache: str = "",
        regions: int = 0,
    ) -> None:
        with self._lock:
            self._active_task = None
            self._append_event_unlocked(
                kind=kind,
                gallery_id=gallery_id,
                detail=detail,
                status=status,
                elapsed_ms=elapsed_ms,
                cache=cache,
                regions=regions,
            )

    def record_event(
        self,
        kind: str,
        gallery_id: str = "",
        detail: str = "",
        status: str = "ok",
        elapsed_ms: int = 0,
        cache: str = "",
        regions: int = 0,
    ) -> None:
        with self._lock:
            self._append_event_unlocked(
                kind=kind,
                gallery_id=gallery_id,
                detail=detail,
                status=status,
                elapsed_ms=elapsed_ms,
                cache=cache,
                regions=regions,
            )

    def _append_event_unlocked(
        self,
        kind: str,
        gallery_id: str,
        detail: str,
        status: str,
        elapsed_ms: int,
        cache: str,
        regions: int,
    ) -> None:
        if status == "error":
            self._stats["total_errors"] += 1
        elif kind == "glossary":
            self._stats["total_glossaries_built"] += 1
        elif kind == "page":
            if status == "notext":
                self._stats["total_notext"] += 1
            elif cache == "HIT":
                self._stats["total_cache_hits"] += 1
            else:
                self._stats["total_pages_translated"] += 1

        self._history.appendleft(
            {
                "time": datetime.now().strftime("%H:%M:%S"),
                "kind": kind,
                "gallery_id": gallery_id or "-",
                "detail": detail,
                "status": status,
                "elapsed_ms": int(elapsed_ms),
                "cache": cache,
                "regions": int(regions),
            }
        )

    def clear_history(self) -> None:
        with self._lock:
            self._history.clear()
            self._logs.clear()

    def snapshot(
        self,
        *,
        engine_name: str,
        model_loaded: bool,
        gpu: dict[str, Any],
        queue_depth: int,
        cache_entries: int,
        lan_urls: list[str],
        llm_ready: bool,
        llm_model: str,
    ) -> dict[str, Any]:
        with self._lock:
            active = dict(self._active_task) if self._active_task is not None else None
            if active is not None:
                active["elapsed_sec"] = round(max(0.0, time.time() - active["started_at"]), 1)
            return {
                "status": "busy" if active is not None else "ok",
                "uptime_sec": int(max(0.0, time.time() - self._started_at)),
                "engine": engine_name,
                "model_loaded": bool(model_loaded),
                "llm_ready": bool(llm_ready),
                "llm_model": llm_model,
                "gpu_name": str(gpu.get("gpu_name", "unavailable")),
                "vram_used_mb": int(gpu.get("vram_used_mb", 0)),
                "vram_total_mb": int(gpu.get("vram_total_mb", 0)),
                "queue_depth": int(queue_depth),
                "cache_entries": int(cache_entries),
                "lan_urls": lan_urls,
                "active_task": active,
                "stats": dict(self._stats),
                "history": list(self._history),
                "logs": list(self._logs)[-80:],
            }


def _is_virtual_or_unroutable_ip(ip: str) -> bool:
    try:
        addr = ipaddress.IPv4Address(ip)
    except ValueError:
        return True
    if addr.is_loopback or addr.is_link_local or addr.is_unspecified:
        return True
    # Filter WSL/Hyper-V (172.16.0.0/12) and VirtualBox host-only (192.168.56.0/24).
    if addr in ipaddress.IPv4Network("172.16.0.0/12"):
        return True
    if addr in ipaddress.IPv4Network("192.168.56.0/24"):
        return True
    return False


def get_lan_urls(port: int) -> list[str]:
    """Return usable LAN IPv4 base URLs for configuring EhViewer on phone."""
    found: list[str] = []
    seen: set[str] = set()
    try:
        hostname = socket.gethostname()
        for info in socket.getaddrinfo(hostname, None, family=socket.AF_INET):
            ip = info[4][0]
            if _is_virtual_or_unroutable_ip(ip):
                continue
            if ip not in seen:
                seen.add(ip)
                found.append(f"http://{ip}:{port}")
    except Exception:
        pass
    if not found:
        try:
            with socket.socket(socket.AF_INET, socket.SOCK_DGRAM) as s:
                s.connect(("8.8.8.8", 80))
                ip = s.getsockname()[0]
                if not _is_virtual_or_unroutable_ip(ip):
                    found.append(f"http://{ip}:{port}")
        except Exception:
            pass
    # Prefer typical home Wi-Fi subnets first (192.168.31.x / 192.168.0.x / 192.168.1.x).
    found.sort(
        key=lambda u: (
            0 if any(p in u for p in ("192.168.31.", "192.168.0.", "192.168.1.")) else 1,
            u,
        )
    )
    return found


def check_llm_ready(llm_base_url: str, timeout_sec: float = 0.8) -> bool:
    """Fast local probe for Sakura llama-server readiness."""
    base = (llm_base_url or "").strip().rstrip("/")
    if not base:
        return False
    try:
        with httpx.Client(trust_env=False) as client:
            resp = client.get(f"{base}/models", timeout=timeout_sec)
            return resp.status_code == 200
    except Exception:
        return False


DASHBOARD_HTML = r"""<!DOCTYPE html>
<html lang="zh-CN">
<head>
<meta charset="utf-8" />
<meta name="viewport" content="width=device-width,initial-scale=1" />
<title>EhTranslate 本地控制台</title>
<style>
  :root {
    --bg: #0f1117;
    --card: #171a23;
    --card-2: #1e2230;
    --border: #2a2f42;
    --text: #e6e9f2;
    --muted: #8b93a7;
    --accent: #5b8cff;
    --ok: #2ecc71;
    --warn: #f59e0b;
    --err: #ef4444;
  }
  * { box-sizing: border-box; }
  body {
    margin: 0; padding: 20px;
    background: var(--bg); color: var(--text);
    font-family: -apple-system, BlinkMacSystemFont, "Segoe UI", "Microsoft YaHei", sans-serif;
    line-height: 1.5;
  }
  .wrap { max-width: 1120px; margin: 0 auto; }
  header {
    display: flex; flex-wrap: wrap; align-items: center; justify-content: space-between;
    gap: 12px; margin-bottom: 18px;
  }
  .title-row { display: flex; align-items: center; gap: 12px; }
  h1 { margin: 0; font-size: 20px; font-weight: 600; }
  .pill {
    padding: 3px 10px; border-radius: 999px; font-size: 12px; font-weight: 600;
    background: rgba(46,204,113,.16); color: var(--ok); border: 1px solid rgba(46,204,113,.35);
  }
  .pill.busy {
    background: rgba(245,158,11,.16); color: var(--warn); border-color: rgba(245,158,11,.4);
  }
  .pill.err {
    background: rgba(239,68,68,.16); color: var(--err); border-color: rgba(239,68,68,.4);
  }
  .uptime { font-size: 13px; color: var(--muted); }
  .actions { display: flex; flex-wrap: wrap; gap: 8px; }
  button {
    cursor: pointer; border: 1px solid var(--border); background: var(--card-2);
    color: var(--text); border-radius: 8px; padding: 6px 12px; font-size: 13px;
  }
  button:hover { border-color: var(--accent); }
  button.primary { background: var(--accent); border-color: var(--accent); color: #fff; }
  button.danger { background: rgba(239,68,68,.16); border-color: rgba(239,68,68,.5); color: #ffb4b4; }
  button.danger:hover { background: var(--err); border-color: var(--err); color: #fff; }
  .lan-box {
    background: var(--card); border: 1px solid var(--border); border-radius: 12px;
    padding: 12px 16px; margin-bottom: 16px; display: flex; flex-wrap: wrap;
    align-items: center; gap: 10px;
  }
  .lan-label { font-size: 13px; color: var(--muted); }
  .lan-chip {
    display: inline-flex; align-items: center; gap: 8px;
    background: var(--card-2); border: 1px solid var(--border); border-radius: 8px;
    padding: 4px 10px; font-family: Consolas, monospace; font-size: 13px;
  }
  .grid {
    display: grid; grid-template-columns: repeat(auto-fit, minmax(230px, 1fr));
    gap: 12px; margin-bottom: 16px;
  }
  .card {
    background: var(--card); border: 1px solid var(--border); border-radius: 12px;
    padding: 14px 16px;
  }
  .card-label { font-size: 12px; color: var(--muted); margin-bottom: 6px; }
  .card-val { font-size: 20px; font-weight: 600; }
  .card-sub { font-size: 12px; color: var(--muted); margin-top: 6px; }
  .bar-bg {
    height: 8px; background: #0b0d13; border-radius: 999px; overflow: hidden; margin-top: 10px;
    border: 1px solid var(--border);
  }
  .bar-fill { height: 100%; background: var(--accent); width: 0%; transition: width .3s ease; }
  .bar-fill.warn { background: var(--warn); }
  .bar-fill.err { background: var(--err); }
  .active-panel {
    background: var(--card); border: 1px solid var(--border); border-radius: 12px;
    padding: 14px 16px; margin-bottom: 16px;
  }
  .active-head { display: flex; justify-content: space-between; align-items: center; font-size: 14px; }
  .section-title { font-size: 14px; font-weight: 600; margin: 0 0 10px 0; }
  table { width: 100%; border-collapse: collapse; font-size: 13px; }
  th, td { text-align: left; padding: 7px 8px; border-bottom: 1px solid var(--border); }
  th { color: var(--muted); font-weight: 500; }
  .badge {
    display: inline-block; padding: 2px 7px; border-radius: 6px; font-size: 11px; font-weight: 600;
    background: rgba(91,140,255,.16); color: var(--accent);
  }
  .badge.ok { background: rgba(46,204,113,.16); color: var(--ok); }
  .badge.notext { background: rgba(139,147,167,.18); color: var(--muted); }
  .badge.error { background: rgba(239,68,68,.18); color: var(--err); }
  pre.logs {
    margin: 0; background: #0b0d13; border: 1px solid var(--border); border-radius: 8px;
    padding: 10px 12px; max-height: 240px; overflow-y: auto; font-size: 12px;
    font-family: Consolas, "Courier New", monospace; color: #b7c0d6; white-space: pre-wrap;
  }
  .two-col { display: grid; grid-template-columns: 1.35fr 1fr; gap: 12px; }
  @media (max-width: 860px) { .two-col { grid-template-columns: 1fr; } }
  .toast {
    position: fixed; bottom: 18px; right: 18px; background: var(--card-2);
    border: 1px solid var(--accent); color: var(--text); padding: 8px 14px;
    border-radius: 8px; font-size: 13px; opacity: 0; transition: opacity .2s;
    pointer-events: none;
  }
  .toast.show { opacity: 1; }
</style>
</head>
<body>
<div class="wrap">
  <header>
    <div class="title-row">
      <h1>EhTranslate 本地翻译控制台</h1>
      <span id="statusPill" class="pill">连接中…</span>
      <span id="uptimeText" class="uptime"></span>
    </div>
    <div class="actions">
      <button onclick="unloadMit()">卸载视觉显存</button>
      <button onclick="clearHistory()">清空记录</button>
      <button class="primary" onclick="poll()">刷新状态</button>
      <button class="danger" onclick="shutdownServer()">停止服务</button>
    </div>
  </header>

  <div class="lan-box">
    <span class="lan-label">手机 EhViewer「翻译服务器地址」填下面任一局域网地址：</span>
    <span id="lanUrls" class="lan-label">检测中…</span>
  </div>

  <div class="grid">
    <div class="card">
      <div class="card-label">GPU / 显存占用</div>
      <div id="vramText" class="card-val">-</div>
      <div class="bar-bg"><div id="vramBar" class="bar-fill"></div></div>
      <div id="gpuName" class="card-sub">-</div>
    </div>
    <div class="card">
      <div class="card-label">模型状态</div>
      <div id="llmStatus" class="card-val">-</div>
      <div id="mitStatus" class="card-sub">-</div>
    </div>
    <div class="card">
      <div class="card-label">队列 / 磁盘缓存</div>
      <div id="queueCache" class="card-val">-</div>
      <div class="card-sub">本地 WebP 译图缓存</div>
    </div>
    <div class="card">
      <div class="card-label">本次会话统计</div>
      <div id="statsMain" class="card-val">-</div>
      <div id="statsSub" class="card-sub">-</div>
    </div>
  </div>

  <div class="active-panel">
    <div class="active-head">
      <strong id="activeTitle">当前空闲，等待手机 EhViewer 发起任务…</strong>
      <span id="activeMeta" class="uptime"></span>
    </div>
    <div class="bar-bg"><div id="activeBar" class="bar-fill"></div></div>
  </div>

  <div class="two-col">
    <div class="card">
      <h2 class="section-title">最近任务记录</h2>
      <table>
        <thead><tr><th>时间</th><th>类型</th><th>画廊</th><th>结果</th><th>耗时</th></tr></thead>
        <tbody id="historyBody"><tr><td colspan="5" style="color:var(--muted)">暂无记录</td></tr></tbody>
      </table>
    </div>
    <div class="card">
      <h2 class="section-title">实时日志</h2>
      <pre id="logBox" class="logs">等待日志输出…</pre>
    </div>
  </div>
</div>
<div id="toast" class="toast"></div>
<script>
function showToast(msg) {
  const el = document.getElementById('toast');
  el.textContent = msg;
  el.classList.add('show');
  setTimeout(() => el.classList.remove('show'), 1800);
}
function copyText(txt) {
  navigator.clipboard.writeText(txt).then(() => showToast('已复制: ' + txt)).catch(() => showToast('复制失败，请手动选中'));
}
function fmtUptime(s) {
  const h = Math.floor(s / 3600), m = Math.floor((s % 3600) / 60), sec = s % 60;
  return (h > 0 ? h + 'h ' : '') + m + 'm ' + sec + 's';
}
async function unloadMit() {
  try {
    const r = await fetch('/v1/dashboard/unload', { method: 'POST' });
    showToast(r.ok ? '已卸载 MIT 视觉模型显存' : '卸载失败');
    poll();
  } catch (e) { showToast('请求失败'); }
}
async function clearHistory() {
  try {
    await fetch('/v1/dashboard/clear', { method: 'POST' });
    showToast('已清空记录和日志');
    poll();
  } catch (e) {}
}
let stoppedByUser = false;
async function shutdownServer() {
  if (!confirm('确定要优雅停止翻译服务并释放显存与端口吗？')) return;
  try {
    const r = await fetch('/v1/dashboard/shutdown', { method: 'POST' });
    if (r.ok) {
      stoppedByUser = true;
      const pill = document.getElementById('statusPill');
      pill.textContent = '服务已停止';
      pill.className = 'pill err';
      document.getElementById('activeTitle').textContent = '服务已收到停止指令，正在释放显存与端口…';
      showToast('服务正在优雅退出');
    } else {
      showToast('停止请求失败');
    }
  } catch (e) {
    showToast('停止请求失败');
  }
}
async function poll() {
  if (stoppedByUser) return;
  try {
    const r = await fetch('/v1/dashboard/status');
    if (!r.ok) throw new Error('HTTP ' + r.status);
    const d = await r.json();
    const pill = document.getElementById('statusPill');
    pill.textContent = d.status === 'busy' ? '处理中' : '运行中';
    pill.className = 'pill ' + (d.status === 'busy' ? 'busy' : '');
    document.getElementById('uptimeText').textContent = '已运行 ' + fmtUptime(d.uptime_sec || 0);

    const lanBox = document.getElementById('lanUrls');
    if (d.lan_urls && d.lan_urls.length) {
      lanBox.innerHTML = d.lan_urls.map(u =>
        `<span class="lan-chip">${u}<button onclick="copyText('${u}')">复制</button></span>`
      ).join(' ');
    } else {
      lanBox.textContent = '未检测到局域网 IP';
    }

    const used = d.vram_used_mb || 0, total = d.vram_total_mb || 0;
    const pct = total > 0 ? Math.min(100, Math.round(used * 100 / total)) : 0;
    document.getElementById('vramText').textContent = total > 0 ? `${used} / ${total} MiB (${pct}%)` : '不可用';
    const vb = document.getElementById('vramBar');
    vb.style.width = pct + '%';
    vb.className = 'bar-fill' + (pct > 92 ? ' err' : pct > 80 ? ' warn' : '');
    document.getElementById('gpuName').textContent = d.gpu_name || '-';

    document.getElementById('llmStatus').textContent = d.llm_ready ? `${d.llm_model} 就绪` : `${d.llm_model} 未就绪`;
    document.getElementById('llmStatus').style.color = d.llm_ready ? 'var(--ok)' : 'var(--err)';
    document.getElementById('mitStatus').textContent = `视觉引擎 (${d.engine}): ` + (d.model_loaded ? '已加载在显存' : '按需加载 / 已卸载');

    document.getElementById('queueCache').textContent = `队列 ${d.queue_depth} / 缓存 ${d.cache_entries}`;
    const st = d.stats || {};
    document.getElementById('statsMain').textContent = `已译 ${st.total_pages_translated || 0} 页`;
    document.getElementById('statsSub').textContent = `缓存命中 ${st.total_cache_hits || 0} · 术语表 ${st.total_glossaries_built || 0} · 无字 ${st.total_notext || 0} · 错误 ${st.total_errors || 0}`;

    const act = d.active_task;
    const ab = document.getElementById('activeBar');
    if (act) {
      const tp = act.total > 0 ? Math.min(100, Math.round(act.current * 100 / act.total)) : 100;
      document.getElementById('activeTitle').textContent = `[${act.kind === 'glossary' ? '术语统一' : '单页翻译'}] ${act.gallery_id} — ${act.stage}`;
      document.getElementById('activeMeta').textContent = (act.total > 0 ? `${act.current}/${act.total} · ` : '') + `${act.elapsed_sec || 0}s`;
      ab.style.width = tp + '%';
    } else {
      document.getElementById('activeTitle').textContent = '当前空闲，等待手机 EhViewer 发起任务…';
      document.getElementById('activeMeta').textContent = '';
      ab.style.width = '0%';
    }

    const tbody = document.getElementById('historyBody');
    if (d.history && d.history.length) {
      tbody.innerHTML = d.history.map(h => {
        const cls = h.status === 'error' ? 'error' : h.status === 'notext' ? 'notext' : 'ok';
        const kindTxt = h.kind === 'glossary' ? '术语表' : '页面';
        return `<tr>
          <td>${h.time}</td>
          <td><span class="badge">${kindTxt}</span></td>
          <td>${h.gallery_id}</td>
          <td><span class="badge ${cls}">${h.detail || h.status}</span></td>
          <td>${((h.elapsed_ms || 0) / 1000).toFixed(2)}s</td>
        </tr>`;
      }).join('');
    } else {
      tbody.innerHTML = '<tr><td colspan="5" style="color:var(--muted)">暂无记录</td></tr>';
    }

    const logBox = document.getElementById('logBox');
    logBox.textContent = (d.logs && d.logs.length) ? d.logs.join('\n') : '等待日志输出…';
    logBox.scrollTop = logBox.scrollHeight;
  } catch (e) {
    const pill = document.getElementById('statusPill');
    pill.textContent = '连接断开';
    pill.className = 'pill err';
  }
}
poll();
setInterval(poll, 1500);
</script>
</body>
</html>
"""
