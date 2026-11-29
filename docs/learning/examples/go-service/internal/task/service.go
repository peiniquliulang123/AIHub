package task

import (
	"context"
	"strings"
	"unicode/utf8"
)

// Repository 描述业务需要的存储能力，由使用方定义接口。
type Repository interface {
	List(context.Context) ([]Task, error)
	Create(context.Context, string) (Task, error)
	Update(context.Context, int64, Patch) (Task, error)
	Delete(context.Context, int64) error
}

// Service 负责校验及组织待办用例。
type Service struct{ repo Repository }

// NewService 显式注入仓储，不做扫描或自动注册。
func NewService(repo Repository) *Service { return &Service{repo: repo} }

// List 返回当前所有待办。
func (s *Service) List(ctx context.Context) ([]Task, error) { return s.repo.List(ctx) }

// Create 校验标题后创建待办。
func (s *Service) Create(ctx context.Context, title string) (Task, error) {
	title, err := normalizeTitle(title)
	if err != nil {
		return Task{}, err
	}
	return s.repo.Create(ctx, title)
}

// Update 校验局部修改，false 也是有效更新值。
func (s *Service) Update(ctx context.Context, id int64, patch Patch) (Task, error) {
	if patch.Title == nil && patch.Done == nil {
		return Task{}, ErrEmptyPatch
	}
	if patch.Title != nil {
		title, err := normalizeTitle(*patch.Title)
		if err != nil {
			return Task{}, err
		}
		patch.Title = &title
	}
	return s.repo.Update(ctx, id, patch)
}

// Delete 删除指定待办。
func (s *Service) Delete(ctx context.Context, id int64) error { return s.repo.Delete(ctx, id) }

// normalizeTitle 按 Unicode 码点计数，避免把中文按 UTF-8 字节长度限制。
func normalizeTitle(title string) (string, error) {
	title = strings.TrimSpace(title)
	if n := utf8.RuneCountInString(title); n < 1 || n > 120 {
		return "", ErrTitle
	}
	return title, nil
}
