# 企业知识问答平台前端工作台（Vue 3 + TypeScript + Vite）

本目录为对接 Java 核心后端（默认监听 `http://127.0.0.1:8080`）的 **Vue 3 前端工作台**，覆盖文档上传与异步解析跟踪、分块质检与 PDF 原文坐标（Bbox）联动审核、混合检索调试、基础/深度流式溯源问答及离线评测看板。

## 目录结构

| 目录 / 文件 | 说明 |
|---|---|
| `index.html`、`vite.config.mts`、`tsconfig.vue.json` | Vue 3 应用入口、Vite 构建与代理配置（默认端口 `127.0.0.1:3101`，构建输出至 `dist-vue/`） |
| `vue/pages/` | 首页概览、溯源问答、文档管理、分块审核台、离线评测看板页面 |
| `vue/components/` | PDF 画布坐标高亮、引用角标、检索阶段调试面板、质检状态徽标、业务词表弹窗等组件 |
| `shared/contracts.ts`、`lib/` | 与 Java 后端严格对齐的 JSON / SSE 类型契约、API 客户端与格式化工具 |
| `public/pdf.worker.min.mjs` | 本地托管的 PDF.js Worker 静态脚本 |
| `tests/` | 基于 Vitest + `@vue/test-utils` + `happy-dom` 的组件与 SSE 契约回归测试 |

## 本地开发与验证

在 `frontend/` 目录下执行：

```powershell
# 安装依赖
pnpm install

# 启动开发服务器（自动将 /api、/actuator、/mcp 代理至 http://127.0.0.1:8080）
pnpm dev --host 127.0.0.1 --port 3101

# 可选：指定自定义后端地址
$env:RAG_API_TARGET = 'http://127.0.0.1:8080'
pnpm dev --host 127.0.0.1 --port 3101

# Vue 3 + TypeScript 类型检查
pnpm typecheck

# 运行前端组件与 SSE 协议单测
pnpm test

# 构建生产静态包
pnpm build
```

## 反向代理与流式问答说明

- `vue/proxy-config.mjs` 默认将 `/api`、`/actuator`、`/mcp` 转发至 Java 后端（`http://127.0.0.1:8080`）。
- 针对 `text/event-stream` 流式响应自动关闭代理超时，并设置 `Cache-Control: no-cache, no-transform` 与 `X-Accel-Buffering: no`，保证基础问答与深度思考模式（`event: stage` 阶段推送）实时流式渲染不被缓冲截断。
