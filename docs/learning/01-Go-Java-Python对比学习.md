# Go Java Python 对比学习

面向已经会写 Java、熟悉 Spring Boot，希望尽快读懂和修改 Go 服务，同时能理解 Python 服务与脚本的开发者。

学习资料日期：2026 年 11 月 26 日。本文是个人学习手册，不是度数项目的新架构或业务规范。项目里的具体业务约束仍以仓库已有文档为准。

代码阅读基线：Java 基础示例可用 Java 17，虚拟线程示例明确要求 Java 21 或更高；Python 示例按 Python 3.10 或更高书写；Go 示例采用 Go 1.22 及以后支持的稳定基础语法。真实项目如果在构建配置中要求更高版本，始终以项目要求为准，不能用本手册的入门基线降低项目版本。

你最值得保留的是 Java 开发中已有的能力：按职责拆模块、通过接口隔离依赖、处理数据库事务、设计 HTTP 契约、测试业务边界。这些经验在 Go 和 Python 中仍然成立。需要重新建立的是“代码怎样表达这些职责”的习惯。

本册先解决语言与工程概念，完整 HTTP 服务见 [Go 服务从零到运行](02-Go服务从零到运行.md)，页面写法见 [Vue 与 React 学习](03-Vue与React学习.md)，浏览器到后端的完整链路见 [前后端联调实战](04-前后端联调实战.md)。配套练习目录是 `examples/`。

## 目录

