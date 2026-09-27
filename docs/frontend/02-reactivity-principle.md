# ref/reactive 响应式原理

## 一、为什么要响应式？

```html
<template>
  <div>{{ count }}</div>
  <button @click="count++">+1</button>
</template>
```

**问题：** 点击按钮后，页面上的数字为什么不自动更新？

**答案：** JavaScript 的变量赋值不会自动触发 DOM 更新。Vue 的响应式系统就是解决这个问题的——**数据变化自动更新视图**。

---

## 二、ref：单一值的响应式包装

### 2.1 基本用法

```javascript
import { ref } from 'vue'

const count = ref(0)

console.log(count)       // RefImpl { ... }
console.log(count.value) // 0

count.value++            // 修改值
// 页面自动更新！
```

### 2.2 原理图解

```
┌─────────────┐     .value      ┌─────────────┐     触发      ┌─────────────┐
│   ref(0)    │ ──────────────▶ │  Proxy 对象  │ ──────────▶ │  依赖收集器   │
│             │                 │  (响应式包装) │             │ (Dep / subs) │
└─────────────┘                 └─────────────┘             └──────┬──────┘
     ▲                                                              │
     │                                                              ▼
     │                                                       ┌─────────────┐
     │         视图更新 ◀────────────────────────────────────│  通知所有依赖  │
     │                                                       │  (副作用函数)  │
     │                                                       └─────────────┘
     │                                                              │
     └──────────────────────────────────────────────────────────────┘
                              读取 .value 时建立依赖关系
```

### 2.3 为什么需要 .value？

```javascript
// JavaScript 的限制：基础类型（number/string/boolean）无法被拦截
let a = 0
a = 1           // 这个赋值操作，JS 引擎无法"拦截"到

// Vue 的解决方案：包装成对象
const count = { value: 0 }
// 使用 Proxy 代理这个对象，拦截 .value 的读取和修改
```

**ref 的本质：** 把一个值包装成 `{ value: xxx }` 的对象，然后用 Proxy 拦截 `value` 属性的读写。

---

## 三、reactive：对象的响应式代理

### 3.1 基本用法

```javascript
import { reactive } from 'vue'

const user = reactive({
  name: '张三',
  age: 25,
  address: { city: '北京' }
})

user.name = '李四'      // 修改属性，页面自动更新
user.address.city = '上海'  // 深层对象也响应！
```

### 3.2 原理图解

```
原始对象：{ name: '张三', age: 25 }
    │
    ▼
┌─────────────────────────────────────┐
│            Proxy 代理                │
│  ┌─────────────────────────────┐    │
│  │  get(target, 'name')        │────┼──▶ 收集依赖（哪个组件用了 name）
│  │  set(target, 'name', '李四') │────┼──▶ 触发更新（通知所有依赖）
│  └─────────────────────────────┘    │
└─────────────────────────────────────┘
    │
    ▼
响应式对象：Proxy { name: '张三', age: 25 }
```

### 3.3 ref vs reactive 对比

| 特性 | ref | reactive |
|------|-----|----------|
| **数据类型** | 任意（基础类型、对象、数组） | 只能是对象/数组 |
| **访问方式** | `.value` | 直接访问属性 |
| **深层响应** | 自动（对象属性修改也触发） | 自动（Proxy 天然支持） |
| **替换整个对象** | `user.value = newObj` ✅ | 不能替换整个对象 ❌ |
| **解构** | 保持响应式（需用 `toRefs`） | 丢失响应式 |
| **使用场景** | 单一值、需要替换整个对象时 | 复杂对象、表单数据 |

### 3.4 代码示例对比

```javascript
// ======== ref（推荐大多数场景）========
const count = ref(0)
const user = ref({ name: '张三' })

// 修改基础类型
count.value++

// 修改对象属性（不需要 .value）
user.value.name = '李四'

// 替换整个对象
user.value = { name: '王五' }

// ======== reactive（仅限复杂对象）========
const form = reactive({
  username: '',
  password: '',
  remember: false
})

// 直接访问属性
form.username = 'admin'

// ❌ 不能替换整个对象（会失去响应性）
form = { username: 'root' }  // 报错！

// ✅ 可以修改所有属性
Object.assign(form, { username: 'root', password: '123' })
```

