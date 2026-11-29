# Go Java Python 与前后端联调学习手册

面向熟悉 Java 和 Spring Boot、希望上手 Go 与 Vue／React 的开发者。这里保存完整 Markdown 原稿、离线 HTML 阅读版，以及可独立运行的 Go／React／Vue 示例。

## 阅读入口

- [从这里开始](00-从这里开始.md)：阅读顺序、启动命令和练习安排。
- [Go Java Python 对比学习](01-Go-Java-Python对比学习.md)：语法、类型、接口、依赖、错误与并发。
- [Go 服务从零到运行](02-Go服务从零到运行.md)：包导入、分层、显式依赖注入、HTTP、仓储、运行与测试。
- [Vue 与 React 学习](03-Vue与React学习.md)：组件、状态、表单与完整页面代码。
- [前后端联调实战](04-前后端联调实战.md)：接口契约、Vite 代理、CORS、认证、浏览器排错和部署。

GitHub 在线阅读请选择 Markdown。下载或克隆后，双击本目录的 `开始阅读.html` 可离线阅读；GitHub 文件页不会直接运行 HTML。

## 运行示例

以下命令在 AIHub 仓库目录内执行，`git rev-parse` 会定位仓库根目录。Go 示例需要 Go 1.22 或兼容版本；前端需要 Node.js 22.12 或更高版本，详见各示例 package.json。

终端一启动独立后端：

```bash
cd "$(git rev-parse --show-toplevel)/docs/learning/examples/go-service"
go run ./cmd/server
```

终端二选择 React：

```bash
cd "$(git rev-parse --show-toplevel)/docs/learning/examples/react-web"
npm ci --before=2026-11-18
npm run dev
```

浏览器打开 <http://127.0.0.1:15173>。也可以先停止 React，再在 `examples/vue-web` 目录执行相同 npm 命令。

Go 监听 `127.0.0.1:19090`，两个前端均使用 `15173`，通过 Vite 将 `/api` 代理给 Go，一次运行一个前端。示例不依赖 AIHub 服务、模型账号或数据库；数据保存在内存，后端重启清空。

## 资料范围

原稿整理于 2026 年 11 月 26 日，仓库版同步于 2026 年 11 月 29 日。保留原稿中的验证时间与范围，不把历史验证表述为新的全量验收。

正文的“当前项目”指编写时用于对照的度数项目 `dushu2.0`，不是 AIHub；相关源码路径仅作外部项目阅读参考，`/path/to/dushu2.0` 需替换为自己的目录。本文不修改 AIHub 的运行配置和架构。桌面启动目录已在仓库副本中调整为仓库相对定位，桌面原稿保持不变。
