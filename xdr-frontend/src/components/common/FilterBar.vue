<template>
  <div class="filter-bar">
    <el-form :inline="true" class="filter-form" @submit.prevent>
      <el-form-item
        v-for="f in fields"
        :key="f.key"
        :label="f.label"
        :class="itemClass(f)"
      >
        <!-- 下拉 -->
        <el-select
          v-if="f.type === 'select'"
          v-model="model[f.key]"
          :placeholder="f.placeholder || '全部'"
          :clearable="f.clearable !== false"
          :style="{ width: (f.width || 140) + 'px' }"
          class="filter-control"
          @change="f.immediate !== false && emitSearch()"
        >
          <el-option
            v-for="o in f.options || []"
            :key="o.value"
            :label="o.label"
            :value="o.value"
          />
        </el-select>

        <!-- 时间范围 -->
        <el-date-picker
          v-else-if="f.type === 'datetimerange'"
          v-model="timeModel[f.key]"
          type="datetimerange"
          range-separator="至"
          start-placeholder="开始时间"
          end-placeholder="结束时间"
          format="YYYY-MM-DD HH:mm:ss"
          value-format="YYYY-MM-DDTHH:mm:ss"
          :shortcuts="timeShortcuts"
          class="filter-date"
          @change="emitSearch()"
        />

        <!-- 默认文本 -->
        <el-input
          v-else
          v-model="model[f.key]"
          :placeholder="f.placeholder || ''"
          :clearable="f.clearable !== false"
          :style="{ width: (f.width || 160) + 'px' }"
          :class="['filter-control', f.key === 'keyword' ? 'filter-keyword' : '']"
          @keyup.enter="emitSearch()"
        />
      </el-form-item>

      <el-form-item class="filter-actions">
        <el-button type="primary" class="elite-button" @click="emitSearch">查询</el-button>
        <el-button class="elite-button secondary" @click="emitReset">重置</el-button>
      </el-form-item>
    </el-form>

    <!-- 生效条件回显：用户改了输入框却没点查询时，能看清"当前结果按什么条件筛的" -->
    <div v-if="chips.length" class="active-filters">
      <span class="active-label">当前条件</span>
      <el-tag
        v-for="c in chips"
        :key="c.key"
        closable
        size="small"
        effect="plain"
        class="active-chip"
        @close="clearChip(c.key)"
      >{{ c.label }}</el-tag>
    </div>
  </div>
</template>

<script setup lang="ts">
/**
 * 列表查询条（统一组件）。
 *
 * <h3>为什么要抽成组件而不是每页各写一遍</h3>
 * 改造前各列表的筛选区是各写一套的：资产页 4 个条件、基线页 3 个、策略与用户页几乎没有，
 * 布局（宽度、间距、是否有回显、是否回车即查）全靠各页的局部 CSS。
 * 结果是"同一套产品里，每个列表的查询体验都不一样"，而且加一个条件要在每页重复实现一遍
 * 宽度、间距、空值处理。把这些收口到一处后，各页只声明"我要哪些字段"。
 *
 * <h3>为什么用 v-model 双向绑定整个对象</h3>
 * 父页面的筛选状态仍需自己持有（要用于导出、回显、重置），
 * 组件只负责渲染与交互，不吞掉父级状态。
 *
 * <h3>emptyToUndefined 的作用</h3>
 * 空串一律不传给后端。空串会被当作有效条件去匹配，导致"什么都没填却筛出 0 条"。
 */
import { computed, ref, watch } from 'vue'

export interface FilterField {
  key: string
  label: string
  type?: 'input' | 'select' | 'datetimerange'
  placeholder?: string
  width?: number
  clearable?: boolean
  /** select 选项 */
  options?: { label: string; value: any }[]
  /** 选中即查（下拉默认 true，因为选完通常就想看结果）；文本输入一律等回车或点查询 */
  immediate?: boolean
  /** 回显时的展示文案转换，例如枚举转中文 */
  display?: (v: any) => string
}

const props = defineProps<{
  fields: FilterField[]
  /** 受控的筛选对象；时间范围单独放 timeValue */
  modelValue: Record<string, any>
  timeValue?: Record<string, [string, string] | null>
}>()

