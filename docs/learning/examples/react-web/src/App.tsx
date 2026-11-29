import { useEffect, useRef, useState } from 'react'
import type { FormEvent } from 'react'
import { createTask, deleteTask, errorMessage, listTasks, updateTask } from './api'
import type { Task } from './api'

// 展示与真实 Go 服务联动的待办页面。
export default function App() {
  const [tasks, setTasks] = useState<Task[]>([])
  const [title, setTitle] = useState('')
  const [busy, setBusy] = useState(true)
  const [error, setError] = useState('')
  const lifetime = useRef<AbortController | null>(null)
  const pending = useRef(true)
  const remaining = tasks.filter((task) => !task.done).length

  useEffect(() => {
    const controller = new AbortController()
    lifetime.current = controller
    pending.current = true
    setBusy(true)
    setError('')
    listTasks(controller.signal)
      .then((items) => { if (!controller.signal.aborted) setTasks(items) })
      .catch((reason: unknown) => { if (!controller.signal.aborted) setError(errorMessage(reason)) })
      .finally(() => {
        if (!controller.signal.aborted) { pending.current = false; setBusy(false) }
      })
    return () => controller.abort()
  }, [])

  // 串行执行页面操作，防止双击和旧请求覆盖。
  async function run(operation: (signal: AbortSignal) => Promise<void>) {
    const signal = lifetime.current?.signal
    if (!signal || signal.aborted || pending.current) return
    pending.current = true
    setBusy(true)
    setError('')
    try {
      await operation(signal)
    } catch (reason) {
      if (!signal.aborted) setError(errorMessage(reason))
    } finally {
      if (!signal.aborted) { pending.current = false; setBusy(false) }
    }
  }

  // 刷新服务器当前列表。
  async function refresh() {
    await run(async (signal) => {
      const items = await listTasks(signal)
      if (!signal.aborted) setTasks(items)
    })
  }

  // 提交新任务，成功后才清空输入。
  async function add(event: FormEvent<HTMLFormElement>) {
    event.preventDefault()
    const value = title.trim()
    if (!value) { setError('请输入任务标题'); return }
    await run(async (signal) => {
      const item = await createTask(value, signal)
      if (!signal.aborted) { setTasks((old) => [...old, item]); setTitle('') }
    })
  }

  // 采用服务器回执更新任务状态。
  async function toggle(task: Task) {
    await run(async (signal) => {
      const saved = await updateTask(task.id, !task.done, signal)
      if (!signal.aborted) setTasks((old) => old.map((item) => item.id === saved.id ? saved : item))
    })
  }

  // 删除成功后从页面移除该任务。
  async function remove(id: number) {
    await run(async (signal) => {
      await deleteTask(id, signal)
      if (!signal.aborted) setTasks((old) => old.filter((item) => item.id !== id))
    })
  }

  return (
    <main>
      <h1>React 待办联调练习</h1>
      <p>页面状态 → HTTP 请求 → Go 服务 → JSON 回执 → 页面更新。</p>
      <form onSubmit={add}>
        <label className="title">标题
          <input type="text" value={title} onChange={(event) => setTitle(event.target.value)}
            disabled={busy} placeholder="例如：读通一个 Go 请求" />
        </label>
        <button className="primary" type="submit" disabled={busy || !title.trim()}>添加</button>
      </form>
      <div className="toolbar">
        <span>共 {tasks.length} 项，待完成 {remaining} 项</span>
        <button type="button" onClick={refresh} disabled={busy}>刷新</button>
      </div>
      {error && <p className="error" role="alert">{error}</p>}
      {busy && <p role="status">请求处理中…</p>}
      {!busy && !error && tasks.length === 0 && <p>暂无任务，添加第一项试试。</p>}
      <ul>
        {tasks.map((task) => (
          <li key={task.id}>
            <label>
              <input type="checkbox" checked={task.done} onChange={() => toggle(task)} disabled={busy} />
              <span className={task.done ? 'done' : ''}>{task.title}</span>
            </label>
            <small>#{task.id}</small>
            <button type="button" onClick={() => remove(task.id)} disabled={busy} aria-label={`删除 ${task.title}`}>删除</button>
          </li>
        ))}
      </ul>
      <p className="hint">开发页 127.0.0.1:15173；/api 由 Vite 转发到 127.0.0.1:19090。后端为内存存储，重启后数据清空。</p>
    </main>
  )
}
