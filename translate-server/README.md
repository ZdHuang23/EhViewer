# eh-translate-server

面向 EhViewer 的本地 GPU 漫画翻译网关服务（FastAPI），支持优先级调度、SingleFlight 去重、磁盘 LRU 缓存、零文本 `204` 哨兵以及空闲显存卸载。

## 硬件建议（RTX 4080 SUPER 16GB）

RTX 4080 SUPER（16 GiB VRAM，Ada Lovelace / sm_89）可同时承载 `manga-image-translator`（检测 + OCR + 修复 + 渲染）与本地 SakuraLLM（`llama-server`）：

- **均衡推荐（首选）**：`Sakura-7B/8B` 量化版（`Q6_K` 或 `Q8_0`，约 6–8 GB 显存），留出充足显存给漫画 OCR/修图与 KV Cache，翻页速度与稳定性最佳。
- **高质量选项**：`Sakura-14B Q4_K_M`（约 9 GB 显存），翻译质量更高，建议控制上下文 `-c 4096` 并开启空闲卸载。

## 快速开始（Mock 测试模式）

1. 复制环境变量配置：
   ```powershell
   Copy-Item .env.example .env
   ```
2. 创建 Python 3.11 虚拟环境并安装核心依赖：
   ```powershell
   .\scripts\setup_gpu_engine.ps1
   ```
3. 启动服务（默认 `EH_TRANSLATE_ENGINE=mock`）：
   ```powershell
   .\scripts\start_server.ps1
   ```
4. 验证健康检查：
   ```powershell
   Invoke-RestMethod http://127.0.0.1:5050/v1/health
   ```

Mock 引擎使用 Pillow 生成半透明测试角标（`[MOCK JA->ZH-CN]`），对纯色/空白图返回 `204 No Content`，可用于离线联调客户端和缓存。

## 切换到 GPU 模式（manga-image-translator + SakuraLLM）

1. 安装 CUDA 版 PyTorch 与 `manga-image-translator`：
   ```powershell
   .\scripts\setup_gpu_engine.ps1 -InstallGpuDeps
   ```
2. 启动 OpenAI 兼容的 SakuraLLM `llama-server`：
   ```powershell
   # 均衡推荐（Sakura-7B Q8_0 / Q6_K）
   llama-server -m C:\models\sakura-7b-qwen2.5-v1.0-q8_0.gguf --host 127.0.0.1 --port 8080 -ngl 99 -c 4096 --alias sakura-7b

   # 高质量（Sakura-14B Q4_K_M）
   llama-server -m C:\models\sakura-14b-qwen2.5-v1.0-q4_k_m.gguf --host 127.0.0.1 --port 8080 -ngl 99 -c 4096 --alias sakura-14b
   ```
3. 修改 `.env`：
   ```env
   EH_TRANSLATE_ENGINE=mit
   EH_TRANSLATE_LLM_BASE_URL=http://127.0.0.1:8080/v1
   EH_TRANSLATE_LLM_MODEL=sakura-7b
   EH_TRANSLATE_IDLE_UNLOAD_SEC=600
   ```
4. 重启 `.\scripts\start_server.ps1`。

> 模型为懒加载模式：首次收到翻译请求时加载权重，空闲超过 `EH_TRANSLATE_IDLE_UNLOAD_SEC` 秒后自动调用 `unload()` 并清空 CUDA 缓存。

## 常用 `.env` 配置

| 变量 | 默认值 | 说明 |
| --- | --- | --- |
| `EH_TRANSLATE_HOST` | `0.0.0.0` | 监听地址 |
| `EH_TRANSLATE_PORT` | `5050` | 监听端口 |
| `EH_TRANSLATE_TOKEN` | 空 | 可选 Bearer Token；非空时 `/v1/health` 与 `/v1/translate/page` 均校验 |
| `EH_TRANSLATE_ENGINE` | `mock` | 引擎：`mock` 或 `mit` |
| `EH_TRANSLATE_CACHE_DIR` | `./data/cache` | 持久磁盘缓存目录 |
| `EH_TRANSLATE_CACHE_MAX_MB` | `2048` | LRU 缓存上限（MB） |
| `EH_TRANSLATE_IDLE_UNLOAD_SEC` | `600` | 空闲自动卸载秒数（`0` 关闭） |
| `EH_TRANSLATE_MAX_QUEUE` | `8` | 队列上限；满载时优先丢弃最早的 `priority=1` 预取任务 |
| `EH_TRANSLATE_MAX_IMAGE_MB` | `25` | 单张图片最大体积（超过返回 `413`） |
| `EH_TRANSLATE_WEBP_QUALITY` | `88` | WebP 输出质量 |
| `EH_TRANSLATE_MIT_CONFIG` | 空 | 可选 `manga-image-translator` JSON 配置文件路径 |
| `EH_TRANSLATE_LLM_BASE_URL` | `http://127.0.0.1:8080/v1` | OpenAI 兼容 LLM 接口地址 |
| `EH_TRANSLATE_LLM_MODEL` | `sakura-7b` | 模型名称 / alias |

## Windows 防火墙放行

在**管理员 PowerShell** 中放行 `5050` 端口：

```powershell
New-NetFirewallRule -DisplayName "EH Translate Server" -Direction Inbound -Protocol TCP -LocalPort 5050 -Action Allow
```

## Tailscale 远程访问

1. 在 PC 与手机上安装并登录同一个 Tailscale 网络。
2. 查看 PC 的 Tailscale IP（如 `100.x.y.z`）：
   ```powershell
   tailscale ip -4
   ```
3. 强烈建议在 `.env` 中设置强随机 `EH_TRANSLATE_TOKEN`，避免内网/异地误访问。
4. 手机端访问地址填写 `http://100.x.y.z:5050`。

## EhViewer 客户端连接设置

- **服务地址**：局域网 `http://<PC-LAN-IP>:5050` 或 Tailscale `http://<Tailscale-IP>:5050`
- **认证 Token**：与 `.env` 中 `EH_TRANSLATE_TOKEN` 保持一致（未设置可留空）
- **接口路径**：
  - 健康检查：`GET /v1/health`
  - 单页翻译：`POST /v1/translate/page`（`multipart/form-data`，支持 `image`、`priority`、`source_lang`、`target_lang`、`output_format`、`max_side`、`bypass_cache`）
- **响应处理**：
  - `200 OK`：直接渲染返回的译图（检查 `X-Cache`、`X-Elapsed-Ms`、`X-Text-Regions`）
  - `204 No Content`：无文字页，保留原图并缓存跳过
  - `503 Service Unavailable`：队列拥挤或后端不可用，可按需重试
