export interface Task {
  id: number
  title: string
  done: boolean
  createdAt: string
}

export class APIError extends Error {
  // 创建保留 HTTP 状态与业务错误码的请求错误。
  constructor(public status: number, public code: string, message: string) {
    super(message)
    this.name = 'APIError'
  }
}

// 判断未知 JSON 是否为可读取字段的普通对象。
function isRecord(value: unknown): value is Record<string, unknown> {
  return typeof value === 'object' && value !== null && !Array.isArray(value)
}

// 发起同源请求并处理 HTTP 错误、空响应与无效 JSON。
export async function request(path: string, init: RequestInit = {}): Promise<unknown> {
  const headers = new Headers(init.headers)
  headers.set('Accept', 'application/json')
  if (init.body !== undefined && !(init.body instanceof FormData)) {
    headers.set('Content-Type', 'application/json')
  }
  const response = await fetch(path, { ...init, headers })
  if (response.status === 204) return undefined
  const text = await response.text()
  let payload: unknown
  try {
    payload = text ? JSON.parse(text) : undefined
  } catch {
    throw new APIError(response.status, 'INVALID_JSON', `HTTP ${response.status}：响应不是 JSON，请检查请求地址与代理`)
  }
  if (!response.ok) {
    const detail = isRecord(payload) && isRecord(payload.error) ? payload.error : undefined
    throw new APIError(
      response.status,
      typeof detail?.code === 'string' ? detail.code : 'HTTP_ERROR',
      typeof detail?.message === 'string' ? detail.message : `请求失败：HTTP ${response.status}`,
    )
  }
  return payload
}

// 从响应边界校验一个任务，避免把类型断言误当作数据验证。
function parseTask(value: unknown): Task {
  if (!isRecord(value) || !Number.isSafeInteger(value.id) || Number(value.id) <= 0
    || typeof value.title !== 'string' || typeof value.done !== 'boolean'
    || typeof value.createdAt !== 'string' || Number.isNaN(Date.parse(value.createdAt))) {
    throw new APIError(200, 'INVALID_TASK', '任务响应结构不符合约定')
  }
  return value as unknown as Task
}

// 读取统一成功响应的 data 字段。
function dataOf(payload: unknown): unknown {
  if (!isRecord(payload) || !('data' in payload)) {
    throw new APIError(200, 'INVALID_RESPONSE', '响应缺少 data 字段')
  }
  return payload.data
}

// 查询列表并在边界核对数组与总数字段。
export async function listTasks(signal?: AbortSignal): Promise<Task[]> {
  const payload = await request('/api/tasks', { signal })
  const data = dataOf(payload)
  if (!Array.isArray(data) || !isRecord(payload) || !isRecord(payload.meta)
    || !Number.isInteger(payload.meta.total) || Number(payload.meta.total) < 0) {
    throw new APIError(200, 'INVALID_LIST', '任务列表结构不符合约定')
  }
  return data.map(parseTask)
}

// 新建任务并返回服务端分配的编号与时间。
export async function createTask(title: string, signal?: AbortSignal): Promise<Task> {
  return parseTask(dataOf(await request('/api/tasks', {
    method: 'POST', body: JSON.stringify({ title }), signal,
  })))
}

// 修改完成状态并采用服务端返回的完整任务。
export async function updateTask(id: number, done: boolean, signal?: AbortSignal): Promise<Task> {
  return parseTask(dataOf(await request(`/api/tasks/${id}`, {
    method: 'PATCH', body: JSON.stringify({ done }), signal,
  })))
}

// 删除任务，204 响应不尝试解析 JSON。
export async function deleteTask(id: number, signal?: AbortSignal): Promise<void> {
  await request(`/api/tasks/${id}`, { method: 'DELETE', signal })
}

// 将未知异常转换为可向用户展示的文字。
export function errorMessage(error: unknown): string {
  return error instanceof Error ? error.message : '请求失败，请查看浏览器 Network 面板'
}
