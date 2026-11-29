// Package httpapi 负责 HTTP 路由、JSON 与状态码，不实现存储。
package httpapi

import (
	"encoding/json"
	"errors"
	"io"
	"log/slog"
	"mime"
	"net/http"
	"strconv"
	"time"

	"example.com/taskdemo/internal/task"
)

// API 接收已经组装好的应用服务。
type API struct{ service *task.Service }

// NewHandler 注册路由并包裹可选 CORS 与访问日志。
func NewHandler(service *task.Service, origin string) http.Handler {
	a := &API{service: service}
	mux := http.NewServeMux()
	mux.HandleFunc("GET /api/health", func(w http.ResponseWriter, r *http.Request) {
		writeJSON(w, http.StatusOK, map[string]any{"data": map[string]string{"status": "ok"}})
	})
	mux.HandleFunc("GET /api/tasks", a.list)
	mux.HandleFunc("POST /api/tasks", a.create)
	mux.HandleFunc("PATCH /api/tasks/{id}", a.update)
	mux.HandleFunc("DELETE /api/tasks/{id}", a.delete)
	mux.HandleFunc("/api/health", methodNotAllowed("GET, HEAD"))
	mux.HandleFunc("/api/tasks", methodNotAllowed("GET, HEAD, POST"))
	mux.HandleFunc("/api/tasks/{id}", methodNotAllowed("PATCH, DELETE"))
	mux.HandleFunc("/", func(w http.ResponseWriter, r *http.Request) {
		writeError(w, http.StatusNotFound, "not_found", "接口不存在")
	})
	return accessLog(cors(origin, mux))
}

// list 返回数组与总条数，教学版没有分页。
func (a *API) list(w http.ResponseWriter, r *http.Request) {
	items, err := a.service.List(r.Context())
	if err != nil {
		businessError(w, err)
		return
	}
	writeJSON(w, http.StatusOK, map[string]any{"data": items, "meta": map[string]int{"total": len(items)}})
}

// create 解析并校验创建请求，成功返回 201。
func (a *API) create(w http.ResponseWriter, r *http.Request) {
	var input *struct {
		Title string `json:"title"`
	}
	if !decodeJSON(w, r, &input) {
		return
	}
	if input == nil {
		writeError(w, 400, "invalid_body", "请求体须为 JSON 对象")
		return
	}
	item, err := a.service.Create(r.Context(), input.Title)
	if err != nil {
		businessError(w, err)
		return
	}
	writeJSON(w, http.StatusCreated, map[string]any{"data": item})
}

// update 使用指针字段支持 done 从 true 更新回 false。
func (a *API) update(w http.ResponseWriter, r *http.Request) {
	id, ok := parseID(w, r)
	if !ok {
		return
	}
	var input *task.Patch
	if !decodeJSON(w, r, &input) {
		return
	}
	if input == nil {
		writeError(w, 400, "invalid_body", "请求体须为 JSON 对象")
		return
	}
	item, err := a.service.Update(r.Context(), id, *input)
	if err != nil {
		businessError(w, err)
		return
	}
	writeJSON(w, http.StatusOK, map[string]any{"data": item})
}

// delete 成功时返回 204，前端不得再解析 JSON。
func (a *API) delete(w http.ResponseWriter, r *http.Request) {
	id, ok := parseID(w, r)
	if !ok {
		return
	}
	if err := a.service.Delete(r.Context(), id); err != nil {
		businessError(w, err)
		return
	}
	w.WriteHeader(http.StatusNoContent)
}

// parseID 只接受正整数编号。
func parseID(w http.ResponseWriter, r *http.Request) (int64, bool) {
	id, err := strconv.ParseInt(r.PathValue("id"), 10, 64)
	if err != nil || id < 1 {
		writeError(w, 400, "invalid_id", "id 须为正整数")
		return 0, false
	}
	return id, true
}

