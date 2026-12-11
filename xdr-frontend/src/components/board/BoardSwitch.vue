<template>
  <div class="board-switch">
    <button
      v-for="v in views"
      :key="v.path"
      :class="['bs-btn', { on: active === v.path }]"
      @click="go(v.path)"
    >
      {{ v.label }}
    </button>
  </div>
</template>

<script setup lang="ts">
import { computed } from 'vue'
import { useRoute, useRouter } from 'vue-router'

const route = useRoute()
const router = useRouter()

const views = [
  { path: '/board/manage', label: '管理视图' },
  { path: '/board/ops', label: '运营视图' },
  { path: '/insight', label: '智能问答' },
]

const active = computed(() => views.find((v) => route.path.startsWith(v.path))?.path ?? '')

function go(path: string) {
  if (path !== route.path) router.push(path)
}
</script>

<style scoped>
.board-switch {
  display: inline-flex;
  padding: 3px;
  gap: 2px;
  background: #f1f5f9;
  border: 1px solid #e2e8f0;
  border-radius: 10px;
}

.bs-btn {
  border: 0;
  background: transparent;
  padding: 6px 14px;
  font-size: 13px;
  font-weight: 500;
  color: var(--text-muted);
  border-radius: 8px;
  cursor: pointer;
  transition: all 0.18s ease;
  font-family: inherit;
}

.bs-btn:hover {
  color: var(--text-primary);
}

.bs-btn.on {
  background: #fff;
  color: var(--primary-color);
  box-shadow: 0 1px 3px rgba(15, 23, 42, 0.08);
}
</style>