---

## 四、响应式系统的底层原理

### 4.1 Vue 3 使用 Proxy（Vue 2 使用 Object.defineProperty）

```javascript
// Vue 2 的局限：Object.defineProperty
const obj = {}
Object.defineProperty(obj, 'name', {
  get() { /* 收集依赖 */ },
  set(val) { /* 触发更新 */ }
})
// 问题1：只能劫持已存在的属性，新增属性不响应
// 问题2：无法监听数组索引和 length 变化

// Vue 3 的改进：Proxy
const proxy = new Proxy(obj, {
  get(target, key) { /* 收集依赖 */ },
  set(target, key, val) { /* 触发更新 */ }
})
// 优势1：新增属性自动响应
// 优势2：数组操作自动响应
// 优势3：Map/Set/WeakMap/WeakSet 支持
```

### 4.2 依赖收集与触发

```
组件渲染
    │
    ▼
访问 count.value ──▶ Proxy.get() ──▶ 收集依赖
    │                                    │
    │                                    ▼
    │                             当前活跃的 effect
    │                            （即组件的渲染函数）
    │                                    │
    │◀───────────────────────────────────┘
    │  建立关联：count → [渲染函数1, 渲染函数2]
    │
count.value++ ──▶ Proxy.set() ──▶ 查找 count 的依赖列表
    │                                    │
    │                                    ▼
    │◀────────────────────────── 依次执行所有依赖
    │                             （重新渲染组件）
```

---

## 五、本项目的响应式实践

### 5.1 状态管理中的 ref

```javascript
// stores/reservation.js
export const useReservationStore = defineStore('reservation', () => {
  // 基础类型用 ref
  const countdownSeconds = ref(0)

  // 对象用 ref（方便替换）或 reactive
  const selectedSession = ref(null)
  const stockCache = ref({})  // ref 包裹对象也可以深层响应

  // computed 自动追踪依赖
  const isCountingDown = computed(() => countdownSeconds.value > 0)

  function startCountdown(seconds) {
    countdownSeconds.value = seconds  // 修改触发视图更新
    // ...
  }
})
```

### 5.2 组件中的响应式

```vue
<script setup>
import { ref, computed, watch } from 'vue'

// 页面状态
const sessions = ref([])           // 列表数据
const loading = ref(false)         // 加载状态
const pageNum = ref(1)             // 当前页

// 计算属性（自动缓存）
const filteredSessions = computed(() => {
  // 只有 sessions 或 searchKeyword 变化时才重新计算
  return sessions.value.filter(s => s.title.includes(searchKeyword.value))
})

// 监听变化
watch(pageNum, () => {
  loadSessions()  // 页码变化自动加载
})

async function loadSessions() {
  loading.value = true            // 触发 loading 状态更新
  const res = await getSessionList({ page: pageNum.value })
  sessions.value = res.list       // 触发列表更新
  loading.value = false
}
</script>
```

### 5.3 常见陷阱

```javascript
// ❌ 陷阱1：解构 reactive 对象丢失响应性
const state = reactive({ count: 0 })
const { count } = state  // count 是普通变量，不响应！

// ✅ 解决：使用 toRefs
import { toRefs } from 'vue'
const { count } = toRefs(state)  // count 是 ref，保持响应

// ❌ 陷阱2：直接替换数组元素不触发更新（Vue 2 问题，Vue 3 已修复）
const arr = ref([1, 2, 3])
arr.value[0] = 10  // Vue 3 ✅ 正常触发更新

// ❌ 陷阱3：给 reactive 对象新增属性（Vue 2 问题，Vue 3 已修复）
const obj = reactive({ a: 1 })
obj.b = 2  // Vue 3 ✅ 正常触发更新
```
