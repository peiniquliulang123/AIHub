// 服务入口只负责配置、依赖组装、监听与退出。
package main

import (
	"context"
	"errors"
	"fmt"
	"log/slog"
	"net"
	"net/http"
	"os"
	"os/signal"
	"syscall"
	"time"

	"example.com/taskdemo/internal/httpapi"
	"example.com/taskdemo/internal/memory"
	"example.com/taskdemo/internal/task"
)

// main 获取退出信号并报告启动或运行错误。
func main() {
	ctx, stop := signal.NotifyContext(context.Background(), os.Interrupt, syscall.SIGTERM)
	defer stop()
	if err := run(ctx); err != nil {
		slog.Error("服务退出", "error", err)
		os.Exit(1)
	}
}

// run 按依赖顺序显式组装完整服务。
func run(ctx context.Context) error {
	addr := envOr("ADDR", "127.0.0.1:19090")
	repo := memory.NewRepository()
	service := task.NewService(repo)
	handler := httpapi.NewHandler(service, os.Getenv("CORS_ORIGIN"))
	server := &http.Server{
		Addr: addr, Handler: handler,
		ReadHeaderTimeout: 5 * time.Second,
		ReadTimeout:       10 * time.Second, WriteTimeout: 10 * time.Second, IdleTimeout: 60 * time.Second,
	}
	listener, err := net.Listen("tcp", addr)
	if err != nil {
		return fmt.Errorf("监听 %s: %w", addr, err)
	}
	defer listener.Close()
	result := make(chan error, 1)
	go func() { result <- server.Serve(listener) }()
	slog.Info("待办服务已启动", "addr", listener.Addr().String(), "storage", "memory")
	select {
	case err := <-result:
		if errors.Is(err, http.ErrServerClosed) {
			return nil
		}
		return err
	case <-ctx.Done():
		shutdownCtx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
		defer cancel()
		if err := server.Shutdown(shutdownCtx); err != nil {
			_ = server.Close()
			return err
		}
		slog.Info("服务已正常停止")
		return nil
	}
}

// envOr 在环境变量为空时使用学习示例默认值。
func envOr(key, fallback string) string {
	if value := os.Getenv(key); value != "" {
		return value
	}
	return fallback
}