1. [三种语言先建立同一幅图](#三种语言先建立同一幅图)
2. [从一个完整程序开始](#从一个完整程序开始)
3. [包和依赖到底是什么](#包和依赖到底是什么)
4. [变量类型与零值](#变量类型与零值)
5. [条件循环和函数](#条件循环和函数)
6. [值指针与对象共享](#值指针与对象共享)
7. [切片映射与字符串](#切片映射与字符串)
8. [结构体方法接口与组合](#结构体方法接口与组合)
9. [显式组装依赖](#显式组装依赖)
10. [错误处理与资源释放](#错误处理与资源释放)
11. [请求上下文与超时取消](#请求上下文与超时取消)
12. [并发的三个思维模型](#并发的三个思维模型)
13. [JSON 日期和更新语义](#json-日期和更新语义)
14. [泛型与函数作为参数](#泛型与函数作为参数)
15. [测试与常用工具](#测试与常用工具)
16. [回到真实项目怎么读](#回到真实项目怎么读)
17. [常见误类比速查](#常见误类比速查)
18. [一周学习安排](#一周学习安排)
19. [练习与参考答案](#练习与参考答案)
20. [官方资料入口](#官方资料入口)

## 三种语言先建立同一幅图

先把“语言”“运行时”“Web 框架”“项目组织方式”分开。Java 是语言，JVM 是运行环境，Spring Boot 是框架与自动配置体系；Python 是语言，CPython 是常见实现，FastAPI 或 Django 是 Web 框架；Go 是语言与工具链，`net/http` 是标准库中的 HTTP 支持，Gin、Echo、Fiber 等是其他 HTTP 框架。比较 Go 与 Spring Boot 时，常常把语言和框架放在了同一层。

| 你想完成的事情 | Java 常见写法 | Go 常见写法 | Python 常见写法 |
| --- | --- | --- | --- |
| 定义业务数据 | class、record | struct | class、dataclass |
| 定义行为约束 | interface | interface | Protocol、ABC 或约定的鸭子类型 |
| 实例化对象 | `new Service(repo)` | `NewService(repo)`，本质是普通函数 | `Service(repo)` |
| 处理预期失败 | 抛异常，在边界转换 | 返回 `error`，调用者检查 | 抛异常，在边界转换 |
| HTTP 入站 | Controller、Filter | Handler、中间件 | 路由函数、中间件 |
| 序列化 JSON | Jackson 等库 | `encoding/json` | `json`，或框架使用的模型库 |
| 下载第三方依赖 | Maven、Gradle | Go Modules | pip 等工具，配合虚拟环境 |
| 并发执行工作 | 线程、虚拟线程、Executor | goroutine、锁、channel | thread、process、asyncio |
| 自动化测试 | JUnit 等 | `testing` 与 `go test` | `unittest`、pytest 等 |
| 部署结果 | 常见是 JAR 与运行环境 | 常见是目标平台二进制 | 源码或包、解释器与依赖环境 |

这些是常见对应关系，不是强制绑定。例如 Java 也能写没有 Spring 的 HTTP 程序，Go 也能使用代码生成与依赖注入工具，Python 也能做严格的静态类型检查。

Go 服务的可理解性来自明确的调用与组装。你读到 `service := NewService(repo)`，就能顺着参数看到它依赖谁。Spring Boot 常把这件事交给注解、自动配置和容器完成。刚切换时，你会觉得 Go “什么都要手动写”；熟悉后，排查“到底用的是哪个实现”通常会更直接。

## 从一个完整程序开始

### Java 程序

保存为 `Hello.java`：

```java
public class Hello {
    public static void main(String[] args) {
        System.out.println("你好，后端开发");
    }
}
```

```bash
javac Hello.java
java Hello
```

`javac` 编译源代码，常见产物是 JVM 字节码；`java` 启动 JVM 执行。现代 Java 还支持直接运行单文件源码等方式，但先理解上面这条链路，更容易看懂构建工具在替你做什么。

### Go 程序

保存为 `main.go`：

```go
package main

import "fmt"

// main 是这个可执行程序的入口。
func main() {
    fmt.Println("你好，后端开发")
}
```

```bash
go run main.go
go build -o hello main.go
./hello
```

`go run` 会先编译再运行，不是逐行解释执行。`go build` 把构建结果留在你指定的位置。Go 的运行时与垃圾回收支持通常随可执行程序一起构建；是否还能依赖系统动态库，要看 cgo、构建参数与具体依赖，不能把“一个二进制”理解为任何项目都绝对没有外部依赖。

真实工程应优先按包运行，例如 `go run ./cmd/server`。`go run main.go` 只选择你列出的文件；当同目录里还有其他参与编译的文件时，两者含义不同。

### Python 程序

保存为 `hello.py`：

```python
def main() -> None:
    print("你好，后端开发")


if __name__ == "__main__":
    main()
```

```bash
python3 hello.py
```

`if __name__ == "__main__"` 让脚本被直接运行时执行入口，被其他模块导入时不自动启动这个入口。Python 的常见实现也会涉及字节码等内部步骤，所以“Python 完全没有编译过程”并不准确；对日常开发，更重要的区别是你通常把程序交给指定 Python 环境运行。

### 查看工具实际来自哪里

```bash
java -version
javac -version
go version
python3 --version
command -v java
command -v go
command -v python3
```

机器能找到某个命令，不代表版本符合项目要求。先看项目的 `go.mod`、Java 构建配置与 Python 版本说明，再决定用哪个 SDK。不要因为已有服务能运行，就推断当前终端的工具链也正确。

## 包和依赖到底是什么

### Go 的四个概念

| 概念 | 含义 | 例子 |
| --- | --- | --- |
| 文件 | 存放源代码 | `service.go` |
| package | 一组一起编译、共享包内名称空间的源文件 | `package task` |
| module | 由 `go.mod` 定义的版本与依赖管理单元 | `module example.com/study/tasks` |
| import path | 引用某个包的完整路径 | `example.com/study/tasks/internal/task` |

通常同一目录中的普通 Go 文件属于同一个包；测试存在 `package task_test` 这样的外部测试包用法。一个 module 可以包含很多 package，也可以包含多个可执行程序。

假设目录如下：

```text
tasks/
  go.mod
  cmd/
    server/
      main.go
  internal/
    task/
      model.go
      service.go
```

`go.mod` 写：

```go
module example.com/study/tasks

go 1.22
```

`internal/task/model.go` 和 `service.go` 都声明 `package task`。在 `cmd/server/main.go` 里导入：

```go
import "example.com/study/tasks/internal/task"
```

导入路径由 module 路径和子目录路径组成。它不是“从当前文件往上找几级”的相对文件路径；在这个本地 module 里使用该包，也不意味着一定需要去访问 `example.com`。

同包文件里的类型、函数、变量通常可以直接互相使用，所以 `service.go` 使用 `model.go` 定义的 `Task`，不需要 `import "model.go"`。Go 导入的是包，不是某一个 `.go` 文件。

### 为什么文件上面导入很多包

看到下面的导入，可以先分三组理解：

```go
import (
    "context"
    "encoding/json"
    "net/http"

    "github.com/redis/go-redis/v9"

    "dushu/platform/internal/device/app"
    "dushu/platform/pkg/contract"
)
```

第一组是标准库，不需要像 Maven 依赖一样单独声明版本。第二组是第三方 module 里的包，版本由 `go.mod` 管理。第三组是当前项目自己定义的包。

这里的三组只是便于阅读的分组习惯。真正判定一个包来自哪里，要结合 module 声明、依赖配置及工具链。`import` 只说明当前源文件使用了哪个包，**不会替你创建 Redis 连接、启动 HTTP 服务，也不会自动把对象注入 Service**。

Java 的 `import com.example.Task` 常以类型为主要使用单位；Go 的 `import ".../task"` 引入包，之后使用 `task.Service`、`task.New` 等导出名称。Python 的 `import task` 则涉及运行时导入机制，模块顶层代码通常会在首次导入时执行。Go 的包初始化也有规则，但不要把业务启动流程藏进 `init()`；读服务时优先找到 `main()` 中显式的启动过程。

### 导出名称和包别名

```go
package task

type Task struct { // 包外可访问。
    ID    int64  // 包外可访问，也可参与默认 JSON 编码。
    title string // 仅当前包可直接访问。
}
```

首字母大小写决定的是包外可见性，不是 Java 中按对象划分的 `private`。同一个包里的其他文件可以访问 `title`。

当两个包重名时，可以给导入起别名：

```go
import (
    deviceapp "dushu/platform/internal/device/app"
    botapp "dushu/platform/internal/bot/app"
)
```

别名只改变当前文件里的引用名。少量有明确目的的 `_ "某个包"` 是为了触发初始化副作用，例如某些数据库驱动的注册；普通业务代码应避免为了省打字使用点导入。

### go.mod 和 go.sum

`go.mod` 记录 module 身份、Go 版本要求以及依赖约束等。`go.sum` 保存下载 module 的校验记录。它们一起支持依赖管理，但 `go.sum` 不是 npm 锁文件的简单翻版，不能通过手工删改它来“选定想要的版本”。应通过 Go 命令调整依赖。参见 [Go 官方依赖管理说明](https://go.dev/doc/modules/managing-dependencies)。

常用命令：

```bash
go mod init example.com/study/tasks
go mod tidy
go list ./...
go list -m all
go env GOMOD
go doc net/http.Handler
```

`go mod init` 只在创建一个新 module 时做；接手已有项目应先进入现有 `go.mod` 所在目录，不要在任意子目录里再创建一个。

`go mod tidy` 根据当前代码与测试整理依赖，可能修改 `go.mod` 与 `go.sum`，也可能访问网络。执行后要看差异，不能把它当作“任何报错都运行一次”的修复按钮。为项目添加第三方包时，使用经过确认的具体版本；这套练习的 Go 服务使用标准库，避免把第一次学习卡在依赖下载上。

### Java 和 Python 的对应物

Java 工程的 `pom.xml` 或 `build.gradle` 描述构建与依赖；源码的 package 与 Maven module 不是同一个概念。类似地，Go package 与 Go module 也不相同。仓库里有多个 `cmd/` 程序，不代表必须拆成多个 module。

Python 中一个 `.py` 文件通常可以作为一个模块，包用来组织模块；第三方发行包名称和导入名称可能不同，因此“pip 安装名必须等于 import 名”也不成立。项目依赖可以由 `pyproject.toml` 等配置描述，并通过工具生成锁定结果；`requirements.txt` 是常见安装清单形式，但不是 Python 中唯一的项目格式。

先把 Python 环境隔开：

```bash
python3 -m venv .venv
.venv/bin/python -m pip --version
.venv/bin/python -c 'import sys; print(sys.executable)'
```

使用 `.venv/bin/python -m pip` 能清楚地把安装动作绑定到当前解释器。虚拟环境主要隔离解释器环境与第三方包，不等于容器，也不会自动隔离操作系统文件、数据库或网络。环境原理见 [Python 官方虚拟环境教程](https://docs.python.org/3/tutorial/venv.html)。

## 变量类型与零值

### 同一组数据的三种写法

以下是各语言函数或入口内部的片段：

```java
String title = "学习 Go";
int count = 3;
boolean done = false;
var description = "先读一个请求链路";
```

```go
title := "学习 Go"
count := 3
done := false
var description string = "先读一个请求链路"
```

```python
title: str = "学习 Go"
count: int = 3
done: bool = False
description = "先读一个请求链路"
```

Java 的 `var` 和 Go 的 `:=` 都会在编译时确定类型，并没有让变量变成可以随意换类型的动态容器。Python 类型标注通常不会在普通运行时自动阻止你传错类型；需要静态检查工具或明确的运行时校验。

Go 的 `:=` 是短变量声明，主要在函数体内部使用，并要求当前作用域里至少有一个新变量。只有给已有变量赋值时用 `=`。

```go
title := "第一版"
title = "第二版"
```

### 零值让你更早遇到语义问题

```go
var count int       // 0
var done bool       // false
var title string    // ""
var tags []string   // nil 切片
var indexes map[string]int // nil map
var current *Task   // nil 指针；Task 假设是已定义类型。
```

Go 的变量声明后有零值；它方便创建数据，但不会替你保证业务有效。例如 `Task{}` 是合法结构体值，却可能缺少必需标题。是否允许空标题仍需要业务层验证。

Java 的对象字段与数组元素有默认值，局部变量通常必须在使用前明确赋值；Python 的一个名字如果还没绑定对象就使用，会在运行时失败。不要把这三种行为混成“语言都会自动填默认值”。

### 数值类型与金额

Go 的 `int` 宽度与目标平台有关，接口里需要固定宽度时可以用 `int64`。不同数值类型之间通常要显式转换。Python 的整数通常能按需扩展精度；Java 的整数类型有固定范围，这些差异会影响溢出与序列化。

```go
var total int64 = 100
count := 2
average := total / int64(count)
```

整数除法得到整数结果。想要浮点计算需要明确转换，但金额也不能因为使用方便就直接用 `float64`。金额可用约定单位的整数或适合业务的十进制方案。这个选择属于接口与领域模型设计，不能靠更换语言自动解决。

### nil null 和 None

Go 的 `nil` 只能用于允许它的类型，如指针、切片、map、函数、channel 和接口。`string` 不能被赋值为 `nil`。Java 的引用可以是 `null`，基本类型不可以；Python 的 `None` 是一个对象，用 `is None` 判断通常最清楚。

Go 里“没有值”和“值为空字符串”应根据业务区分。如果更新接口允许“未提供标题表示不改”，就不能只用一个普通 `string` 同时表达未提供与空标题。后面的 JSON 章节会处理这个问题。

## 条件循环和函数

### 参数类型放在名字后面

```java
static String label(String title, boolean done) {
    return done ? "已完成：" + title : "待处理：" + title;
}
```

```go
// label 根据完成状态生成展示文字。
func label(title string, done bool) string {
    if done {
        return "已完成：" + title
    }
    return "待处理：" + title
}
```

```python
def label(title: str, done: bool) -> str:
    return f"已完成：{title}" if done else f"待处理：{title}"
```

Go 没有三元运算符，短小条件通常就写 `if`。函数可以返回多个值，这是 `result, err := load()` 广泛出现的原因。返回多个值本身不限定用途，也可以返回“查到的值”和“是否存在”。

### 循环的读法

Go 的这些片段都可以放在函数体里：

```go
for i := 0; i < 3; i++ {
    fmt.Println(i)
}

for count > 0 { // 类似 while。
    count--
}

for index, title := range titles {
    fmt.Println(index, title)
}
```

`range` 的结果随被遍历的类型变化：切片常用索引与元素，map 常用键与值，字符串给出字节位置与 Unicode 码点。只要元素时用 `for _, item := range items`。`_` 是明确丢弃某个值，不是一个可以随后读取的普通变量。

Go 的 `range` 元素值通常是副本。下面不能完成你想要的更新：

```go
for _, item := range items {
    item.Done = true // 当 items 是 []Task 时，只修改副本。
}
```

可以改为：

```go
for i := range items {
    items[i].Done = true
}
```

如果 `items` 是 `[]*Task`，循环拿到的是指针值的副本，沿指针修改的又是原对象。先确认集合元素到底是值还是指针，再理解这段代码是否修改了原数据。

### 布尔值没有随意的隐式转换

Go 中不能写 `if len(items) { ... }`，要写 `if len(items) > 0 { ... }`。Python 常用空容器的真假值判断，Java 则要求条件为布尔表达式。切换语言时，优先把条件写完整，避免让简写掩盖业务含义。

### 相等不等于身份

Java 用 `equals` 表达对象内容相等时，要确认类是否实现了预期语义；`==` 比较引用时是身份比较。Python 的 `==` 通常用于值比较，`is` 用于对象身份。Go 能否使用 `==` 取决于类型是否可比较：切片、map、函数不能像整数那样互相比较，通常只能与 `nil` 比较。需要比较切片内容时，应选适当方法或明确逐元素比较。

## 值指针与对象共享

这是 Java 转 Go 最容易“代码看得懂，结果猜不对”的地方。先记住：**Go 的赋值和参数传递会复制值；Java 传参也是值传递，引用类型复制的是引用值；Python 的名字绑定与参数传递会共享被引用的对象。** 之后再问这个值里面是否包含指向其他数据的部分。

### Java 修改对象与替换参数

片段，假设 `Task` 有可修改的 `title` 字段：

```java
static void rename(Task task) {
    task.title = "新标题"; // 调用者能看到同一对象的字段变化。
}

static void replace(Task task) {
    task = new Task(); // 只改变形参持有的引用，不替换调用者变量。
}
```

因此不要说“Java 对象是引用传递”。调用者与形参持有相同对象的引用值，和“把调用者那个变量本身传进函数”是两回事。

### Go 结构体值会复制

完整程序，可以独立保存为 `main.go`：

```go
package main

import "fmt"

type Task struct {
    Title string
}

// renameValue 修改传进来的结构体副本。
func renameValue(task Task) {
    task.Title = "值参数里的标题"
}

// renamePointer 通过指针修改原结构体。
func renamePointer(task *Task) {
    task.Title = "指针参数里的标题"
}

// main 展示两种传参结果。
func main() {
    task := Task{Title: "原标题"}
    renameValue(task)
    fmt.Println(task.Title)
    renamePointer(&task)
    fmt.Println(task.Title)
}
```

输出：

```text
原标题
指针参数里的标题
```

`&task` 获取地址；`*Task` 是“指向 Task 的指针类型”。`*p` 也可以在表达式里表示解引用。Go 允许通过结构体指针直接用 `task.Title` 访问字段，所以你经常不需要手写 `(*task).Title`。

普通 Go 开发仍然使用自动内存管理，不需要像 C 那样配对 `malloc/free`。指针的首要学习价值是理解共享、修改和对象身份；什么时候指向堆、什么时候能分配在栈上，先交给编译器分析。不要为了“优化”把所有数据都改成指针。

### 复制结构体不等于递归复制所有数据

```go
type Task struct {
    Title string
    Tags  []string
}

a := Task{Title: "A", Tags: []string{"Go"}}
b := a
b.Title = "B"
b.Tags[0] = "Java"
```

这里 `a.Title` 仍为 `A`，但 `a.Tags[0]` 会变为 `Java`。结构体复制了字段，切片字段的底层数组仍可能被共享。Java 的对象浅拷贝与 Python 的浅拷贝也有类似的“外层新了，里面还共享”问题，但具体规则应按语言与类型逐项看。

### Python 的绑定与可变对象

```python
def rename(task: dict[str, str]) -> None:
    task["title"] = "新标题"


def replace(task: dict[str, str]) -> None:
    task = {"title": "另一份"}


task = {"title": "原标题"}
rename(task)
replace(task)
print(task["title"])  # 新标题
```

`replace` 里的重新赋值只让局部名字指向新字典。理解这点，比背“Python 是按什么方式传参”的名词更实用。名字与对象共享的说明可查 [Python 类教程中的名称与对象](https://docs.python.org/3/tutorial/classes.html#a-word-about-names-and-objects)。

### 锁和某些对象不能随意复制

带 `sync.Mutex` 的结构体在开始使用后不应被复制；很多客户端、池和运行时对象也有自己的并发与生命周期契约。看到一个大型 `Service` 的方法使用 `*Service` 接收者，常见原因是需要共享同一份状态与依赖，而不是每次复制整个 Service。

## 切片映射与字符串

### 切片先理解长度容量和底层数组

```go
names := []string{"张三", "李四"}
names = append(names, "王五")
fmt.Println(len(names))
```

`[]string` 是切片类型。`[3]string` 是长度为 3 的数组类型，二者不同。切片可以增长，但 `append` 可能复用原底层数组，也可能分配新数组，因此必须接住它返回的新切片值。

```go
a := []int{1, 2, 3}
b := a[:2]
b[0] = 9
fmt.Println(a) // [9 2 3]
```

`b := a[:2]` 不是 Python 的 `a[:2]` 那种生成新列表的相同语义。Go 的这次切片操作通常共享底层数组；要明确复制内容，可以：

```go
copied := make([]int, len(a))
copy(copied, a)
```

如果元素本身包含 map、切片或指针，这仍是逐元素复制，不是递归深拷贝。

### nil 切片可追加，nil map 不能直接写

```go
var names []string
names = append(names, "第一项") // 可以。

var indexes map[string]int
_, ok := indexes["Go"] // 读取可以，ok 为 false。
// indexes["Go"] = 1 // 对 nil map 写入会 panic。

indexes = make(map[string]int)
indexes["Go"] = 1
```

Go map 的读取可以返回两个值：

```go
count, ok := indexes["Go"]
if !ok {
    // 键不存在，与键存在但值为 0 是两种情况。
}
```

遍历 map 的顺序不应当作业务顺序依赖。接口如果要求按创建时间展示，应该显式排序后输出。普通 map 也不允许你无保护地进行并发读写；使用锁或让单个 goroutine 拥有它，取决于实际访问方式。

### Java Python Go 的常见容器

| 需求 | Java | Go | Python |
| --- | --- | --- | --- |
| 有顺序的一组值 | `List<T>` | `[]T` | `list[T]` |
| 固定长度数据 | 数组 | `[N]T` | 可用 tuple 等，按需求选择 |
| 键值索引 | `Map<K,V>` | `map[K]V` | `dict[K,V]` |
| 去重集合 | `Set<T>` | 常见 `map[T]struct{}` | `set[T]` |
| 空集合判断 | `isEmpty()` | `len(x) == 0` | 常见 `not x` |
| 追加元素 | `list.add(x)` | `slice = append(slice, x)` | `list.append(x)` |

Go 中用 map 表示集合是一个常用写法，不代表每次需要集合都应该手写复杂工具库。你可以先在业务代码里用清楚的局部表示，出现真实复用后再整理。

### 中文字符串不能直接照搬下标逻辑

```go
s := "设备A"
fmt.Println(len(s)) // UTF-8 编码的字节数，结果为 7。
fmt.Println(len([]rune(s))) // Unicode 码点数，结果为 3。

for byteIndex, ch := range s {
    fmt.Printf("%d %c\n", byteIndex, ch)
}
```

Go 字符串的索引读取字节。Java `String.length()` 计算 UTF-16 代码单元，Python 常见字符串的 `len()` 计算 Unicode 码点；三者都不能直接等同于用户视觉上看到的字符数，例如带组合符号的字符或某些 emoji 序列。

所以“最多 100 个字”的产品要求必须明确到底按什么计数。对当前平台已有的字符计数约定，应遵守项目规范，不能因改写语言就换成字节数。

## 结构体方法接口与组合

### 结构体是数据形状，方法提供行为

Java 片段：

```java
final class Task {
    private final long id;
    private boolean done;

    Task(long id) {
        this.id = id;
    }

    void complete() {
        this.done = true;
    }
}
```

Go 对应片段：

```go
type Task struct {
    ID   int64
    Done bool
}

// Complete 把任务标为完成。
func (t *Task) Complete() {
    t.Done = true
}
```

Python 对应片段：

```python
from dataclasses import dataclass


@dataclass
class Task:
    id: int
    done: bool = False

    def complete(self) -> None:
        self.done = True
```

Go 的方法写在结构体声明外面，但仍属于这个类型的方法集。`func (t *Task) Complete()` 中 `t` 是接收者名称，不是关键字，你也会看到 `s`、`r`、`a` 等短名称。它不是必须统一成 `this`。语法基础见 [Go 官方方法教程](https://go.dev/tour/methods)。

### 指针接收者与值接收者

需要修改接收者状态、避免复制较大对象、保护带锁对象的一致身份时，通常用指针接收者。只读的小值类型有时用值接收者。对同一个类型，应保持清楚一致的使用方式。

Go 可以在一些方法调用场景自动取地址或解引用，但接口满足关系仍然受方法集规则约束。若 `Complete()` 定义在 `*Task` 上，那么要求 `Complete()` 的接口由 `*Task` 满足，不能因此推断 `Task` 也满足。

### Go 接口是由使用方描述需要什么

Java 片段：

```java
interface TaskRepository {
    Task find(long id);
}

final class MemoryTaskRepository implements TaskRepository {
    public Task find(long id) {
        // 查询实现。
        return null;
    }
}
```

Go 对应片段：

```go
type Repository interface {
    Find(id int64) (Task, bool)
}

type MemoryRepository struct {
    items map[int64]Task
}

// Find 按编号查询任务。
func (r *MemoryRepository) Find(id int64) (Task, bool) {
    item, ok := r.items[id]
    return item, ok
}

// 编译期检查：*MemoryRepository 必须满足 Repository。
var _ Repository = (*MemoryRepository)(nil)
```

没有 `implements`，只要方法集满足接口，赋值与调用就能通过编译。上面最后一行是在编译时明确检查，不会创建一个可用仓储，也不会调用查询。

先定义真正需要的接口，不必给所有结构体机械地配一个 `IWhateverService`。如果使用方只需要 `Find`，它可以依赖只有 `Find` 的接口；把所有数据库操作都塞进一个全局大接口，通常会增加测试与理解成本。Go 的隐式接口思想见 [官方 FAQ](https://go.dev/doc/faq#interfaces_and_types)。

### Python 的鸭子类型和 Protocol

Python 运行时常常只要求“这个对象有需要的方法”，并不要求显式继承某个接口。希望静态检查更清楚时，可以使用 Protocol：

```python
from dataclasses import dataclass
from typing import Protocol


@dataclass
class Task:
    id: int
    title: str


class Repository(Protocol):
    def find(self, task_id: int) -> Task | None:
        ...


class MemoryRepository:
    def __init__(self) -> None:
        self._items: dict[int, Task] = {}

    def find(self, task_id: int) -> Task | None:
        return self._items.get(task_id)
```

`Protocol` 主要服务静态类型检查；它与 Go 在编译时检查接口、Java 显式实现接口的机制并不相同。Python 还提供 ABC 等抽象类方式，具体选哪种看团队的类型检查与运行时要求。

### 组合与嵌入

Java 常见通过字段持有另一个对象；Go 同样可以这么做：

```go
type Service struct {
    repo Repository
}
```

Go 还有匿名嵌入，可以提升被嵌入类型的方法与字段，但这不等于 Java 的类继承。嵌入不是建立“父类子类”的虚方法覆盖关系。先用显式字段组合，等遇到已有代码中的嵌入再学习提升规则，通常更容易把职责讲清楚。

## 显式组装依赖

你在 Spring Boot 中可能依赖构造器注入：

```java
@Service
final class TaskService {
    private final TaskRepository repository;

    TaskService(TaskRepository repository) {
        this.repository = repository;
    }
}
```

Go 中也保留构造器注入这个思路，只是通常由你显式调用构造函数。以下是一个不依赖第三方库的完整程序：

```go
package main

import (
    "errors"
    "fmt"
)

type Task struct {
    ID    int64
    Title string
}

type Repository interface {
    Find(id int64) (Task, bool)
}

type MemoryRepository struct {
    items map[int64]Task
}

// Find 从内存查询任务。
func (r *MemoryRepository) Find(id int64) (Task, bool) {
    task, ok := r.items[id]
    return task, ok
}

type Service struct {
    repo Repository
}

// NewService 用指定仓储创建服务。
func NewService(repo Repository) *Service {
    return &Service{repo: repo}
}

// Get 查询任务并转换查无记录的结果。
func (s *Service) Get(id int64) (Task, error) {
    task, ok := s.repo.Find(id)
    if !ok {
        return Task{}, errors.New("任务不存在")
    }
    return task, nil
}

// main 创建依赖并调用业务服务。
func main() {
    repo := &MemoryRepository{
        items: map[int64]Task{
            1: {ID: 1, Title: "读懂依赖注入"},
        },
    }
    service := NewService(repo)
    task, err := service.Get(1)
    if err != nil {
        fmt.Println(err)
        return
    }
    fmt.Println(task.Title)
}
```

这个程序里的“容器组装”就是 `main()` 的几行代码。把内存仓储换成满足相同接口的数据库仓储，`Service.Get` 不需要知道连接串、SQL 驱动和连接池怎么创建。

`NewService` 不是语法上的构造器，Go 不会自动调用它。它只是一个命名清楚的普通函数，因此可以返回错误、接收配置、检查必需依赖，也可以根据需要直接返回接口或具体类型。不要仅因为看见 `New` 就认定这个函数已经启动了后台线程或网络监听，必须读它的实际实现。

服务的启动入口适合做组装：读取配置，建立数据库和总线连接，创建仓储，创建业务服务，注册入口，启动监听，等待退出，释放资源。业务规则留在对应模块内，避免把 `main()` 写成全业务系统的脚本。

## 错误处理与资源释放

### 预期失败怎样向上交给调用者

Java 片段：

```java
Task load(long id) {
    if (id <= 0) {
        throw new IllegalArgumentException("编号必须为正数");
    }
    return repository.find(id);
}
```

Go 对应片段：

```go
// load 查询指定任务。
func load(id int64) (Task, error) {
    if id <= 0 {
        return Task{}, errors.New("编号必须为正数")
    }
    return repository.Find(id) // 假设该仓储方法返回 (Task, error)。
}
```

Python 对应片段：

```python
def load(task_id: int) -> Task:
    if task_id <= 0:
        raise ValueError("编号必须为正数")
    return repository.find(task_id)
```

这些是风格对照，仓储名字和返回类型须按实际代码定义。Go 的错误分支常写在前面，尽早返回，正常路径保持平直：

```go
task, err := repo.Get(ctx, id)
if err != nil {
    return Task{}, fmt.Errorf("查询任务 %d: %w", id, err)
}
return task, nil
```

`%w` 保留错误链，使上层可以用 `errors.Is` 或 `errors.As` 判断。不要比较 `err.Error() == "任务不存在"` 来决定 HTTP 404，字符串容易因补充上下文而改变。业务层可定义明确错误值或类型，HTTP 层再将它映射为状态码和公开错误信息。

### 错误处理有三个不同责任

第一是补充足以定位问题的上下文，如“读取任务 12”。第二是决定当前操作如何结束，如回滚、返回、继续尝试其他候选。第三是在适当边界把内部错误转换为用户可理解的错误，避免把数据库密码、SQL 细节或内部地址原样返回浏览器。

每一层都打印同一个错误再返回，会造成日志重复；随手 `_ = doSomething()` 又会把失败藏掉。是否可以忽略某次失败，要看它是否影响当前调用承诺，而不是看编译器是否允许。

### defer 和 finally 不是完全同一种作用域

Java 释放读取资源：

```java
try (var input = Files.newInputStream(Path.of("data.txt"))) {
    // 读取 input。
}
```

Go 对应片段：

```go
file, err := os.Open("data.txt")
if err != nil {
    return err
}
defer file.Close()
// 继续读取 file。
```

Python 对应：

```python
with open("data.txt", "r", encoding="utf-8") as file:
    content = file.read()
```

Go 的 `defer` 在当前函数返回时执行，不是在当前 `if` 或 `for` 语句块结束时执行。把成千上万个文件的打开与 `defer Close()` 都放在同一个大循环函数里，会把关闭动作拖到函数结束。可以让每次文件处理进入独立的小函数。

多个 defer 后注册的先执行；直接作为参数传入的表达式会在注册时求值，闭包内部读取变量则要按闭包的执行时机理解。返回文件写入结果时，还要考虑关闭失败是否会影响数据完整性，不能一概忽略。相关规则见 [Go 官方 defer 说明](https://go.dev/blog/defer-panic-and-recover)。

### panic 与 recover

`panic` 不能机械地替代 Java `throw`。参数错误、找不到记录、依赖暂时不可用通常应作为正常错误返回。`panic` 更适合表达程序无法按当前假设继续执行的情况，框架边界可以做有限恢复以避免一个请求破坏整个进程。

`recover` 必须按 Go 的延迟调用规则使用，也不能由一个 goroutine 随意恢复另一个 goroutine 的 panic。对新手，更实用的第一步是让每个 `err` 都有明确去处，之后再研究进程级与请求级恢复策略。

## 请求上下文与超时取消

`context.Context` 经常出现在 Go 服务方法的第一个参数：

```go
func (s *Service) Get(ctx context.Context, id int64) (Task, error)
```

它可以传递取消信号、截止时间和请求范围的信息。它不是一个自动创建后台线程的对象，不是全局配置中心，也不是随意塞所有业务参数的万能 map。

假设仓储支持 `Get(ctx, id)`，应用服务可以为它设置最长执行时间：

```go
// Get 在调用方期限内查询任务，额外限制本次查询的时长。
func (s *Service) Get(ctx context.Context, id int64) (Task, error) {
    queryCtx, cancel := context.WithTimeout(ctx, 2*time.Second)
    defer cancel()
    return s.repo.Get(queryCtx, id)
}
```

要让超时有效，仓储和底层数据库调用也需要使用这个上下文。如果底层代码完全忽略取消、执行长时间 CPU 循环或调用不支持取消的接口，创建了 Context 并不等于它会被强制终止。

一般从入站请求的 `r.Context()` 继续传递，而不是在每一层重新 `context.Background()`。后者可能丢掉原请求取消、截止时间以及当前平台依赖的客户信息。确实需要请求结束后继续做后台工作时，应显式设计工作归属、生命周期和授权信息，不要靠一次替换 Context 偷偷改变语义。

创建派生上下文后通常要调用 `cancel`，即使正常提前结束也应释放相关资源。规则与示例见 [context 标准库文档](https://pkg.go.dev/context)。

Java 中你可能通过框架超时、HTTP 客户端超时、`Future`、取消令牌或请求上下文完成相关工作；Python 中也可能通过 asyncio 的取消与超时、`contextvars` 等实现不同部分。它们没有一个与 Go Context 完全一对一的替代物，按“当前操作什么时候必须停止、哪些信息需要传递”来比较更准确。

## 并发的三个思维模型

### 先把并发与并行分开

并发是多个工作在同一段时间内推进；并行是某一时刻多个工作实际同时执行。大量网络请求可以在等待 I/O 的间隙并发推进，即使业务计算没有同时占满多个 CPU 核心。换成更轻的任务单元，不会自动把数据库连接池、模型调用配额或网络带宽变成无限资源。

### Go 的 goroutine

在函数调用前加 `go`，让该调用在新 goroutine 中执行。调度由 Go 运行时管理；它不是每创建一个 goroutine 就必须创建一个操作系统线程。

完整程序：

```go
package main

import (
    "fmt"
    "sync"
)

// main 启动三个工作并等待全部结束。
func main() {
    var wg sync.WaitGroup
    for i := 1; i <= 3; i++ {
        wg.Add(1)
        go func(id int) {
            defer wg.Done()
            fmt.Println("工作", id)
        }(i)
    }
    wg.Wait()
}
```

输出顺序不固定。`wg.Wait()` 是等待完成的明确机制，不能拿 `time.Sleep(1*time.Second)` 当成可靠替代。这里显式传入循环变量，让数据归属清楚，也方便阅读不同 Go 版本的旧代码。

启动 goroutine 后，要马上回答三个问题：谁等它结束，谁接收它的错误，什么条件下取消它。只写 `go work()` 然后忘记它，在服务关闭、请求超时和客户隔离场景中都会制造问题。

### Java 的虚拟线程

Java 21 起的正式虚拟线程功能，让 Java 也能用较轻的线程单元承载许多并发任务。下面的完整程序需要 Java 21 或更高版本：

```java
import java.util.ArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

public class ConcurrentDemo {
    public static void main(String[] args) throws Exception {
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            var futures = new ArrayList<Future<?>>();
            for (int i = 1; i <= 3; i++) {
                final int id = i;
                futures.add(executor.submit(() -> {
                    System.out.println("工作 " + id);
                }));
            }
            for (var future : futures) {
                future.get();
            }
        }
    }
}
```

它与 goroutine 都可以帮助表达并发任务，但 API、调度、取消与运行时行为不同。虚拟线程适合大量等待 I/O 的任务，不是把 CPU 计算免费加速的开关；更不能据此省去数据库并发限制。参见 [Oracle Java 21 虚拟线程指南](https://docs.oracle.com/en/java/javase/21/core/virtual-threads.html)。

### Python 的 asyncio

下面是完整 Python 3.10+ 程序：

```python
import asyncio


async def work(task_id: int) -> str:
    await asyncio.sleep(0.1)
    return f"工作 {task_id}"


async def main() -> None:
    results = await asyncio.gather(*(work(i) for i in range(1, 4)))
    for result in results:
        print(result)


if __name__ == "__main__":
    asyncio.run(main())
```

`async def` 定义协程函数，调用它通常得到协程对象；`await` 等待可等待对象，`gather` 在这里协调多个任务。不要在协程里直接用 `time.sleep()` 代替 `await asyncio.sleep()`，前者会阻塞事件循环所在的线程。普通同步 HTTP 客户端和重 CPU 计算也不会因包在 `async def` 里就变为非阻塞。阻塞函数如何移出事件循环，见 [Python asyncio 任务文档](https://docs.python.org/3.14/library/asyncio-task.html#running-in-threads)。

### GIL 的正确边界

常见的启用 GIL 的 CPython 构建中，多线程执行纯 Python CPU 密集代码通常不能像多个独立进程那样充分并行；I/O 等待和释放 GIL 的扩展代码要分别讨论。Python 3.13 起提供 free-threaded 构建路线，实际是否无 GIL 取决于解释器构建、运行设置与扩展兼容情况，不能再笼统地说“所有 Python 都只能一个线程执行”。参见 [Python 官方 free-threading 说明](https://docs.python.org/3/howto/free-threading-python.html)。

### 锁与 channel 怎样选

如果只是保护一份共享 map，`sync.Mutex` 常常更容易解释。如果工作之间确实需要排队交接、传递结果或表达背压，channel 可以清楚地表达关系。不要为了“Go 推荐 channel”把每个普通字段访问都改成消息通信。

channel 的发送可能阻塞，读取也可能阻塞；无缓冲 channel 需要发送接收配合，有缓冲也不意味着容量无限。关闭 channel 是生命周期信号，应由明确的发送方所有者协调；向已关闭 channel 发送会 panic。初学阶段先写清同步调用，再按真实需要并发化，会更容易定位错误。

## JSON 日期和更新语义

### 语言类型与 HTTP 契约不是同一层

三种语言最终可能返回完全一样的 JSON：

```json
{
  "data": {
    "id": 1,
    "title": "学习 Go",
    "done": false,
    "createdAt": "2026-11-26T10:00:00Z"
  }
}
```

浏览器关心的是路径、方法、状态码、字段、格式和认证要求，而不是后端用 class、struct 还是 dataclass。前后端联调前先确定这份契约，再分别实现。配套练习使用任务接口：后端 `127.0.0.1:19090`，前端开发服务 `127.0.0.1:15173`；详细操作见第四册。

### Go 字段名与 JSON 名称

```go
type TaskDTO struct {
    ID        int64     `json:"id"`
    Title     string    `json:"title"`
    Done      bool      `json:"done"`
    CreatedAt time.Time `json:"createdAt"`
}
```

结构体字段需要导出，默认 JSON 编码器才能正常读取；标签控制 JSON 字段名。`done` 这个 JSON 名称是小写的，不意味着 Go 字段也应该小写。

使用 `omitempty` 前要明确协议。如果某个布尔字段需要始终返回 `false`，就不能无意中让它因“空值”被省略。`nil` 切片与非 nil 的空切片在默认编码中也可能分别表现为 `null` 与 `[]`；列表接口通常应明确返回数组，避免前端每次都判断两套形状。行为详情见 [encoding/json 文档](https://pkg.go.dev/encoding/json)。

### PATCH 中缺失和 false 必须区分

假设用户发送 `{"done": false}`，这是明确要求“改为未完成”；发送 `{}` 则可能是不修改。普通 `bool` 字段在解码后都可能是 `false`，不足以区分这两种请求。

```go
type UpdateTaskRequest struct {
    Title *string `json:"title"`
    Done  *bool   `json:"done"`
}
```

指针字段可以区分“有具体 false”和“没有具体值”；但默认解码下，缺失与显式 JSON `null` 都可能得到 `nil`，它仍不能自动表达完整三态。若业务要求区分未提供、null、具体值，应使用自定义可选类型、原始字段存在性检查或相应模型方案，并在契约中写清楚。

Java 中 `boolean` 与 `Boolean` 也有类似设计问题，Python 中则可以通过字段存在性、显式哨兵值或模型库的字段集合表达。不要只看语言能否写出一个类型，要看它是否完整表达了更新语义。

### 日期与大整数

跨服务时间通常明确使用带时区的格式，例如 RFC 3339。展示层再转本地时区，不能把服务器本地格式拼成没有时区的字符串让浏览器猜。Go 的时间格式布局使用参考时间 `2006-01-02T15:04:05Z07:00`，不是 Java 的 `yyyy-MM-dd` 模板。

Java 的 `long` 和 Go 的 `int64` 可以容纳比 JavaScript 安全整数范围更大的整数。如果设备编号、数据库主键可能超出浏览器能安全表达的整数范围，应考虑在接口中用字符串传输；不要指望 TypeScript 的 `number` 自动解决精度。Python 也能生成很大的整数，问题仍会在 JSON 消费端出现。

## 泛型与函数作为参数

### 泛型可复用类型关系

Java 示例片段：

```java
static <T> T first(java.util.List<T> values) {
    if (values.isEmpty()) {
        throw new IllegalArgumentException("集合为空");
    }
    return values.get(0);
}
```

Go 示例片段：

```go
// First 返回第一项，并说明是否存在。
func First[T any](values []T) (T, bool) {
    if len(values) == 0 {
        var zero T
        return zero, false
    }
    return values[0], true
}
```

Python 采用兼容 Python 3.10+ 的写法：

```python
from typing import Sequence, TypeVar

T = TypeVar("T")


def first(values: Sequence[T]) -> T:
    if not values:
        raise ValueError("集合为空")
    return values[0]
```

三个例子都保留“输入元素类型与输出类型相同”的关系，但错误表示方式不同。Go 的 `any` 是空接口的别名，不表示编译器不再检查其他类型约束；使用 `any` 作为普通业务数据字段时，也可能把检查推迟到运行期类型断言。泛型的价值是复用真实重复逻辑，不是把每个 CRUD 方法都变成通用基础设施。

### 函数也是可以传递的值

Java 的 Lambda 与函数式接口、Go 的函数值、Python 的函数对象，都能用来传递行为。Go 中的 HTTP Handler、中间件、回调经常使用这个能力。

```go
// Apply 对整数执行调用者指定的变换。
func Apply(value int, transform func(int) int) int {
    return transform(value)
}

result := Apply(3, func(value int) int {
    return value * 2
})
```

这里函数内定义与调用的部分是片段。读 `func(context.Context) error` 时，把它理解为“接收 Context、返回 error 的函数类型”，不必急着联想到某个类。闭包捕获外部变量时同样需要考虑共享状态与并发访问。

## 测试与常用工具

### Go 的最小业务测试

在已有 module 中创建 `title.go`：

```go
package task

import (
    "errors"
    "strings"
)

// NormalizeTitle 去掉首尾空白并拒绝空标题。
func NormalizeTitle(raw string) (string, error) {
    title := strings.TrimSpace(raw)
    if title == "" {
        return "", errors.New("标题不能为空")
    }
    return title, nil
}
```

同目录创建 `title_test.go`：

```go
package task

import "testing"

// TestNormalizeTitle 检查正常输入与业务边界。
func TestNormalizeTitle(t *testing.T) {
    tests := []struct {
        name    string
        input   string
        want    string
        wantErr bool
    }{
        {name: "去首尾空白", input: "  学习 Go  ", want: "学习 Go"},
        {name: "拒绝空白标题", input: "   ", wantErr: true},
    }
    for _, test := range tests {
        t.Run(test.name, func(t *testing.T) {
            got, err := NormalizeTitle(test.input)
            if (err != nil) != test.wantErr {
                t.Fatalf("错误状态不符: err=%v", err)
            }
            if got != test.want {
                t.Fatalf("标题不符: got=%q want=%q", got, test.want)
            }
        })
    }
}
```

在包目录运行 `go test`，或在 module 根目录运行 `go test ./...`。测试文件名、测试函数签名与运行方式属于工具约定，参见 [testing 标准库说明](https://pkg.go.dev/testing)。

### 工具命令对照

| 目的 | Java 常见工具 | Go | Python 常见工具 |
| --- | --- | --- | --- |
| 编译或构建 | Maven、Gradle、javac | `go build` | 按项目打包工具执行 |
| 跑测试 | JUnit 配合构建工具 | `go test` | `python -m unittest`、pytest |
| 格式化 | IDE、项目格式化插件 | `gofmt`、`go fmt` | Ruff format、Black 等 |
| 静态检查 | 编译器、分析插件 | 编译器、`go vet` | Ruff、mypy、pyright 等 |
| 数据竞争辅助检查 | 按工具与运行时配置 | `go test -race` | 按并发模型与工具配置 |
| 看依赖 | dependency tree 等 | `go list -m all` | 安装工具对应命令 |
| 查标准库接口 | Javadoc | `go doc`、pkg.go.dev | `help()`、官方文档 |

这些工具不需要一次全部引入。接手项目优先用已有命令和固定版本，避免个人学习时顺手改变团队工具链。

```bash
go fmt ./...
go vet ./...
go test ./...
go test -run TestNormalizeTitle ./internal/task
```

最后一条是路径示意，只有对应包确实在 `internal/task` 时才这样运行。`./...` 表示递归匹配当前目录下的包，不是“把仓库中的所有语言都测试一遍”。测试通过也只说明这些测试覆盖的行为，不能代替浏览器联调或真实依赖检查。

### 编辑器的三个动作

第一，跳转到定义，确认导入的 `Service` 具体来自哪个包。第二，查找引用，确认方法由 HTTP、总线还是后台任务调用。第三，在方法入口设断点，按一次真实请求看调用栈。工具选择上，熟悉 JetBrains 的开发者可以了解 GoLand，也可以在现有编辑器配置 Go 支持；先让跳转、格式化、测试与调试可用，比比较主题与快捷键更有价值。

## 回到真实项目怎么读

### 先看当前目录属于哪个构建单元

当前仓库的 Go module 在 `platform/`。理解 `module dushu/platform` 后，就能把 `dushu/platform/internal/...` 识别为项目包，而不是需要从网络下载的“陌生 SDK”。`cmd/` 下各目录是多个程序入口，内部业务包按上下文划分。

| 目录 | 用 Java 的概念辅助理解 | 阅读时要找的问题 |
| --- | --- | --- |
| `platform/cmd/<服务>/` | 启动与配置组装 | 创建了哪些依赖，注册了哪些入口 |
| `internal/<上下文>/domain/` | 领域对象、领域约束、端口 | 真实业务数据与不变量是什么 |
| `internal/<上下文>/app/` | 应用 Service、用例 | 一次业务操作调用谁，怎样处理失败 |
| `internal/<上下文>/infra/` | Repository 实现、客户端适配 | 数据库、Redis、协议实现在哪里 |
| `internal/<上下文>/iface/` | Controller、消息监听入口 | 外部请求如何转换为用例调用 |
| `pkg/contract/` | 跨服务 DTO 与发布契约 | 哪些数据可以跨边界通信 |

它们是职责对应，不意味着可以把 Java 中原有的包名原封不动搬过来。尤其是跨服务边界，当前项目要求通过发布契约和 NATS 通信，不能因为“直接调用更方便”去引用另一个服务的 internal 业务实现或共享数据库表。

### 选一个短链路阅读

建议从查询设备开始，先读下列文件中的相关函数：

1. 网关 api.go（`dushu2.0/platform/internal/gateway/httpapi/api.go`）：找到设备查询路由，确认请求被交给哪个处理函数或总线主题。
2. 设备入口 bus.go（`dushu2.0/platform/internal/device/iface/bus.go`）：确认消息入口如何调用应用服务。
3. 应用服务 service.go（`dushu2.0/platform/internal/device/app/service.go`）：读 `Get`，看查询与 DTO 转换。
4. 领域模型 device.go（`dushu2.0/platform/internal/device/domain/device.go`）：读设备模型与仓储接口。
5. 仓储实现 postgres.go（`dushu2.0/platform/internal/device/infra/postgres.go`）：看 SQL 查询如何实现仓储接口。
6. 启动入口 main.go（`dushu2.0/platform/cmd/device-service/main.go`）：回头看仓储、服务与入口怎么组装。

文件位置用于引导阅读，随着项目维护可能变化；在编辑器里按符号或路由搜索当前位置。读业务源码的目标不是逐行背下来，而是能用自己的话解释“这个请求从哪里进来，跨过什么边界，谁拥有状态，失败怎么回去”。

### 给每个 import 贴职责标签

读到某个服务的导入时，尝试写一个小注释表：`context` 负责生命周期，`contract` 是跨服务数据，`infra` 是具体依赖实现，`app` 是用例，`svc` 是启动支持。这个练习能把十几个包收束成三四种职责。

如果一个包名看不懂，先跳到它导出的类型或构造函数，而不是立刻把整个包从头到尾读完。尤其是大型 Bot 服务，业务量和运行时约束远多于一个入门 HTTP 服务；先拿较短链路建立语言感觉，再阅读复杂状态与并发逻辑。

### 学习示例和正式项目的区别

配套待办事项服务为了演示完整链路，可以用内存存储和简单 HTTP 路由。它只在本机练习，重启会丢数据。正式平台有多客户、权限、设备控制权、消息总线、持久任务等约束，不能把演示里的省略直接迁移到正式业务代码。第二册会把两者的对应关系讲清楚，第四册会说明实际平台的登录与代理入口。

## 常见误类比速查

| 容易这样想 | 应该怎样修正 |
| --- | --- |
| Go 没有 Spring，所以没有项目结构 | 语言不强制唯一目录模板，职责分层仍然需要明确 |
| import 一多，等于依赖一大堆框架 | 先分标准库、第三方、本项目，import 不等于运行时组装 |
| 一个目录有十个文件，就有十个模块 | 文件、包、module、可执行程序是不同层级 |
| `New` 会像框架生命周期一样自动调用 | 它通常是普通函数，必须有明确调用者 |
| Go 的 struct 就是 Java class 换个名字 | 值复制、方法集、嵌入与继承规则均不同 |
| Java 是引用传递，Go 是值传递 | Java 也按值传参，引用值与调用者变量要区分 |
| `b := a` 一定互不影响 | 要看值内部是否引用同一数组、map 或其他对象 |
| 切片是一个可变长度数组本体 | 切片描述底层数组的窗口，append 可能改变底层共享关系 |
| nil 都可以直接写入 | nil map 写入会失败，nil 切片可以 append |
| `err != nil` 很啰嗦，可以用 panic 统一 | 预期业务失败应明确传播，并在适当边界转换 |
| 设置 Context 超时就能杀死任何工作 | 下游必须实际响应取消，超时是协作机制 |
| goroutine 越多，性能一定越好 | 仍然受 CPU、内存、连接池和外部配额限制 |
| Python 的 async 会自动加速同步代码 | 阻塞操作仍可能卡住事件循环 |
| Python 所有实现都受同一种 GIL 限制 | 需要结合 CPython 构建、版本、运行设置与扩展讨论 |
| Go 返回的 `false` 与没传字段都一样 | 更新契约必须明确区分缺失、空值和具体值 |
| TypeScript 类型写对了，后端数据就一定正确 | 类型不会替代运行时边界检查与接口联调 |
| 编译通过就能证明线上服务生效 | 构建、启动、部署与实际请求验证是不同步骤 |

## 一周学习安排

这个安排按每天可投入一到两小时设计，可以按自己的时间拉长。关键不是赶天数，而是每天完成一个可观察的动作。

| 时间 | 学习内容 | 当天能做出的结果 |
| --- | --- | --- |
| 第一天 | module、package、import、入口、构建 | 自己解释一个导入路径，运行 Hello 并生成二进制 |
| 第二天 | struct、方法、接口、指针与切片 | 预测值复制与共享示例的输出，写一个 Repository 实现 |
| 第三天 | error、defer、Context | 为查询补充错误上下文，理解一次请求的取消路径 |
| 第四天 | 第二册完整 Go 服务 | 启动练习服务，用 curl 完成查询、创建、修改与删除 |
| 第五天 | 第三册 Vue 或 React 其中一个 | 把接口数据展示成列表，处理 loading、空态与错误 |
| 第六天 | 第四册联调 | 在浏览器 Network 中核对代理、请求体、响应与状态码 |
| 第七天 | 回到设备查询链路 | 画出当前项目的一次只读请求，并解释各层职责 |

可以先以当前项目使用的 React 为主线，Vue 用来对照理解响应式与模板表达。后端语言也同样，先把 Go 的一个完整请求做透，再补 Python 的环境与异步，避免一天里同时建立三套运行习惯。

当你能在不依赖聊天记录的情况下，进入指定目录、选择正确工具链、启动服务、用请求复现问题、定位处理函数、解释数据库实现由谁注入，就已经具备了继续参与 Go 业务开发的基础。

## 练习与参考答案

### 练习一 判断导入路径

`go.mod` 是 `module example.com/acme/orders`，类型定义在 `internal/payment/model.go`，包名是 `payment`。另一个包应该导入哪个路径？必须先把代码发布到网络吗？

答案：路径通常是 `example.com/acme/orders/internal/payment`。在同一个本地 module 中解析这个包，不要求先发布到网络。能否从另一个 module 导入，还受 `internal` 可见性等规则限制。

### 练习二 判断结构体复制

```go
type Item struct {
    Count int
}

a := Item{Count: 1}
b := a
b.Count = 2
```

`a.Count` 是多少？如果 `b := &a` 又是多少？

答案：第一种为 `1`，复制了结构体值。第二种为 `2`，`b` 是指向同一结构体的指针，修改字段会反映到 `a`。

### 练习三 判断切片共享

```go
a := []int{1, 2}
b := a
b[0] = 9
```

`a[0]` 是多少？怎样让后续元素修改互不影响？

答案：为 `9`。可以创建新切片并 `copy` 元素。这里元素是整数，逐元素复制就足够；元素是指针或带引用部分的复杂结构时，需要再确认更深层是否仍共享。

### 练习四 nil map 与 nil 切片

```go
var a []int
var b map[string]int
```

哪个能 `append`？哪个需要 `make` 后才能写键？

答案：`a = append(a, 1)` 可以；`b["x"] = 1` 前需要初始化 map，例如 `b = make(map[string]int)`。`b["x"]` 的读取与写入是两回事。

### 练习五 这个接口由谁实现

```go
type Completer interface {
    Complete()
}

type Task struct{}

func (t *Task) Complete() {}
```

`Task{}` 与 `&Task{}` 哪个能赋给 `Completer`？

答案：`&Task{}` 能。方法定义在 `*Task` 的方法集上；不要把某些调用时自动取地址的便利规则等同于接口赋值规则。

### 练习六 为什么不用字符串判断错误

下层返回 `ErrNotFound`，上层通过 `fmt.Errorf("读取任务: %w", err)` 包装后，为什么 `err.Error() == "未找到"` 不可靠？

答案：展示文本增加了上下文，但错误身份仍可通过错误链保留。用 `errors.Is(err, ErrNotFound)` 判断分类，用错误消息提供阅读线索，把程序分支和可变化文案分开。

### 练习七 PATCH false 怎么保留

请求既允许 `{}`，也允许 `{"done": false}`。Go 请求结构体用 `Done bool` 能否完整区分？

答案：不能。可以用 `*bool` 区分具体值与未给具体值；如果还必须区分缺失与显式 `null`，要再使用存在性检查或明确三态表示。最终返回 400 还是忽略 null，应由契约定义。

### 练习八 为什么页面取消了查询还在跑

浏览器请求结束后，应用服务用 `context.Background()` 调数据库；数据库调用没有使用原请求上下文。仅在 HTTP 层设置超时能保证查询停止吗？

答案：不能。取消需要沿实际调用链传播并由下游响应。还需区分“浏览器不再等待”“服务端停止计算”“数据库实际终止查询”，它们不是同一个观察结果。

### 练习九 Python 的默认参数

```python
def add(value: int, items: list[int] = []) -> list[int]:
    items.append(value)
    return items
```

连续调用 `add(1)` 与 `add(2)` 为什么可能共享列表？

答案：默认参数对象在函数定义时创建，后续使用默认值的调用会复用它。常见改法是默认值用 `None`，函数内再创建新列表。规则见 [Python 函数默认参数说明](https://docs.python.org/3/tutorial/controlflow.html#default-argument-values)。

```python
def add(value: int, items: list[int] | None = None) -> list[int]:
    if items is None:
        items = []
    items.append(value)
    return items
```

### 练习十 用自己的话解释启动流程

依次说清：谁读取配置，谁创建仓储，Service 依赖哪个接口，谁注册路由，哪个调用开始监听，Ctrl+C 后由谁退出。然后去第二册找到这些位置，再回到项目的 `cmd/device-service/main.go` 找对应职责。

参考答案不是固定的函数名字。能把“配置与组装”“入站处理”“业务规则”“数据实现”“生命周期”逐项定位，并顺着一次请求证明自己的解释，就达到了练习目的。

## 官方资料入口

按遇到的问题查阅，不需要按列表从头读完。基础概念可从 Tour 开始，工程和标准库行为查对应专题；Effective Go 对核心习惯仍有帮助，但它自己明确说明没有覆盖现代模块与泛型等后续变化，因此不应独自承担现代工程入门。

| 问题 | 官方入口 |
| --- | --- |
| Go 基础语法与交互式练习 | [A Tour of Go](https://go.dev/tour/list) |
| Go 方法与接收者 | [Methods](https://go.dev/tour/methods) |
| Go 隐式接口与设计背景 | [Go FAQ](https://go.dev/doc/faq#interfaces_and_types) |
| Go 依赖管理 | [Managing dependencies](https://go.dev/doc/modules/managing-dependencies) |
| Go 代码习惯与历史背景 | [Effective Go](https://go.dev/doc/effective_go) |
| Go 清理资源与异常展开 | [Defer Panic and Recover](https://go.dev/blog/defer-panic-and-recover) |
| Go 上下文 | [context](https://pkg.go.dev/context) |
| Go JSON 编解码 | [encoding/json](https://pkg.go.dev/encoding/json) |
| Go 测试 | [testing](https://pkg.go.dev/testing) |
| Java 21 虚拟线程 | [Oracle Virtual Threads](https://docs.oracle.com/en/java/javase/21/core/virtual-threads.html) |
| Java Thread API | [Java SE 21 Thread](https://docs.oracle.com/en/java/javase/21/docs/api/java.base/java/lang/Thread.html) |
| Python 函数与默认参数 | [More Control Flow Tools](https://docs.python.org/3/tutorial/controlflow.html) |
| Python 类与对象共享 | [Classes](https://docs.python.org/3/tutorial/classes.html) |
| Python 虚拟环境 | [Virtual Environments and Packages](https://docs.python.org/3/tutorial/venv.html) |
| Python asyncio 任务与线程 | [Coroutines and tasks](https://docs.python.org/3.14/library/asyncio-task.html) |
| Python 无 GIL 构建边界 | [Python support for free threading](https://docs.python.org/3/howto/free-threading-python.html) |