// decodeJSON 限制大小并拒绝未知字段以及第二个 JSON 值。
func decodeJSON(w http.ResponseWriter, r *http.Request, dst any) bool {
	contentType, _, err := mime.ParseMediaType(r.Header.Get("Content-Type"))
	if err != nil || contentType != "application/json" {
		writeError(w, 415, "unsupported_media_type", "Content-Type 须为 application/json")
		return false
	}
	r.Body = http.MaxBytesReader(w, r.Body, 1<<20)
	decoder := json.NewDecoder(r.Body)
	decoder.DisallowUnknownFields()
	if err := decoder.Decode(dst); err != nil {
		decodeError(w, err)
		return false
	}
	if err := decoder.Decode(new(any)); !errors.Is(err, io.EOF) {
		if err == nil {
			err = errors.New("只能提供一个 JSON 值")
		}
		decodeError(w, err)
		return false
	}
	return true
}

// decodeError 将超大请求与普通 JSON 错误映射为可辨认的 HTTP 状态。
func decodeError(w http.ResponseWriter, err error) {
	var tooLarge *http.MaxBytesError
	if errors.As(err, &tooLarge) {
		writeError(w, 413, "body_too_large", "请求体超过 1 MiB")
		return
	}
	writeError(w, 400, "invalid_json", "JSON 格式或字段类型不正确，且不允许未知字段")
}

// businessError 在 HTTP 边界转换业务错误，不向客户端暴露内部实现错误。
func businessError(w http.ResponseWriter, err error) {
	switch {
	case errors.Is(err, task.ErrNotFound):
		writeError(w, 404, "not_found", err.Error())
	case errors.Is(err, task.ErrTitle), errors.Is(err, task.ErrEmptyPatch):
		writeError(w, 400, "validation_error", err.Error())
	default:
		slog.Error("处理请求失败", "error", err)
		writeError(w, 500, "internal_error", "服务处理失败")
	}
}

// writeJSON 设置响应头后写入状态与 JSON 数据。
func writeJSON(w http.ResponseWriter, status int, body any) {
	w.Header().Set("Content-Type", "application/json; charset=utf-8")
	w.WriteHeader(status)
	if err := json.NewEncoder(w).Encode(body); err != nil {
		slog.Warn("写响应失败", "error", err)
	}
}

// writeError 统一教学 API 的错误响应格式。
func writeError(w http.ResponseWriter, status int, code, message string) {
	writeJSON(w, status, map[string]any{"error": map[string]string{"code": code, "message": message}})
}

// methodNotAllowed 为已知路径的不支持方法返回 JSON 和 Allow。
func methodNotAllowed(allow string) http.HandlerFunc {
	return func(w http.ResponseWriter, r *http.Request) {
		w.Header().Set("Allow", allow)
		writeError(w, 405, "method_not_allowed", "当前路径不支持此 HTTP 方法")
	}
}

// cors 只为显式配置的单个学习页面来源开放跨域，不使用通配符或凭据。
func cors(origin string, next http.Handler) http.Handler {
	return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if origin != "" {
			w.Header().Add("Vary", "Origin")
			if requestOrigin := r.Header.Get("Origin"); requestOrigin != "" {
				if requestOrigin != origin {
					writeError(w, 403, "origin_denied", "此页面来源未被允许")
					return
				}
				w.Header().Set("Access-Control-Allow-Origin", origin)
				if r.Method == http.MethodOptions {
					w.Header().Set("Access-Control-Allow-Methods", "GET, POST, PATCH, DELETE, OPTIONS")
					w.Header().Set("Access-Control-Allow-Headers", "Content-Type")
					w.WriteHeader(http.StatusNoContent)
					return
				}
			}
		}
		next.ServeHTTP(w, r)
	})
}

// accessLog 记录方法、路径和服务端耗时，不记录请求体与凭据。
func accessLog(next http.Handler) http.Handler {
	return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		start := time.Now()
		next.ServeHTTP(w, r)
		slog.Info("HTTP 请求", "method", r.Method, "path", r.URL.Path, "duration", time.Since(start))
	})
}