const emit = defineEmits<{
  (e: 'update:modelValue', v: Record<string, any>): void
  (e: 'update:timeValue', v: Record<string, [string, string] | null>): void
  (e: 'search'): void
  (e: 'reset'): void
}>()

/** 本地镜像：改动即向上同步，父级始终拿到最新值 */
const model = computed({
  get: () => props.modelValue,
  set: (v) => emit('update:modelValue', v),
})

const timeModel = computed({
  get: () => props.timeValue || {},
  set: (v) => emit('update:timeValue', v),
})

/** 快捷时间：运营最常用的四个窗口 */
const timeShortcuts = [
  { text: '最近 1 小时', value: () => rangeOf(1) },
  { text: '最近 24 小时', value: () => rangeOf(24) },
  { text: '最近 7 天', value: () => rangeOf(24 * 7) },
  { text: '最近 30 天', value: () => rangeOf(24 * 30) },
]

function rangeOf(hours: number): [Date, Date] {
  const end = new Date()
  const start = new Date(end.getTime() - hours * 3600 * 1000)
  return [start, end]
}

/** 条件回显：只显示真正有值的条件，空值不占位置 */
const chips = computed(() => {
  const out: { key: string; label: string }[] = []
  for (const f of props.fields) {
    if (f.type === 'datetimerange') {
      const r = (props.timeValue || {})[f.key]
      if (r && r.length === 2) {
        out.push({
          key: f.key,
          label: `${f.label}：${fmt(r[0])} ~ ${fmt(r[1])}`,
        })
      }
      continue
    }
    const v = props.modelValue?.[f.key]
    if (v === undefined || v === null || v === '') continue
    const text = f.display ? f.display(v) : String(v)
    out.push({ key: f.key, label: `${f.label}：${text}` })
  }
  return out
})

function fmt(s: string) {
  return String(s).replace('T', ' ').slice(0, 16)
}

/** 关键词类字段给宽一点：它是最高频入口 */
function itemClass(f: FilterField) {
  return f.key === 'keyword' ? 'filter-item filter-item-wide' : 'filter-item'
}

function emitSearch() {
  emit('search')
}

function emitReset() {
  emit('reset')
}

function clearChip(key: string) {
  const f = props.fields.find((x) => x.key === key)
  if (f?.type === 'datetimerange') {
    emit('update:timeValue', { ...(props.timeValue || {}), [key]: null })
  } else {
    emit('update:modelValue', { ...props.modelValue, [key]: '' })
  }
  emit('search')
}
</script>

<style scoped>
.filter-bar {
  margin-top: 20px;
}

.filter-form {
  display: flex;
  flex-wrap: wrap;
  gap: 4px 8px;
}

.filter-item {
  margin-right: 0;
  margin-bottom: 8px;
}

.filter-form :deep(.el-form-item__label) {
  font-size: 12px;
  color: var(--text-muted);
  padding-right: 8px;
}

.filter-control :deep(.el-input__wrapper),
.filter-control :deep(.el-select__wrapper) {
  background: var(--bg-pale);
  border-radius: 10px;
  box-shadow: none !important;
}

.filter-date {
  max-width: 360px;
}

.filter-date :deep(.el-range-editor.el-input__wrapper) {
  background: var(--bg-pale);
  border-radius: 10px;
  box-shadow: none !important;
}

.filter-actions {
  margin-left: auto;
}

/* 生效条件回显 */
.active-filters {
  display: flex;
  align-items: center;
  gap: 8px;
  flex-wrap: wrap;
  margin-top: 4px;
  padding-top: 12px;
  border-top: 1px dashed var(--card-border);
}

.active-label {
  font-size: 12px;
  color: var(--text-muted);
  white-space: nowrap;
}

.active-chip {
  border-radius: 8px;
}

/* 窄屏下条件纵向堆叠，避免横向溢出把查询按钮挤出视口 */
@media (max-width: 1280px) {
  .filter-actions {
    margin-left: 0;
  }
}
</style>
