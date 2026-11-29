# React 待办联调示例

先启动同目录上一级的 `go-service`，再在当前目录执行：

```bash
npm ci --before=2026-11-18
npm run dev
```

打开 http://127.0.0.1:15173 。React 与 Vue 使用相同端口，一次运行一个，Ctrl+C 停止。

```bash
npm run typecheck
npm run build
```

`npm run build` 生成 dist；Vite 的代理规则不会写入 dist；preview 可继承这些代理做本地预览，独立生产部署仍须另配 `/api` 反向代理。详细解释见手册 `03-Vue与React学习.md` 与 `04-前后端联调实战.md`。版本已固定，并保留 package-lock.json；node_modules 可通过 npm ci 恢复。
