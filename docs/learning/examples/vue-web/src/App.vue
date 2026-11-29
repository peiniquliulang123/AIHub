<script setup lang="ts">
import { computed, onMounted, onUnmounted, ref } from 'vue'
import { createTask, deleteTask, errorMessage, listTasks, updateTask } from './api'
import type { Task } from './api'

const tasks = ref<Task[]>([])
const title = ref('')
const busy = ref(true)
const error = ref('')
const remaining = computed(() => tasks.value.filter((task) => !task.done).length)
const lifetime = new AbortController()
let pending = true

onMounted(async () => {
  try {
    const items = await listTasks(lifetime.signal)
    if (!lifetime.signal.aborted) tasks.value = items
  } catch (reason) {
    if (!lifetime.signal.aborted) error.value = errorMessage(reason)
  } finally {
    if (!lifetime.signal.aborted) { pending = false; busy.value = false }
  }
})
onUnmounted(() => lifetime.abort())

// 串行执行页面操作，防止双击和旧请求覆盖。
async function run(operation: (signal: AbortSignal) => Promise<void>) {
  const signal = lifetime.signal
  if (signal.aborted || pending) return
  pending = true
  busy.value = true
  error.value = ''
  try {
    await operation(signal)
  } catch (reason) {
    if (!signal.aborted) error.value = errorMessage(reason)
  } finally {
    if (!signal.aborted) { pending = false; busy.value = false }
  }
}

// 刷新服务器当前列表。
async function refresh() {
  await run(async (signal) => {
    const items = await listTasks(signal)
    if (!signal.aborted) tasks.value = items
  })
}

// 提交新任务，成功后才清空输入。
async function add() {
  const value = title.value.trim()
  if (!value) { error.value = '请输入任务标题'; return }
  await run(async (signal) => {
    const item = await createTask(value, signal)
    if (!signal.aborted) { tasks.value = [...tasks.value, item]; title.value = '' }
  })
}

// 采用服务器回执更新任务状态。
async function toggle(task: Task) {
  await run(async (signal) => {
    const saved = await updateTask(task.id, !task.done, signal)
    if (!signal.aborted) tasks.value = tasks.value.map((item) => item.id === saved.id ? saved : item)
  })
}

// 删除成功后从页面移除该任务。
async function remove(id: number) {
  await run(async (signal) => {
    await deleteTask(id, signal)
    if (!signal.aborted) tasks.value = tasks.value.filter((item) => item.id !== id)
  })
}
</script>

<template>
  <main>
    <h1>Vue 待办联调练习</h1>
    <p>页面状态 → HTTP 请求 → Go 服务 → JSON 回执 → 页面更新。</p>
    <form @submit.prevent="add">
      <label class="title">标题
        <input v-model="title" type="text" :disabled="busy" placeholder="例如：读通一个 Go 请求" />
      </label>
      <button class="primary" type="submit" :disabled="busy || !title.trim()">添加</button>
    </form>
    <div class="toolbar">
      <span>共 {{ tasks.length }} 项，待完成 {{ remaining }} 项</span>
      <button type="button" @click="refresh" :disabled="busy">刷新</button>
    </div>
    <p v-if="error" class="error" role="alert">{{ error }}</p>
    <p v-if="busy" role="status">请求处理中…</p>
    <p v-if="!busy && !error && tasks.length === 0">暂无任务，添加第一项试试。</p>
    <ul>
      <li v-for="task in tasks" :key="task.id">
        <label>
          <input type="checkbox" :checked="task.done" @change="toggle(task)" :disabled="busy" />
          <span :class="{ done: task.done }">{{ task.title }}</span>
        </label>
        <small>#{{ task.id }}</small>
        <button type="button" @click="remove(task.id)" :disabled="busy" :aria-label="`删除 ${task.title}`">删除</button>
      </li>
    </ul>
    <p class="hint">开发页 127.0.0.1:15173；/api 由 Vite 转发到 127.0.0.1:19090。后端为内存存储，重启后数据清空。</p>
  </main>
</template>
