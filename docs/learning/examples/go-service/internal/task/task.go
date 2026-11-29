// Package task 定义待办事项及业务错误，不依赖 HTTP 或存储实现。
package task

import (
	"errors"
	"time"
)

var (
	ErrNotFound   = errors.New("任务不存在")
	ErrTitle      = errors.New("标题去除首尾空白后须为 1 至 120 个 Unicode 字符")
	ErrEmptyPatch = errors.New("至少提供 title 或 done 一个字段，且不能是 null")
)

// Task 是服务对外返回的待办事项。
type Task struct {
	ID        int64     `json:"id"`
	Title     string    `json:"title"`
	Done      bool      `json:"done"`
	CreatedAt time.Time `json:"createdAt"`
}

// Patch 使用指针区分字段未提供与显式 false。
type Patch struct {
	Title *string `json:"title"`
	Done  *bool   `json:"done"`
}
