# Vue 与 React 页面开发和后端联调学习

适用读者：会写 Java 服务，对现代前端的工程结构、页面状态和网络请求还不熟悉。整理日期：2026 年 11 月 26 日。配套代码是桌面上的独立学习示例，不是当前业务仓库的改造方案。

学完后，你应当能够打开一个前端项目，找到启动入口、页面组件和 API 调用位置；实现一个有加载、空数据、失败反馈的表单列表；把页面连接到本机 Go 服务；通过 Network 面板判断问题发生在浏览器、代理还是后端。

建议先把 React 示例跑起来，因为当前度数项目使用 React；再运行 Vue 示例，用同一份 HTTP 接口观察两种状态写法。两个示例功能相同，都是新增、查询、勾选完成和删除待办事项。业务逻辑在 Go 后端，页面只负责展示和提交用户意图。

## 阅读路线

1. [先理解前端进程和后端进程](#先理解前端进程和后端进程)
2. [Java 开发者需要的 JavaScript 与 TypeScript](#java-开发者需要的-javascript-与-typescript)
3. [目录文件和包依赖](#目录文件和包依赖)
4. [把配套示例跑起来](#把配套示例跑起来)
5. [Vue 与 React 的核心对应关系](#vue-与-react-的核心对应关系)
6. [组件输入和事件输出](#组件输入和事件输出)
7. [Vue 的响应式与派生状态](#vue-的响应式与派生状态)
8. [React 的渲染与状态快照](#react-的渲染与状态快照)
9. [表单列表和页面反馈](#表单列表和页面反馈)
10. [请求层应该负责什么](#请求层应该负责什么)
11. [完整 React 页面](#完整-react-页面)
12. [完整 Vue 页面](#完整-vue-页面)
13. [样式路由和共享状态](#样式路由和共享状态)
14. [开发构建和部署](#开发构建和部署)
15. [回到当前项目读代码](#回到当前项目读代码)
16. [练习与自查](#练习与自查)

更细的跨域、Cookie、登录、环境变量、Docker 与 Nginx 排错见 [前后端联调实战](04-前后端联调实战.md)。Go 服务的启动与实现见 [Go 服务从零到运行](02-Go服务从零到运行.md)。

## 先理解前端进程和后端进程

你可能习惯了 Spring Boot 一启动就有整个应用的感觉。采用前后端分离后，开发时通常至少存在两个进程：一个后端 HTTP 服务，一个前端开发服务器。浏览器又是第三个运行位置。

| 位置 | 运行什么 | 本示例地址 | 对应的职责 |
| --- | --- | --- | --- |
| Go 进程 | 编译后的后端程序 | `http://127.0.0.1:19090` | 校验请求、修改数据、返回 JSON |
| Node.js 进程 | Vite 开发服务器 | `http://127.0.0.1:15173` | 提供前端源码转换、热更新和开发代理 |
| 浏览器 | 下载到浏览器的 JavaScript | 地址栏为 `15173` | 执行组件代码、接收操作、发起 HTTP、更新页面 |

Vite 的 Node.js 进程并不执行页面中的全部业务代码。它把 `.vue`、`.tsx`、`.ts` 等源码转换成浏览器可加载的 JavaScript 模块。页面组件中的 `fetch('/api/tasks')` 通常由浏览器发起，而不是由 Go 进程发起。

这一区别直接决定了 `localhost` 的含义：页面脚本里写的 `localhost` 指向正在运行浏览器的那台电脑；Docker 容器中的 `localhost` 指向容器自身；Nginx 的上游地址则由 Nginx 所在机器或容器解释。遇到请求不通时，要先确定“这句话由哪个进程执行”。

本示例采用一条固定路径：

```text
浏览器访问 127.0.0.1:15173
  → 浏览器请求 /api/tasks
  → 请求先到 15173 的 Vite
  → Vite 按 proxy 规则转发到 19090
  → Go 返回 JSON
  → 浏览器将 JSON 转成页面状态
```

因此，浏览器 Network 中看到的 Request URL 仍然是 `http://127.0.0.1:15173/api/tasks`。代理转发不会把地址栏或该请求的浏览器 URL 改成 `19090`。只要浏览器看到同源入口，这一跳就不需要后端开启浏览器跨域许可。关于 `server.proxy`、`port` 与 `strictPort` 的精确定义见 [Vite 服务器配置](https://vite.dev/config/server-options.html)。

## Java 开发者需要的 JavaScript 与 TypeScript

### 先分清语言和工具

JavaScript 是浏览器执行的语言。TypeScript 在 JavaScript 的基础上增加类型检查，构建后这些类型信息通常不会作为校验逻辑留在浏览器里。React 和 Vue 是帮助你构建页面的库或框架；Vite 是开发和构建工具；npm 是包管理和脚本入口。它们承担不同职责。

不要把 TypeScript 接口当成 Jackson 的反序列化验证，也不要把 `as Task` 当成后端 DTO 校验器。下面这段程序能通过静态检查，却无法让错误的远端响应变正确：

```ts
interface Task {
  id: number
  title: string
  done: boolean
}

const raw: unknown = { title: 123 }
const task = raw as Task // 只是告诉检查器“请相信我”。
console.log(task.id)     // 运行时仍然是 undefined。
```

网络返回值属于运行时输入。重要边界可以先以 `unknown` 接收，检查数组、字段和类型，再交给组件。静态类型负责你自己代码中的使用约束，运行时校验负责外部数据的实际形状，两者配合。参考 [TypeScript 入门](https://www.typescriptlang.org/docs/handbook/typescript-in-5-minutes.html)。

### const 和 let

```ts
const serviceName = 'task-service'
let retryCount = 0
retryCount += 1

const task = { title: '学习 Go', done: false }
task.done = true // const 限制变量重新绑定，并不自动冻结对象。
```

你可以把 `const` 的绑定约束与 Java 局部变量的 `final` 类比，但不要据此推断对象不可变。React 的状态更新另有约定，后面会讲。

### 对象数组和可选值

```ts
interface Task {
  id: number
  title: string
  done: boolean
  createdAt: string
}

const tasks: Task[] = []
const selected: Task | null = null
const firstTitle = tasks[0]?.title ?? '还没有任务'
```

`?.` 在左侧为 `null` 或 `undefined` 时停止继续取属性；`??` 仅在左侧为空值时取默认值。因此 `false ?? true` 的结果仍然是 `false`，`0 ?? 1` 仍然是 `0`。这对后端返回合法的 `false`、`0` 很重要。使用 `value || defaultValue` 会把一些合法的假值一起替换掉。

JSON 中有 `null`，没有 `undefined`。对象里的 `undefined` 字段经 `JSON.stringify` 时通常被省略。后端 PATCH 接口中“没传这个字段”和“传了 false”经常是两种不同的业务意图，前端应保留这种区别。

### 解构展开和数组转换

```ts
const task = { id: 1, title: '读请求链路', done: false, createdAt: '2026-11-26T10:00:00Z' }
const { id, title } = task
const changed = { ...task, done: true }
const more = [...tasks, task]
const unfinished = more.filter((item) => !item.done)
const titles = more.map((item) => item.title)
```

`{ ...task, done: true }` 创建一个新对象，复制原对象顶层字段，然后覆盖 `done`。这是浅复制，嵌套对象仍可能共享引用。`filter` 和 `map` 返回新数组，你可以把它们与 Java Stream 的筛选和映射联系起来理解，但 JavaScript 数组方法本身不等于惰性流。

### 模块导入

```ts
import { useState } from 'react'
import type { Task } from './api'
import App from './App'
import './style.css'
```

这四行分别是：从 npm 包导入具名成员、仅导入类型、本地文件的默认导出、导入由构建工具处理的样式副作用。`./` 表示相对当前文件；`react` 这样的裸模块名由前端工具结合依赖目录解析。`@/shared/api` 常见于设置过别名的项目，它不是 JavaScript 自带路径语法。

一个模块可能有多个具名导出，也可以有一个默认导出。默认导入本地名字可以调整，具名导入通常需要匹配导出名，或用 `as` 起别名。类型导入会从构建产物中消除。模块机制详见 [MDN JavaScript 模块](https://developer.mozilla.org/en-US/docs/Web/JavaScript/Guide/Modules)。

### Promise 与 async await

```ts
// 获取接口响应并明确检查 HTTP 状态。
async function loadTasks() {
  const response = await fetch('/api/tasks')
  if (!response.ok) throw new Error(`HTTP ${response.status}`)
  const body: unknown = await response.json()
  return body
}
```

`async` 函数总是返回 Promise；`await` 等待当前异步流程中的结果，不会把整个浏览器线程像同步网络调用那样阻塞住。这里至少有两步异步操作：取得响应，以及读取解析响应体。

`fetch` 收到 `404`、`500` 时通常仍然得到一个正常的 Response，你需要自己检查 `response.ok`。网络错误、取消等情况才可能直接拒绝 Promise。网络层到达服务端、HTTP 状态成功、JSON 结构正确、业务真的完成，是不同层次的判断。参考 [MDN Fetch 使用说明](https://developer.mozilla.org/en-US/docs/Web/API/Fetch_API/Using_Fetch)。

## 目录文件和包依赖

React 示例：

```text
examples/react-web/
  package.json          依赖版本和可执行脚本
  package-lock.json     锁定安装结果
  tsconfig.json         TypeScript 检查规则
  vite.config.ts        React 插件、开发端口、API 代理
  index.html            浏览器入口和挂载节点
  src/
    main.tsx            创建 React 根并挂载 App
    App.tsx             表单和列表页面
    api.ts              HTTP 与 JSON 边界
    style.css           页面样式
```

Vue 示例结构几乎相同，入口是 `src/main.ts`，主组件是 `src/App.vue`。`.vue` 是单文件组件，可以在同一个文件里分别写 `<script setup>`、`<template>` 与 `<style>`；本例把可复用的样式放在 `style.css`。

`package.json` 可以粗略对应 Java 工程的“项目坐标、依赖声明和构建命令入口”，但它不是 Maven 的一一替代。`node_modules` 存放安装好的依赖文件，通常不提交 Git。`package-lock.json` 应保留，便于另一台机器按相同锁定图安装。`npm ci` 要求 lock 与 package.json 一致，会重建依赖目录；新增或调整依赖使用 `npm install`。参考 [npm ci 官方说明](https://docs.npmjs.com/cli/v11/commands/npm-ci/)。

示例直接依赖已经固定，不使用 `latest`。依赖恢复命令设置了时间截止，避免练习时无意解析到刚发布的版本：

```bash
npm ci --before=2026-11-18
```

项目 `.npmrc` 也保存了相同截止日期。以后你主动升级时，需要连同这个限制一起检查，而不是只修改某一个包名。不要为了让安装通过，直接删除 lock 并用 `--force` 重装；先看 Node 版本、包名、网络源和错误日志。

开发工具安装 Node.js；真正打开构建完成的纯静态网页，浏览器不需要用户安装 Node。Node 在这里主要服务于开发和构建。

## 把配套示例跑起来

### 检查版本

```bash
node --version
npm --version
go version
```

配套前端配置的 Node 下限为 `22.12.0`；本次在 Node `24.22.1`、npm `11.19.1` 上执行检查。Vite 及其插件使用固定的已发布版本。你应当用 `node --version` 的真实输出判断当前终端，不要假定 IDE、系统终端和 Docker 里的 Node 相同。

### 终端一启动 Go 服务

```bash
cd "$(git rev-parse --show-toplevel)/docs/learning/examples/go-service"
go run ./cmd/server
```

看到监听 `127.0.0.1:19090` 的信息后，保持这个终端运行。若 Go 文档或当前环境要求显式 Go 可执行路径，采用 [Go 服务文档](02-Go服务从零到运行.md) 的版本检查方法。

### 终端二启动 React

```bash
cd "$(git rev-parse --show-toplevel)/docs/learning/examples/react-web"
npm ci --before=2026-11-18
npm run dev
```

浏览器打开 `http://127.0.0.1:15173`。标题栏会写着“React 待办联调练习”。新增一个任务、勾选、取消勾选、刷新、删除，观察页面和 Network 面板同时变化。

### 切换到 Vue

先在 React 开发服务器终端按 `Ctrl+C`，再执行：

```bash
cd "$(git rev-parse --show-toplevel)/docs/learning/examples/vue-web"
npm ci --before=2026-11-18
npm run dev
```

仍然打开 `http://127.0.0.1:15173`，必要时刷新页面。React 与 Vue 使用同一个端口，`strictPort` 会让第二个服务明确报端口占用，避免悄悄变成 `15174` 后使你的联调记录混乱。

两个前端连接同一个 Go 进程，所以在 React 创建的任务可以在 Vue 页面刷新后看到。Go 进程重启后内存数据会丢失；浏览器刷新只会重新查询后端，不会重启 Go。

### 这时你已经完成的完整链路

点击“添加”会提交表单。组件读取 `title`，调用 `createTask`；请求层把 `{title}` 序列化为 JSON；Vite 转发到 Go；Go 创建记录并返回任务编号、标题、完成状态和时间；请求层校验响应；组件把这个真实回执加入数组；框架更新 DOM。

判断练习完成时，请以服务端再次查询可见和浏览器真实状态为依据。单纯“按钮触发了函数”或“Console 打印了对象”还没有走完整个边界。

## Vue 与 React 的核心对应关系

| 需求 | Vue 3 Composition API | React 函数组件 |
| --- | --- | --- |
| 组件文件 | `.vue` 单文件组件 | `.tsx` 模块导出组件函数 |
| 局部状态 | `ref`、`reactive` | `useState`、复杂状态可用 `useReducer` |
| 输出数据 | 模板 `{{ title }}` | JSX `{title}` |
| 绑定属性 | `:disabled="busy"` | `disabled={busy}` |
| 绑定事件 | `@click="save"` | `onClick={save}` |
| 表单字段 | 常用 `v-model` | 常用 `value` 和 `onChange` |
| 条件内容 | `v-if`、`v-else` | `&&`、三元表达式、提前返回 |
| 循环 | `v-for` 配稳定 `:key` | 数组 `map` 配稳定 `key` |
| 派生值 | `computed` | 渲染时直接计算，昂贵时再考虑 `useMemo` |
| 外部系统同步 | 生命周期钩子、`watch` 等 | `useEffect` |
| 子组件输入 | `defineProps` | 函数参数 props |
| 子组件通知父组件 | `defineEmits` | props 传入回调函数 |

这张表用于定位语法，不代表这些 API 在生命周期和执行模型上完全等价。例如 Vue 的 `computed` 与 React 的 `useMemo` 都可能缓存计算，但依赖追踪方式、调用规则和用途不能简单视为同一个东西。

你可以把一个页面理解为“当前状态的展示方式 + 用户操作的处理函数 + 与外部系统的同步”。后端负责权威业务事实，前端状态中既有从服务端读取的任务，也有只属于当前界面的输入草稿、加载状态和错误信息。

## 组件输入和事件输出

### React 的组件接口

下面是独立组件的写法示例，不需要修改配套练习才能理解：

```tsx
import type { Task } from './api'

interface TaskRowProps {
  task: Task
  disabled: boolean
  onToggle: (task: Task) => void
}

// 显示单条任务并将用户操作交回父组件。
export function TaskRow({ task, disabled, onToggle }: TaskRowProps) {
  return (
    <label>
      <input type="checkbox" checked={task.done}
        disabled={disabled} onChange={() => onToggle(task)} />
      {task.title}
    </label>
  )
}
```

父组件写 `<TaskRow task={task} disabled={busy} onToggle={toggle} />`。`task` 是输入，`onToggle` 是由父组件提供的行为。子组件不直接改写父组件传来的对象，也不同时维护一份同名完成状态。这样哪个组件拥有状态、哪个组件只是展示，就很明确。参考 [React props](https://react.dev/learn/passing-props-to-a-component)。

### Vue 的组件接口

```vue
<script setup lang="ts">
import type { Task } from './api'

const props = defineProps<{ task: Task; disabled: boolean }>()
const emit = defineEmits<{ toggle: [task: Task] }>()
</script>

<template>
  <label>
    <input type="checkbox" :checked="props.task.done"
      :disabled="props.disabled" @change="emit('toggle', props.task)" />
    {{ props.task.title }}
  </label>
</template>
```

父组件写 `<TaskRow :task="task" :disabled="busy" @toggle="toggle" />`。`defineProps` 和 `defineEmits` 是 `<script setup>` 编译宏，不需要从 Vue 导入。对于嵌套对象，JavaScript 可能允许你间接修改里面的字段，但组件设计仍应保持由父组件拥有并更新这些事实，避免子组件偷偷改变父级数据。参考 [Vue props](https://vuejs.org/guide/components/props.html) 与 [Vue 组件事件](https://vuejs.org/guide/components/events.html)。

什么时候拆组件？当某块拥有清晰的输入和交互、被复用、或者主文件已经难以阅读时。练习只有一个表单列表，先放在一个 App 中更容易完整跟踪请求。业务项目可以再按 feature 拆出 TaskForm、TaskList 和 TaskRow，API 层仍保持独立。

## Vue 的响应式与派生状态

### ref 和 reactive

```ts
import { computed, reactive, ref } from 'vue'

const title = ref('')
const tasks = ref<Task[]>([])
const form = reactive({ title: '', priority: 1 })

title.value = '读 Go 服务'
form.priority = 2
const remaining = computed(() => tasks.value.filter((item) => !item.done).length)
```

脚本中读取 `ref` 用 `.value`，模板里常见的顶层 ref 会自动解包，所以可以写 `{{ title }}`。`reactive` 返回响应式代理对象，常用来组织多个相关字段。`ref` 也能装对象或数组，适合需要整体替换的列表。参考 [Vue 响应式基础](https://vuejs.org/guide/essentials/reactivity-fundamentals.html)。

`const { title } = reactiveForm` 这样的普通解构，可能把某个字段当时的原始值拿出来，失去通过原代理继续追踪的连接。学习时先保留 `form.title` 访问；确有解构需求再了解 `toRefs`。不要把 Vue 的代理对象看成普通 Java Bean 后，就推断任何取值写法都保持响应式。

### computed 用于由已有状态推导展示值

本例“待完成数量”完全由 `tasks` 推出。它无需单独作为另一个可写状态保存：

```ts
const remaining = computed(() => tasks.value.filter((item) => !item.done).length)
```

这样删除任务、勾选任务、刷新列表时，不需要分别记得调整计数。计算函数保持纯计算，避免在里面发请求或改写其他状态。参考 [Vue computed](https://vuejs.org/guide/essentials/computed.html)。

### watch 用于响应变化而产生副作用

如果以后做服务端搜索，搜索词变化需要取消旧查询，再发送新查询，可以使用 watcher；本例没有搜索，所以不引入它。以下是教学片段，`queryAPI` 表示你自己的搜索接口函数：

```ts
import { ref, watch } from 'vue'

const query = ref('')
watch(query, async (value, _oldValue, onCleanup) => {
  const controller = new AbortController()
  onCleanup(() => controller.abort())
  try {
    const rows = await queryAPI(value, controller.signal)
    if (!controller.signal.aborted) tasks.value = rows
  } catch (error) {
    if (!controller.signal.aborted) console.error(error)
  }
})
```

关键不是“每次变化都发请求”，而是旧输入的慢响应不能覆盖新输入的结果。真实搜索常需增加合适的防抖和服务端分页。Watcher 的监听源、清理方式和创建时机需要结合具体行为判断，参考 [Vue watchers](https://vuejs.org/guide/essentials/watchers.html)。

### 挂载和卸载

`onMounted` 里读取初始列表；`onUnmounted` 中释放此组件建立的资源，例如请求取消器、定时器和订阅。对组件实例生命周期负责，意味着页面离开后，之前的异步结果不能继续替新页面做决定。

## React 的渲染与状态快照

### 函数组件会再次执行

```tsx
const [title, setTitle] = useState('')
const [tasks, setTasks] = useState<Task[]>([])
```

组件函数被 React 调用时，会得到这一轮状态对应的值。`setTitle` 请求下一次更新，不会就地改写当前这次函数执行中拿到的 `title`。事件处理器和异步回调也会捕获它们创建那一轮能访问的变量。参考 [React 状态快照](https://react.dev/learn/state-as-a-snapshot)。

```ts
setTasks((old) => [...old, savedTask])
```

这里使用函数式更新，因为新列表依赖先前列表。React 会把相应的旧状态交给更新函数，避免你在异步回调中拼接一份早已过时的列表。

### 更新对象和数组时创建新的值

```ts
setTasks((old) => old.map((item) => item.id === saved.id ? saved : item))
setTasks((old) => old.filter((item) => item.id !== removedId))
```

不要先 `tasks.push(saved)` 再期待 React 自动识别，也不要只把同一个数组引用交回去。新数组可以复用没有变化的元素对象；对被修改的元素，再使用新的对象或服务端回执。这样既表达了变化，也避免共享对象被原地改写后污染其他读取。参考 [React 数组状态更新](https://react.dev/learn/updating-arrays-in-state)。

### useEffect 负责与外部系统同步

本例首次显示页面需要读取服务器列表，因此在 Effect 中建立一个请求生命周期，清理时 abort。Effect 回调本身不标记成 `async`，因为它需要返回清理函数；异步函数放在其中调用。

依赖数组中要列出 Effect 使用的响应式值；不能为了“只执行一次”而随意漏掉搜索词、用户编号或函数依赖。没有外部同步需求的派生值，例如待完成计数，可以在渲染中计算，无需 Effect 再保存一份。参考 [React useEffect](https://react.dev/reference/react/useEffect)。

配套 React 入口保留了 `StrictMode`。开发模式下它可能执行一次额外的 Effect 建立和清理，用来暴露资源清理问题。因此 Network 中可能看到一个被取消的初始请求，随后是有效查询；这不等于生产中必然重复提交。创建任务由用户 submit 触发，不能放进只想“初始化一下”的 Effect。

### useRef 的用途

本例用 `useRef` 保存取消器和同步防重标记。修改 ref 不会触发渲染；页面需要显示的内容仍用 `useState`。`pending.current` 可以在同一次事件调用里立刻设置，挡住两次几乎连续的提交；`busy` 则负责让界面表现为按钮禁用和请求处理中。

不要把全部状态塞进 ref 来绕过更新，也不要把 ref 当成跨页面共享的单例存储。本例是每个 App 实例自己的操作控制。

## 表单列表和页面反馈

### 把每类状态想清楚

| 状态 | 本例字段 | 为什么需要 |
| --- | --- | --- |
| 服务端事实的当前副本 | `tasks` | 列表展示，以真实返回值为来源 |
| 尚未提交的草稿 | `title` | 用户输入保留到提交成功 |
| 请求进行中 | `busy` | 显示进度并禁用冲突操作 |
| 可读失败原因 | `error` | 用户知道为什么没有成功 |
| 由任务推导的值 | `remaining` | 从列表计算，不重复存储 |

“没有任务”与“任务还没加载完”应显示不同内容。“请求失败”也不能退化成空列表，否则用户会误以为数据真的不存在。已有列表刷新失败时可以保留旧数据，同时展示失败原因，不把失败冒充最新成功结果。

本例对写操作采用收到成功回执后更新页面的方式。点击勾选时，不会先假定服务器已经写入。以后要做乐观更新，需要额外设计失败回滚与并发覆盖；先把真实回执链路跑通更容易理解。

### 表单提交事件

React 中 `<form onSubmit={add}>`，处理器第一行 `event.preventDefault()`；Vue 中 `<form @submit.prevent="add">`。二者都是阻止浏览器按传统 HTML 表单方式整页导航，让组件自己发 JSON 请求。

按钮明确写 `type="button"` 或 `type="submit"`。表单中的普通按钮若不写类型，容易意外触发表单提交。“刷新”和“删除”使用 button，“添加”使用 submit，这样按回车也能正常添加。

Vue 的 `v-model` 把输入事件和状态更新连接起来；React 通常显式写 `value={title}` 与 `onChange={...}`。二者都不意味着直接把每次键入发给服务器，真正提交发生在用户点击添加或按回车时。

### 列表 key 和稳定身份

用后端返回的 `task.id` 作为 key。不要在渲染时每次生成随机值，也不要在可以插入、删除、排序的列表里随意用数组下标。key 帮助框架在前后两次渲染之间对应同一项；它不是显示给用户的序号。参考 [React 列表与 key](https://react.dev/learn/rendering-lists)。

### 输入校验和边界

前端先做非空检查，让用户立即得到反馈；后端仍是最终校验者。配套 Go 服务对 trim 后标题要求 1 到 120 个 Unicode 码点。浏览器字符串 `.length` 和 HTML `maxlength` 按 UTF-16 相关规则计数，未必与 Go 的 rune 计数相同，尤其是 emoji。因此页面没有用一个看似相同的 `maxlength=120` 冒充后端契约；后端拒绝时会显示真实错误。

后端可能拒绝空串、未知字段、错误 JSON 或不存在的编号。这些属于需要显示的明确失败，而不是在 Console 打印一下就结束。不要把 `false` 当成没填，取消勾选需要真实发送 `{ "done": false }`。

### 取消请求和防重不是回滚事务

组件卸载时取消 fetch，可以让页面停止等待和处理结果，但已经到达后端的 POST 或 DELETE 可能已经执行。网络断开后也可能出现“服务端成功、前端没拿到回执”。所以取消不等于服务端回滚，重试写入也不天然保证只执行一次。此时先刷新核对；更复杂业务再按后端契约实现幂等键或结果查询。

## 请求层应该负责什么

本例 `src/api.ts` 不包含 Vue 或 React 状态 API，因此两种前端可以使用同样的请求逻辑。它做四件事：组装 HTTP 请求、处理状态和响应体、把服务端错误变成一致异常、把未知数据验证成页面需要的类型。

组件只需要知道 `createTask(title)` 返回一个任务，不需要每个按钮都重复写 URL、Content-Type、JSON 解析和错误码处理。与此同时，业务是否显示弹窗、是否保留旧列表等界面决定留在组件中。

成功契约为：

| 操作 | 请求 | 响应 |
| --- | --- | --- |
| 列表 | `GET /api/tasks` | `200 {data: Task[], meta: {total: number}}` |
| 新建 | `POST /api/tasks`，JSON `{title}` | `201 {data: Task}` |
| 修改 | `PATCH /api/tasks/{id}`，JSON `{done}` | `200 {data: Task}` |
| 删除 | `DELETE /api/tasks/{id}` | `204`，没有 JSON 正文 |

`Task` 为 `{id:number, title:string, done:boolean, createdAt:string}`。时间由后端使用带时区的 RFC3339 字符串返回。实际业务如使用超出 JavaScript 安全整数范围的数据库编号，应约定字符串，不要照搬此练习的 number 类型。

失败契约为 `{error:{code,message}}`，同时使用实际 HTTP 错误状态。下面附的是可运行项目里的同一份请求代码。

```ts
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
```

## 完整 React 页面

入口先找到 `index.html` 中的 `#root`，再由 `src/main.tsx` 将 `App` 挂载到这个节点。入口是浏览器端 UI 的起点。

```tsx
import { StrictMode } from 'react'
import { createRoot } from 'react-dom/client'
import App from './App'
import './style.css'

const root = document.getElementById('root')
if (!root) throw new Error('找不到挂载节点 #root')
createRoot(root).render(<StrictMode><App /></StrictMode>)
```

```tsx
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
```

### React 页面逐块解释

第一次阅读按 `useState` → `useEffect` → `run` → `add/toggle/remove` → JSX 的顺序；第二次从用户点击“添加”，逆向追踪到请求层。

`tasks` 保存后端事实副本，`title` 保存草稿，`busy/error` 保存界面反馈。待完成数量在每轮渲染直接计算，当前列表很小，无需为了习惯性优化而增加 memo。

Effect 里建立取消器，查询完毕后先判断 signal。这个判断同时保护成功、失败和 finally 三条路径，避免旧请求的 finally 把新一轮的 busy 状态提前关掉。清理函数只负责此轮建立的控制器。

`run` 统一串行控制。任务写操作期间禁用刷新和其他写操作，使这个入门示例不必再处理两条相反操作的回执乱序。`pending` 负责同步挡住重复触发，`busy` 负责视觉反馈；两者用途不同。

`add` 在 await 前保存本次提交的标题。成功后采用服务器返回的 id 和时间，再清空草稿。失败时保留输入，用户可以修改，不需要重新输入整段内容。`toggle` 根据服务端返回的 saved 替换对应项，`remove` 收到 204 后才过滤列表。

checkbox 的 checked 来自 task.done，onChange 只表达修改意图。React 更新后的 checked 由下一轮状态决定。所有按钮都有明确 type，所有列表项都有服务端稳定 id。

## 完整 Vue 页面

Vue 的入口先创建应用实例，再挂载到同一个 HTML 节点。

```ts
import { createApp } from 'vue'
import App from './App.vue'
import './style.css'

createApp(App).mount('#root')
```

```vue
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
```

### Vue 页面逐块解释

同一页面功能使用 `<script setup>` 与模板实现。上述文件可以直接在配套 Vue 项目运行，无需另写隐含的 helper。

脚本里的 tasks、title、busy 和 error 都通过 ref 创建，读写用 .value；模板里的顶层引用自动解包。remaining 由 computed 计算，从任务状态推导数量。这里没有再定义一份需要手工同步的 count。

onMounted 查询初始数据，onUnmounted 取消组件生命周期内的请求。普通局部变量 pending 负责立即挡住重复执行；因为它不需要显示在模板中，所以不必做成响应式状态。

Vue 的模板使用 `@submit.prevent` 阻止传统表单提交，`:disabled` 绑定布尔状态，`v-if` 决定条件显示，`v-for` 遍历并按 task.id 标识。没有把 done 直接双向绑定到服务器事实副本，而是以 checked 展示当前事实、change 发起更新，成功后再采用回执。

本例数组更新也采用替换写法，方便你和 React 代码比较；Vue 响应式数组允许被追踪的变更，不代表必须和 React 完全相同地写。选择一致写法是为了让这个练习中的数据流更直观。

## 样式路由和共享状态

### HTML 与 CSS 是页面基础

React 和 Vue 不会替代 HTML 语义。表单仍然应该使用 form，文字输入有 label，执行操作使用 button，列表使用 ul/li。语义结构能让键盘操作、自动化测试和辅助技术更稳定，也让你更容易从开发者工具定位元素。

本例样式中最常见的是：

```css
main {
  max-width: 820px;
  margin: 48px auto;
  padding: 32px;
}

form {
  display: flex;
  gap: 12px;
  align-items: flex-end;
}

li label {
  flex: 1;
}
```

`max-width` 限制内容宽度，`margin` 调整外部间距，`padding` 调整内部留白。`flex` 让同一行中的表单控件按规则分配空间，`gap` 表示元素之间的间隔。先会使用盒模型、Flex、Grid、定位和基本响应式，再去读复杂动画会轻松很多。

React 使用 `className` 指定 CSS 类，Vue 模板使用 `class`。Vue 可以写 `<style scoped>` 来对组件样式进行作用域处理；React 生态常见 CSS Modules 等做法。配套示例使用一个普通全局 CSS 文件，避免同时引入多种样式方案。类名对得上、层叠关系清楚，比一开始装大量样式工具更有学习价值。

### 什么情况下需要路由

当页面有列表、详情、设置等独立地址，并且需要支持刷新、浏览器前进后退、直接分享 URL 时，引入路由。组件层面的 `selectedTask` 可以控制临时详情面板，但不一定形成稳定的可分享地址。

Vue 常用其官方 Vue Router；React 需要结合项目现有架构选择路由方案。已有项目应先沿用当前方案，避免同一应用存在两套导航状态。只有一个待办页面的配套示例没有引入路由，不影响完整练习 HTTP 联调。

路由中的 `id` 和 query 参数都来自 URL，不能认为经过了 TypeScript 约束。拿到 `/tasks/abc` 时，前端解析、后端验证和“找不到任务”的显示都需要清楚。服务端最终仍应校验当前用户是否有权访问该资源。

### 什么情况下需要共享状态

局部输入、展开收起、当前页加载标记，放在组件中。父子组件共享的数据，先考虑上提到最近的公共父组件。跨多个页面共享的用户会话、权限或复杂工作区，再考虑集中管理。

Vue 常见 Pinia；React 的 Context 可以传递上下文，但它与具备完整状态管理和订阅策略的库不是同一个概念。服务器数据缓存还有独立问题：何时失效、重复请求如何合并、修改后刷新哪些查询。理解这些问题后再选择查询库，会比把全部状态放进一个全局 Store 更清晰。

不要为了共享“待完成数量”再建立一个全局计数。它已经可以由列表事实推导。也不要把后端权限只保存成一个可编辑的前端布尔值后，就依赖页面隐藏按钮保证安全。

### 请求逻辑如何复用

当多个组件都有同一套数据读取行为时，可以把“查询与状态管理”封装为 Vue composable 或 React custom Hook。普通 `api.ts` 只处理 HTTP；Hook/composable 还可能负责 loading、分页、刷新、取消等生命周期。先把这两个层次分开，再抽取复用。

例如 `useTasks` 可以成为一处查询行为的所有者，但它不应自动变成所有页面共享同一个全局任务数组，除非这正是业务要的语义。命名以 `use` 开头，也不会自动提供缓存、权限或者服务端一致性。

## 开发构建和部署

### 先做类型检查

React 项目执行：

```bash
npm run typecheck
```

脚本运行 `tsc --noEmit`。Vue 项目同名脚本运行 `vue-tsc --noEmit`，以便同时检查 `.vue` 模板和 TypeScript。类型检查发现传错 props、字段不存在等问题；它无法证明代理指向正确、Cookie 已携带或后端真的写入。

### 构建静态文件

```bash
npm run build
```

示例脚本先做类型检查，再调用 Vite 构建，输出 `dist/`。这里包含 HTML、CSS、JavaScript 等浏览器文件。纯前端构建完成后，不再依赖开发服务器帮你把 `/api` 转给 Go。生产环境必须由 Nginx、网关或其他宿主配置真实反向代理。

`npm run preview` 可以在 `127.0.0.1:15174` 预览构建产物。当前固定 Vite 版本的 `preview.proxy` 默认继承 `server.proxy`，因此该本地预览服务器仍可以代理 API；这个代理属于预览服务器的行为，并没有被写入 dist 文件。独立部署到 Nginx 后仍需配置正式同源入口。日常练习用 `npm run dev`，打包检查可以用 preview，二者都不替代生产部署。参考 [Vite preview 配置](https://vite.dev/config/preview-options.html#preview-proxy) 与 [Vite 静态部署](https://vite.dev/guide/static-deploy.html)。

### 理解环境变量在哪一层起作用

浏览器端读取的 `import.meta.env.VITE_API_BASE_URL` 会在构建时替换相应值。能进入前端构建产物的内容就应当视为用户可见，不能放数据库密码、供应商私钥或管理员令牌。

Go 服务的 `PORT` 由 Go 进程读取；Vite 配置中的 `process.env` 由 Node 进程读取；组件中的 `import.meta.env` 由 Vite 转换后给浏览器使用。三者不应混成一个“环境变量已经设置了”的判断。修改 `.env` 后，先判断需要重启开发服务器还是重新构建静态文件。参考 [Vite 环境变量与模式](https://vite.dev/guide/env-and-mode.html)。

### 常见症状的最短检查

| 症状 | 先检查 |
| --- | --- |
| 页面白屏 | Console 运行时异常、入口文件、挂载节点、静态资源状态 |
| 页面正常但列表一直失败 | Network 请求 URL、状态、Response，Vite 代理上游是否可达 |
| `Unexpected token <` | 接口是否实际上返回 index.html 或 HTML 错误页 |
| 添加后没有变化 | POST 是否发出、响应是否201、状态数组是否更新、是否直接突变React状态 |
| 刷新后数据消失 | 是否重启了内存Go服务，是否只在前端数组里伪造新增 |
| 列表勾选串行错位 | key 是否使用稳定id，是否用下标导致身份错配 |
| 请求成功但仍显示失败 | JSON envelope、字段类型、204空正文是否按契约处理 |
| 开发能用构建后404 | 生产API代理、静态路径、SPA回退范围是否正确 |

详细排错步骤见 04 文档。浏览器 Console 和后端日志是不同观察面：前者看页面执行，后者看服务端处理；单看任意一端都可能漏掉中间代理问题。

## 回到当前项目读代码

以下路径基于当前桌面学习时的本地仓库 `/path/to/dushu2.0`。它们说明当前读代码的入口，不是要求把待办练习拷贝进业务工程。

| 文件或目录 | 阅读目的 |
| --- | --- |
| `web/package.json` | 找 dev、build、typecheck 脚本与实际 React 依赖 |
| `web/index.html` | 找前端 HTML 入口与挂载节点 |
| `web/src/main.tsx` | 找实际应用挂载、全局样式与顶层容器 |
| `web/vite.config.ts` | 看开发端口、`GATEWAY_URL`、`/api` 和 WebSocket 代理 |
| `web/src/shared/api/http.ts` | 看统一HTTP处理、认证失败和JSON响应处理 |
| `web/src/shared/api/endpoints.ts` | 找业务接口函数，理解页面如何调用网关 |
| `web/src/features/` | 按业务功能寻找页面、组件与状态 |
| `platform/internal/gateway/httpapi/` | 对照真实HTTP路由、参数和服务端响应 |

本地实际开发配置从 `GATEWAY_URL` 读取网关目标，默认是 `http://127.0.0.1:8080`。这只是配置默认值，当前运行环境是否在此地址、是否经8000网页入口，需看真实启动方式。不要把本练习的 `19090/15173` 套到业务平台，也不要把 Docker 内网服务名直接填进浏览器请求。

业务平台已有登录、组织与客户隔离、设备控制权等约束。教学API返回统一 `{data}` envelope，并不表示业务平台所有接口也使用完全相同的包装；接入真实接口时，以现有请求层和后端契约为准。不能为了让练习请求成功，去放开现有认证或直接调用设备动作。

建议挑一个只读接口跟踪：先从页面操作找到 endpoints 函数，再读 http.ts，看它构造什么请求；打开 Network 查看最终URL和响应；最后到网关路由核对参数。这样你会把组件与熟悉的 Java Controller/Service 调用链连接起来。

## 练习与自查

### 第一组只改页面

1. 添加“只看未完成”复选框，用当前 tasks 派生出显示列表。服务端不需要变化。
2. 在每项旁边显示 `createdAt` 的本地时间，并保持原始字符串用于提交或核对。
3. 把空列表文案与请求失败文案区分开。
4. 把 TaskRow 拆成子组件，保持父组件拥有任务数组。

验收时，在列表中同时放完成与未完成任务，切换过滤条件后计数和勾选身份仍正确。不要通过清空原 tasks 来实现显示过滤，否则取消过滤时找不回完整列表。

### 第二组跟踪后端

1. React 新建“由 React 创建”，停止 React 前端，切到 Vue 刷新并确认可见。
2. Vue 把任务设为完成，切回 React 刷新并确认完成状态一致。
3. 在 Network 中检查 PATCH 的 Payload 是否确实出现 `done: false`。
4. 删除后确认响应204，页面不出现 JSON 解析错误。

验收时以双方页面刷新后的同一资源为准。两端只是在本地数组里显示相同文字，不能证明写入了同一个后端。

### 第三组主动制造可解释失败

1. 停止教学 Go 服务，点击刷新，观察请求失败和页面反馈，再恢复后端重新刷新。
2. 输入超过后端标题长度的文本，观察400状态与服务端message，输入草稿仍应保留。
3. 在浏览器里请求一个不存在的任务编号，识别404与网络错误的差别。
4. 临时在练习分支改错代理目标，再从Network和Vite终端定位上游连接问题，最后恢复。

失败练习只针对这套本地教学服务，不要停用正在运行的业务平台或向真实设备发指令。

### 你应该能用自己的话解释

- Node、Vite、浏览器、Go分别在哪运行，谁执行 fetch？
- 为什么浏览器看到15173，而Go实际监听19090？
- TypeScript接口为什么不能保证远端JSON正确？
- React setter为什么要用旧状态函数，为什么不直接push？
- Vue脚本为什么写 `.value`，模板却经常不用？
- 初次加载、空数据、请求失败分别对应哪些UI？
- 页面取消请求后，为什么不能断言服务器没有执行？
- 为什么 `npm run build` 成功仍然需要做真实API联调？

如果这些问题能结合示例说清楚，你就已经具备接手现有页面的一条完整阅读路径：入口 → 组件 → 状态 → API层 → 浏览器HTTP → 后端 → 回执 → 渲染。

## 版本和资料

示例直接版本为 React/React DOM `19.2.0`、Vue `3.5.22`、Vite `7.1.7`、TypeScript `5.9.3`，插件和类型包也已固定在各自 package.json 中。npm registry的发布时间记录显示这些直接版本均早于2026年11月18日；保留lock而不是依赖版本标签随时间移动。示例在Node `24.22.1`、npm `11.19.1`运行过两套typecheck与生产构建。两套页面还分别通过真实 Chrome → Vite → Go 验收：首屏读取200、新建201、勾选与取消勾选PATCH 200、刷新读取、删除204、121字符标题返回400且页面可见；该过程中未发现浏览器控制台异常。这证明了上述本地练习路径，不代表真实业务平台或生产部署已经验证。

继续学习时按问题选资料：React的状态问题查state与Effect章节，Vue的响应式问题查ref/computed/watch，代理问题查Vite server配置，HTTP行为查Fetch。不要仅按框架名字把所有生态工具一次装齐。

- [React 官方学习](https://react.dev/learn)
- [Vue 官方指南](https://vuejs.org/guide/introduction.html)
- [TypeScript 手册](https://www.typescriptlang.org/docs/handbook/intro.html)
- [Vite 指南](https://vite.dev/guide/)
- [npm ci](https://docs.npmjs.com/cli/v11/commands/npm-ci/)
- [MDN Fetch](https://developer.mozilla.org/en-US/docs/Web/API/Fetch_API/Using_Fetch)
- [npm registry React发布信息](https://registry.npmjs.org/react)
- [npm registry Vue发布信息](https://registry.npmjs.org/vue)
