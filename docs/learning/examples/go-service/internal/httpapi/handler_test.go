package httpapi_test

import (
	"encoding/json"
	"fmt"
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"

	"example.com/taskdemo/internal/httpapi"
	"example.com/taskdemo/internal/memory"
	"example.com/taskdemo/internal/task"
)

// newAPI 为每个用例创建独立的内存状态。
func newAPI(origin string) http.Handler {
	return httpapi.NewHandler(task.NewService(memory.NewRepository()), origin)
}

// request 通过真实 HTTP handler 边界发送 JSON。
func request(handler http.Handler, method, path, body string) *httptest.ResponseRecorder {
	r := httptest.NewRequest(method, path, strings.NewReader(body))
	if body != "" {
		r.Header.Set("Content-Type", "application/json")
	}
	w := httptest.NewRecorder()
	handler.ServeHTTP(w, r)
	return w
}

// TestTaskJourney 验证浏览器所需的完整创建、显示、反向勾选与删除流程。
func TestTaskJourney(t *testing.T) {
	handler := newAPI("")
	empty := request(handler, "GET", "/api/tasks", "")
	if empty.Code != 200 || !strings.Contains(empty.Body.String(), `"data":[]`) {
		t.Fatalf("空列表错误: %d %s", empty.Code, empty.Body)
	}
	created := request(handler, "POST", "/api/tasks", `{"title":"  学会 Go  "}`)
	if created.Code != 201 {
		t.Fatalf("创建失败: %d %s", created.Code, created.Body)
	}
	var envelope struct {
		Data task.Task `json:"data"`
	}
	if err := json.Unmarshal(created.Body.Bytes(), &envelope); err != nil {
		t.Fatal(err)
	}
	if envelope.Data.Title != "学会 Go" || envelope.Data.CreatedAt.IsZero() {
		t.Fatal("标题或时间错误")
	}
	path := fmt.Sprintf("/api/tasks/%d", envelope.Data.ID)
	for _, done := range []bool{true, false} {
		updated := request(handler, "PATCH", path, fmt.Sprintf(`{"done":%t}`, done))
		if updated.Code != 200 {
			t.Fatalf("更新失败: %d %s", updated.Code, updated.Body)
		}
		if err := json.Unmarshal(updated.Body.Bytes(), &envelope); err != nil {
			t.Fatal(err)
		}
		if envelope.Data.Done != done {
			t.Fatalf("布尔值更新错误: want %t", done)
		}
	}
	deleted := request(handler, "DELETE", path, "")
	if deleted.Code != 204 || deleted.Body.Len() != 0 {
		t.Fatal("删除须返回无正文的204")
	}
	missing := request(handler, "PATCH", path, `{"done":true}`)
	if missing.Code != 404 {
		t.Fatalf("已删任务须404: %d", missing.Code)
	}
}

// TestInvalidRequests 验证前端易犯的请求错误有可识别的状态码和错误信封。
func TestInvalidRequests(t *testing.T) {
	handler := newAPI("")
	cases := []struct {
		method, path, body string
		status             int
	}{
		{"POST", "/api/tasks", `{"title":" "}`, 400},
		{"POST", "/api/tasks", `{"title":"x","unknown":1}`, 400},
		{"POST", "/api/tasks", `{"title":123}`, 400},
		{"POST", "/api/tasks", `null`, 400},
		{"POST", "/api/tasks", `{"title":"x"} {}`, 400},
		{"PATCH", "/api/tasks/1", `{}`, 400},
		{"PATCH", "/api/tasks/not-a-number", `{"done":true}`, 400},
		{"DELETE", "/api/tasks/999", ``, 404},
		{"PUT", "/api/tasks", `{}`, 405},
		{"GET", "/api/unknown", ``, 404},
		{"POST", "/api/tasks", `{"title":"` + strings.Repeat("a", 1<<20) + `"}`, 413},
	}
	for _, c := range cases {
		w := request(handler, c.method, c.path, c.body)
		if w.Code != c.status || !strings.Contains(w.Body.String(), `"error":`) {
			t.Errorf("%s %s: want %d, got %d %s", c.method, c.path, c.status, w.Code, w.Body)
		}
	}
	w := httptest.NewRecorder()
	handler.ServeHTTP(w, httptest.NewRequest("POST", "/api/tasks", strings.NewReader(`{"title":"x"}`)))
	if w.Code != 415 {
		t.Fatalf("缺少Content-Type须415: %d", w.Code)
	}
}

// TestCORS 验证直连模式预检放行指定来源，并拒绝其他来源。
func TestCORS(t *testing.T) {
	handler := newAPI("http://127.0.0.1:15173")
	for _, origin := range []string{"http://127.0.0.1:15173", "http://localhost:15173"} {
		r := httptest.NewRequest("OPTIONS", "/api/tasks", nil)
		r.Header.Set("Origin", origin)
		r.Header.Set("Access-Control-Request-Method", "POST")
		r.Header.Set("Access-Control-Request-Headers", "content-type")
		w := httptest.NewRecorder()
		handler.ServeHTTP(w, r)
		if origin == "http://127.0.0.1:15173" {
			if w.Code != 204 || w.Header().Get("Access-Control-Allow-Origin") != origin {
				t.Fatal("预检未放行")
			}
		} else if w.Code != 403 {
			t.Fatalf("其他来源须403: %d", w.Code)
		}
	}
}
