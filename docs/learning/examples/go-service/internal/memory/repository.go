// Package memory 提供进程内仓储；重启后数据清空。
package memory

import (
	"context"
	"sort"
	"sync"
	"time"

	"example.com/taskdemo/internal/task"
)

// Repository 以互斥锁保护 HTTP 并发请求共享的 map 和编号。
type Repository struct {
	mu     sync.RWMutex
	nextID int64
	tasks  map[int64]task.Task
}

var _ task.Repository = (*Repository)(nil)

// NewRepository 初始化 map，空 map 也能返回 JSON 空数组。
func NewRepository() *Repository { return &Repository{tasks: make(map[int64]task.Task)} }

// List 复制数据并按编号排序，避免把可变内部状态交给调用方。
func (r *Repository) List(ctx context.Context) ([]task.Task, error) {
	if err := ctx.Err(); err != nil {
		return nil, err
	}
	r.mu.RLock()
	defer r.mu.RUnlock()
	out := make([]task.Task, 0, len(r.tasks))
	for _, item := range r.tasks {
		out = append(out, item)
	}
	sort.Slice(out, func(i, j int) bool { return out[i].ID < out[j].ID })
	return out, nil
}

// Create 在同一临界区分配编号并保存待办。
func (r *Repository) Create(ctx context.Context, title string) (task.Task, error) {
	if err := ctx.Err(); err != nil {
		return task.Task{}, err
	}
	r.mu.Lock()
	defer r.mu.Unlock()
	r.nextID++
	item := task.Task{ID: r.nextID, Title: title, CreatedAt: time.Now().UTC()}
	r.tasks[item.ID] = item
	return item, nil
}

// Update 在锁内完成读取与修改，避免并发局部更新互相覆盖。
func (r *Repository) Update(ctx context.Context, id int64, patch task.Patch) (task.Task, error) {
	if err := ctx.Err(); err != nil {
		return task.Task{}, err
	}
	r.mu.Lock()
	defer r.mu.Unlock()
	item, ok := r.tasks[id]
	if !ok {
		return task.Task{}, task.ErrNotFound
	}
	if patch.Title != nil {
		item.Title = *patch.Title
	}
	if patch.Done != nil {
		item.Done = *patch.Done
	}
	r.tasks[id] = item
	return item, nil
}

// Delete 删除存在的编号，缺失时返回业务错误。
func (r *Repository) Delete(ctx context.Context, id int64) error {
	if err := ctx.Err(); err != nil {
		return err
	}
	r.mu.Lock()
	defer r.mu.Unlock()
	if _, ok := r.tasks[id]; !ok {
		return task.ErrNotFound
	}
	delete(r.tasks, id)
	return nil
}
