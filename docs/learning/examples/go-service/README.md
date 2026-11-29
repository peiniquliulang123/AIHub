# Go 待办服务示例

完整说明见 [Go 服务从零到运行](../../02-Go服务从零到运行.md)。只使用 Go 标准库，要求 Go 1.22 或兼容版本；本次在 Go 1.27.3、macOS ARM64 上验证。

## 运行

```bash
go run ./cmd/server
```

默认监听 `127.0.0.1:19090`。使用 Ctrl+C 停止；数据保存在内存，重启清空。

```bash
curl -i http://127.0.0.1:19090/api/health
curl -i -X POST http://127.0.0.1:19090/api/tasks \
  -H 'Content-Type: application/json' --data '{"title":"第一条待办"}'
```

列表 `GET /api/tasks`；修改 `PATCH /api/tasks/{id}`，正文如 `{"done":true}`；删除 `DELETE /api/tasks/{id}`，成功 204 无正文。

## 检查与构建

```bash
go vet ./...
go test -race ./...
go build -o bin/task-server ./cmd/server
./bin/task-server
```

## 跨域直连练习

默认使用前端 Vite 代理，不需要 CORS。仅在练习从 `http://127.0.0.1:15173` 直接请求后端绝对 URL 时，停止原进程后用以下命令启动：

```bash
CORS_ORIGIN=http://127.0.0.1:15173 go run ./cmd/server
```

也可以设置 `ADDR` 改监听地址，前端代理目标须同步调整。示例没有登录和持久化，默认仅供本机练习。
