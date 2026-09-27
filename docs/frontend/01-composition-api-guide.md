# Vue3 Composition API vs Options API

## 一、两种 API 风格对比

### 1.1 Options API（Vue 2 传统风格）

```vue
<script>
export default {
  data() {
    return {
      count: 0,
      user: { name: '' }
    }
  },
  computed: {
    doubleCount() {
      return this.count * 2
    }
  },
  methods: {
    increment() {
      this.count++
    }
  },
  mounted() {
    console.log(this.count)
  }
}
</script>
```

**特点：**
- 选项分散在 `data`、`computed`、`methods`、`mounted` 等不同选项中
- 同一个功能的代码被拆分到不同选项里（关注点分离）
- `this` 指向组件实例，需要理解 Vue 的响应式系统

### 1.2 Composition API（Vue 3 推荐风格）

```vue
<script setup>
import { ref, computed, onMounted } from 'vue'

// 状态
const count = ref(0)
const user = ref({ name: '' })

// 计算属性
const doubleCount = computed(() => count.value * 2)

// 方法
function increment() {
  count.value++
}

// 生命周期
onMounted(() => {
  console.log(count.value)
})
</script>
```

**特点：**
- 相关代码组织在一起（逻辑聚合）
- 无 `this`，直接使用变量
- 更好的 TypeScript 类型推导
- 更容易复用逻辑（Composable 函数）

---

## 二、为什么选择 Composition API？

### 2.1 逻辑聚合 vs 选项分散

```
Options API（一个功能被拆散）：
┌─────────────────────────────────────┐
│ data: count, user, orders, loading  │
│ computed: total, fullName, isAdmin  │
│ methods: increment, fetchUser, ...  │
│ watch: count, userId                │
│ lifecycle: mounted, updated         │
└─────────────────────────────────────┘
→ 找到"用户相关"的代码需要跳 5 个地方

Composition API（一个功能在一起）：
┌─────────────────────────────────────┐
│ // 用户相关逻辑                      │
│ const user = ref(...)               │
│ const fullName = computed(...)      │
│ function fetchUser() { ... }        │
│ watch(userId, ...)                  │
│                                     │
│ // 订单相关逻辑（完全独立）           │
│ const orders = ref(...)             │
│ const total = computed(...)         │
│ function fetchOrders() { ... }      │
└─────────────────────────────────────┘
→ "用户相关"代码都在一起，可整体提取为 useUser.js
```

### 2.2 逻辑复用：Composable 函数

```javascript
// useCount.js - 可复用的计数逻辑
import { ref, computed } from 'vue'

export function useCount(initial = 0) {
  const count = ref(initial)
  const double = computed(() => count.value * 2)

  function increment() {
    count.value++
  }

  function decrement() {
    count.value--
  }

  return { count, double, increment, decrement }
}
```

```vue
<!-- 组件 A 使用 -->
<script setup>
import { useCount } from './useCount'
const { count, double, increment } = useCount(10)
</script>

<!-- 组件 B 使用 -->
<script setup>
import { useCount } from './useCount'
const { count, double, increment } = useCount(0)
</script>
```

**对比 Options API 的复用方式：**
- Mixin：命名冲突、来源不透明、难以调试 ❌
- Composable：命名清晰、来源明确、可组合 ✅

---

## 三、Pinia 状态管理：Composition API 风格

### 3.1 定义 Store（本项目的写法）

```javascript
import { defineStore } from 'pinia'
import { ref, computed } from 'vue'

export const useUserStore = defineStore('user', () => {
  // ====== State ======
  const token = ref(localStorage.getItem('token') || '')
  const userInfo = ref(null)

  // ====== Getters ======
  const isLoggedIn = computed(() => !!token.value)
  const isAdmin = computed(() => userInfo.value?.role === 'admin')

  // ====== Actions ======
  async function doLogin(credentials) {
    const data = await login(credentials)
    token.value = data.accessToken
    userInfo.value = data.userInfo
    localStorage.setItem('token', data.accessToken)
  }

  function logout() {
    token.value = ''
    userInfo.value = null
    localStorage.removeItem('token')
  }

  return { token, userInfo, isLoggedIn, isAdmin, doLogin, logout }
})
```

### 3.2 使用 Store

```vue
<script setup>
import { useUserStore } from '@/stores/user'

const userStore = useUserStore()

// 直接解构会失去响应性（Pinia 的 ref 需要 .value）
// ❌ 错误：const { isLoggedIn } = userStore

// ✅ 正确：在模板中直接使用
// <template>
//   <span v-if="userStore.isLoggedIn">已登录</span>
// </template>

// ✅ 正确：使用 storeToRefs 保持响应性
import { storeToRefs } from 'pinia'
const { token, userInfo } = storeToRefs(userStore)
// 现在 token 和 userInfo 是响应式 ref
</script>
```

---

## 四、Axios 封装：Composition API 思路

```javascript
// utils/request.js
import axios from 'axios'
import { useUserStore } from '@/stores/user'

const request = axios.create({
  baseURL: '/api',
  timeout: 30000
})

// 请求拦截器
request.interceptors.request.use(config => {
  const userStore = useUserStore()
  if (userStore.token) {
    config.headers.Authorization = `Bearer ${userStore.token}`
  }
  return config
})

// 响应拦截器
request.interceptors.response.use(
  response => response.data.data,
  error => {
    if (error.response?.status === 401) {
      const userStore = useUserStore()
      userStore.logout()
      window.location.href = '/login'
    }
    return Promise.reject(error)
  }
)

export default request
```

**设计要点：**
- 拦截器中直接访问 Pinia store（ Composition API 的灵活性）
- 响应拦截器统一处理 401（自动跳转登录）
- 返回 `response.data.data`（直接拿到业务数据）
