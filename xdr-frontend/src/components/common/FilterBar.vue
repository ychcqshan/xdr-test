<template>
  <div class="filter-bar">
    <!--
      两行结构，按"先用搜索、再收窄、最后提交"的操作顺序分段：
        第 1 行：搜索框 —— 最常用的一条路径，因此可以独占一行占到 420px；
        第 2 行：级别 + 状态 + 时间 + 更多条件 + 查询 —— 收窄条件与提交动作放在一起。

      为什么不把 5 个元素硬塞进一行：1074px 容器里，
      级别(202) + 状态(202) + 时间(338) + 动作(206) = 948，留给搜索框只剩 24px，
      比占位文字还窄，会把"标题/描述/终端/IP"压成省略号 ——
      硬挤一行会让最该宽的控件变最窄，这比多一行更糟。

      查询按钮为什么不跟搜索框同排：它提交的是全部条件（含第 2 行），
      跟在搜索框后面会被理解成"只搜关键词"；而且中间隔着 258px 空白，
      视觉上和它要提交的那排条件断开了。放在条件行末尾才符合"填完条件→提交"的顺序。
    -->
    <div class="filter-row filter-row-search">
      <div v-if="keywordField" class="filter-cell cell-keyword">
        <!--
          标签用字段自己的名字，不统一写成"搜索"。
          基线页的搜索框实际是「终端 ID 或尾号」，标成"搜索"会让人不知道能搜什么；
          资产页是「资产身份」、合规页是「检查项」，各自都有含义。
          标签列固定 62px 装得下 5 个字（12px 字号），不会撑破对齐。
        -->
        <span class="filter-label" :title="keywordField.label">{{ keywordField.label }}</span>
        <el-input
          v-model="model[keywordField.key]"
          :placeholder="keywordField.placeholder || '搜索'"
          clearable
          :class="['filter-control', 'filter-keyword']"
          @keyup.enter="emitSearch"
        >
          <template #prefix>
            <el-icon class="search-prefix"><Search /></el-icon>
          </template>
        </el-input>
      </div>

      <!-- 查询紧跟搜索框：下拉本身"选中即查"，这个按钮主要服务关键词与时间的手动提交 -->
      <div class="filter-cell cell-actions">
        <el-button type="primary" class="elite-button btn-search" @click="emitSearch">
          查询
        </el-button>
      </div>
    </div>

    <div class="filter-row filter-row-conditions">
      <div
        v-for="f in primaryRest"
        :key="f.key"
        :class="['filter-cell', f.type === 'datetimerange' ? 'cell-time' : 'cell-select']"
      >
        <span class="filter-label">{{ f.label }}</span>

        <el-date-picker
          v-if="f.type === 'datetimerange'"
          v-model="timeModel[f.key]"
          type="datetimerange"
          range-separator="至"
          start-placeholder="开始"
          end-placeholder="结束"
          format="MM-DD HH:mm"
          value-format="YYYY-MM-DDTHH:mm:ss"
          :shortcuts="timeShortcuts"
          class="filter-control filter-date"
          @change="f.immediate !== false && emitSearch()"
        />

        <el-select
          v-else
          v-model="model[f.key]"
          :placeholder="f.placeholder || '全部'"
          :clearable="f.clearable !== false"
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
      </div>

      <!--
        「更多条件」贴容器右沿。
        第 1 行的查询按钮、次级行的"重置全部"都在 1339 这条右沿上，
        这一行若紧跟时间控件停在 1225，三行右沿就会错开，整个查询区看起来是歪的。
      -->
      <div v-if="hasSecondary" class="filter-cell cell-more">
        <el-button
          class="elite-button secondary btn-more"
          :aria-expanded="String(expanded)"
          aria-controls="filter-secondary"
          @click="expanded = !expanded"
        >
          <span class="more-text">更多条件</span>
          <span v-if="!expanded && secondaryActiveCount > 0" class="more-badge">{{ secondaryActiveCount }}</span>
          <el-icon :class="['more-arrow', expanded ? 'is-open' : '']"><ArrowDown /></el-icon>
        </el-button>
      </div>
    </div>

    <!--
      次级条件行：默认收起。
      展开是一个高度过渡而不是 v-if 硬切，否则条件出现时整个列表会向下跳一段（UX-018 布局抖动）。
      用 grid-template-rows 0fr→1fr 做过渡，不需要提前知道内容高度。
    -->
    <div
      v-if="hasSecondary"
      id="filter-secondary"
      :class="['filter-secondary', expanded ? 'is-open' : '']"
    >
      <div class="filter-secondary-inner">
        <div class="filter-row filter-row-secondary">
          <div
            v-for="f in secondaryFields"
            :key="f.key"
            :class="['filter-cell', f.type === 'datetimerange' ? 'cell-time' : (f.type === 'select' ? 'cell-select' : 'cell-input')]"
          >
            <span class="filter-label">{{ f.label }}</span>

            <el-date-picker
              v-if="f.type === 'datetimerange'"
              v-model="timeModel[f.key]"
              type="datetimerange"
              range-separator="至"
              start-placeholder="开始"
              end-placeholder="结束"
              format="MM-DD HH:mm"
              value-format="YYYY-MM-DDTHH:mm:ss"
              :shortcuts="timeShortcuts"
              class="filter-control filter-date"
              @change="f.immediate !== false && emitSearch()"
            />

            <el-select
              v-else-if="f.type === 'select'"
              v-model="model[f.key]"
              :placeholder="f.placeholder || '全部'"
              :clearable="f.clearable !== false"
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

            <el-input
              v-else
              v-model="model[f.key]"
              :placeholder="f.placeholder || ''"
              :clearable="f.clearable !== false"
              class="filter-control"
              @keyup.enter="emitSearch"
            />
          </div>

          <div class="filter-cell cell-reset">
            <el-button class="elite-button secondary" @click="emitReset">重置全部</el-button>
          </div>
        </div>
      </div>
    </div>

    <!--
      已选条件回显：必须常驻，即使那些条件正收在「更多条件」里。
      反例：用户设了「责任人=张三」，收起次级行后只看到 397 条结果，
      会以为筛选坏了——因为生效条件在视觉上消失了。所以 chips 不受折叠影响。
      每个 chip 带 ×，点掉就等于清空该条件并立刻重查。
    -->
    <div v-if="chips.length" class="active-filters">
      <span class="active-label">当前条件</span>
      <button
        v-for="c in chips"
        :key="c.key"
        type="button"
        class="active-chip"
        :title="`清除条件：${c.label}`"
        @click="clearChip(c.key)"
      >
        <span class="chip-text">{{ c.label }}</span>
        <el-icon class="chip-x"><Close /></el-icon>
      </button>
      <button v-if="chips.length > 1" type="button" class="chip-clear-all" @click="emitReset">
        全部清空
      </button>
    </div>
  </div>
</template>

<script setup lang="ts">
/**
 * 列表查询条（统一组件）。
 *
 * <h3>为什么抽成组件而不是每页各写一遍</h3>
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
 *
 * <h3>为什么"折叠不折叠"是推断出来而不是每页配置</h3>
 * 本组件被 8 个页面共用，字段数从 3 到 8 不等。若一律折叠，
 * 只有 3 个条件的页面（合规、策略、用户）变成"1 个搜索框 + 展开看 2 个"，
 * 用户每次都要多点一次才能看到本来一眼能看完的东西，这是帮倒忙。
 * 所以规则是：字段数 >= 5 才折叠；<= 4 全部平铺。
 * 主行内容也按同一套规则推导：搜索框 + 前两个下拉 + 时间范围。
 *
 * <h3>哪些字段进主行</h3>
 * 1. 第一个 input（关键词类）—— 永远是最高频入口，放最左且最宽；
 * 2. 前两个 select —— 枚举筛选是运营扫读时的第一道闸；
 * 3. datetimerange（若有）—— 时间窗是安全运营最常用的维度之一。
 * 其余进次级行。这条规则在告警页推出的正好是「关键词 + 级别 + 处理状态 + 发现时间」。
 */
import { computed, ref, watch } from 'vue'
import { Search, ArrowDown, Close } from '@element-plus/icons-vue'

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
  /**
   * 强制指定这一项是否进主行。
   * 不传则按推导规则；传 true 保证在主行，传 false 保证收进次级行。
   */
  primary?: boolean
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

/** 少于这个字段数就不值得折叠 */
const FOLD_THRESHOLD = 5

/**
 * 搜索框字段：第一个非枚举、非时间范围的字段。
 *
 * 各页叫法不同（关键词 / 资产身份 / 检查项 / 策略·对象 / 账号·姓名），
 * 基线页更特殊——它没有 keyword 字段，唯一的文本输入是「终端 ID 或尾号」，
 * 于是 agentId 就成为搜索框。这是对的：那个框本来就是这页最主要的检索入口。
 */
const keywordField = computed(() => props.fields.find((f) => f.type !== 'select' && f.type !== 'datetimerange'))

/**
 * 主行判定。
 *
 * <h3>为什么按"声明顺序取前 3 个"而不是"前两个下拉 + 时间"</h3>
 * 最初按类型推导（搜索框 + 前两个 select + 时间范围），结果在基线页出了洋相：
 * 它的字段顺序是 终端 / 所属单位 / 责任人 / 合规状态 / 快照时间，
 * 按类型推导把「终端」甩进次级行、只留「合规状态 + 快照时间」在主行 ——
 * 而"哪台机器的基线"恰恰是基线页最高频的筛选维度。
 *
 * 改成按声明顺序后，"先声明 = 更重要"成为页面自己的显式契约，
 * 组件不再替页面猜哪个字段高频。各页只需把最常用的条件写在前面。
 * 页面仍可用 primary: true/false 强制覆盖。
 */
const PRIMARY_MAX = 3

const primaryKeys = computed<string[]>(() => {
  const out: string[] = []
  const kw = keywordField.value

  // 按声明顺序取前 PRIMARY_MAX 个"非搜索框"字段进主行
  for (const f of props.fields) {
    if (out.length >= PRIMARY_MAX) break
    if (f.key === kw?.key) continue
    out.push(f.key)
  }

  // 页面的显式覆盖优先
  for (const f of props.fields) {
    if (f.primary === true && !out.includes(f.key)) out.push(f.key)
    if (f.primary === false) {
      const i = out.indexOf(f.key)
      if (i >= 0) out.splice(i, 1)
    }
  }
  return out
})

/** 字段太少就全平铺：折叠只会让人多点一次 */
const folding = computed(() => props.fields.length >= FOLD_THRESHOLD)

const primaryRest = computed(() => {
  if (!folding.value) {
    return props.fields.filter((f) => f.key !== keywordField.value?.key)
  }
  return props.fields.filter((f) => f.key !== keywordField.value?.key && primaryKeys.value.includes(f.key))
})

const secondaryFields = computed(() => {
  if (!folding.value) return []
  return props.fields.filter((f) => f.key !== keywordField.value?.key && !primaryKeys.value.includes(f.key))
})

const hasSecondary = computed(() => secondaryFields.value.length > 0)

/** 次级行里当前生效的条件个数，用于按钮上的角标 */
const secondaryActiveCount = computed(() => {
  let n = 0
  for (const f of secondaryFields.value) {
    if (f.type === 'datetimerange') {
      const r = (props.timeValue || {})[f.key]
      if (r && r.length === 2) n++
    } else {
      const v = props.modelValue?.[f.key]
      if (v !== undefined && v !== null && v !== '') n++
    }
  }
  return n
})

/**
 * 展开状态：默认收起。
 * 但已有次级条件生效时必须自动展开——否则用户刷新页面回来，
 * 看到结果被过滤了却找不到是被哪个条件过滤的。
 *
 * <p>这个 watch 必须声明在 secondaryActiveCount 之后：
 * immediate 会立刻执行回调，若此刻 computed 还在暂时性死区里，
 * 抛的是 ReferenceError（Cannot access before initialization），
 * vue-tsc 与 vite build 都不会报，只有运行时白屏。
 */
const expanded = ref(false)

watch(
  () => secondaryActiveCount.value,
  (n) => {
    if (n > 0) expanded.value = true
  },
  { immediate: true },
)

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
  return String(s).replace('T', ' ').slice(5, 16)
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
/*
  ── 间距与尺寸刻度 ─────────────────────────────────────────────
  全部落在这几个值上，不在模板里散写任意数字（UX-031 统一刻度 / UX-071 令牌单一来源）：
    行间距 12  单元格间距 8  标签与控件 8
    控件高 34  （与 el-button default 同高，两行各自都能对齐成一条线）
  这些值用 CSS 变量定义在 .filter-bar 上，深色模式或后续调密度只改这里。
*/
.filter-bar {
  --fb-gap-x: 8px;
  --fb-gap-y: 12px;
  --fb-ctl-h: 34px;
  --fb-radius: 10px;
  display: flex;
  flex-direction: column;
  gap: var(--fb-gap-y);
  margin-top: 20px;
}

.filter-row {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: var(--fb-gap-y) var(--fb-gap-x);
}

/* 两行之间只留 12px，不要叠出两条 24px 的缝 */
.filter-row + .filter-row {
  margin-top: 0;
}

.filter-row-search {
  gap: var(--fb-gap-x);
}

.filter-row-conditions {
  gap: var(--fb-gap-x);
}

/* 单元格：标签与控件是一个整体，横向排列 */
.filter-cell {
  display: flex;
  align-items: center;
  gap: 8px;
  min-width: 0;
}

/*
  标签固定宽度 + 右对齐。
  改造前标签宽 47/60/73 三种、宽度随文字长短变化，导致同一行里控件左沿参差。
  固定后所有控件从同一条竖线开始，扫读时眼睛不需要重新对位。

  68px 的来历：实测本套产品里最长的标签是「受影响终端」= 60px（12px 字号），
  留 8px 余量。再窄就会把 5 个字的标签压成省略号，再宽则每行白白损失宽度。
*/
.filter-label {
  flex: 0 0 auto;
  width: 68px;
  text-align: right;
  font-size: 12px;
  line-height: 1;
  color: var(--text-muted);
  white-space: nowrap;
  overflow: hidden;
  text-overflow: ellipsis;
}

/* 控件统一高度：只有高度一致，主行才成其为"一条线" */
.filter-control {
  --el-input-height: var(--fb-ctl-h);
}

.filter-control :deep(.el-input__wrapper),
.filter-control :deep(.el-select__wrapper) {
  min-height: var(--fb-ctl-h);
  height: var(--fb-ctl-h);
  background: var(--bg-pale);
  border-radius: var(--fb-radius);
  /*
    这里原本是 box-shadow: none !important。
    用 !important 去压 Element 的 focus 内阴影，会把键盘聚焦时的可视焦点框一起干掉
    （UX-005 每个可聚焦元素必须有可见焦点指示），而且破坏令牌单一来源（UX-071）。
    改为只覆盖默认态阴影，聚焦态交还给 Element 的 focus-visible 样式。
  */
  box-shadow: 0 0 0 1px transparent;
  transition: box-shadow 160ms ease, background-color 160ms ease;
}

.filter-control :deep(.el-input__wrapper:hover),
.filter-control :deep(.el-select__wrapper:hover) {
  background: var(--surface);
  box-shadow: 0 0 0 1px var(--card-border);
}

.filter-control :deep(.el-input__wrapper.is-focus),
.filter-control :deep(.el-select__wrapper.is-focused) {
  background: var(--surface);
  box-shadow: 0 0 0 2px var(--tone-indigo-soft), 0 0 0 1px var(--tone-indigo);
}

/*
  搜索框：独占首行，占据容器全部宽度。
  不设 max-width —— 设了之后右半边会留出一片空白，
  与下面那行（铺到容器右沿）对不齐，看起来像"上面那行没做完"。
*/
.cell-keyword {
  flex: 1 1 260px;
  min-width: 0;
  max-width: none;
}

.cell-keyword .filter-control {
  width: 100%;
}

.search-prefix {
  color: var(--text-muted);
  font-size: 14px;
}

/* 下拉给固定宽度：不同页面的枚举项长度接近，固定宽度让第二行的节奏稳定 */
.cell-select {
  flex: 0 0 auto;
}

.cell-select :deep(.el-select) {
  width: 132px;
}

.cell-input {
  flex: 0 0 auto;
}

.cell-input :deep(.el-input) {
  width: 148px;
}

/*
  时间范围：Element 的 datetimerange 内部有 min-width，写在 .filter-date 上的
  width 会被它顶回 420。必须两边都压：外层显式宽度 + 内层 range wrapper 的 min-width:0。
  主行预算：搜索 (62+8+300) + 级别 (62+8+132) + 状态 (62+8+132) + 时间 (62+8+248) + 按钮 84
          = 370 + 202 + 202 + 318 + 84 = 1176 > 1074 容器，
  所以搜索框用 flex 收缩吃掉差额（它是最能牺牲的那一个），时间固定不缩。
*/
.cell-time {
  flex: 0 0 auto;
}

/*
  时间范围：Element 的 datetimerange 宽度不来自 width，而是来自 CSS 变量：
      .el-date-editor--datetimerange { --el-date-editor-width: var(--el-date-editor-datetimerange-width) }
  它的实际宽度规则是 .el-date-editor { width: var(--el-date-editor-width) }。

  这里踩了四个坑，全部记下来避免下次重犯：
  1) 宽度不是 width 属性，是 --el-date-editor-width 变量。只写 width 无效（量出来仍 400px）。
  2) 它**自己**就带着 .el-range-editor.el-input__wrapper 两个类，
     写成 `.filter-date :deep(.el-range-editor)` 是后代选择器，永远匹配不到自己。
  3) 这个元素上没有 data-v-* 属性 —— Element 的 date-picker 透传根元素时把 scoped 属性丢了。
     所以任何依赖 scoped 的写法（包括 :deep 加在本元素上）都不会命中，
     必须用 :global() 绕开 scoped 编译。
  4) 内部两个 input 各有宽度，压完外层还要压内层，否则日期被裁成 "2026-12-2…"。
*/
:global(.filter-bar .filter-date.el-date-editor) {
  --el-date-editor-width: 340px;
  flex: 0 0 340px;
}

:global(.filter-bar .filter-date .el-range-input) {
  width: 118px;
  min-width: 0;
  font-size: 12px;
}

:global(.filter-bar .filter-date .el-range-separator) {
  padding: 0 2px;
  flex: 0 0 auto;
}

:global(.filter-bar .filter-date .el-input__prefix),
:global(.filter-bar .filter-date .el-input__suffix) {
  flex: 0 0 auto;
}

:global(.filter-bar .filter-date.el-range-editor) {
  min-height: var(--fb-ctl-h);
  height: var(--fb-ctl-h);
  background: var(--bg-pale);
  border-radius: var(--fb-radius);
  box-shadow: 0 0 0 1px transparent;
}

:global(.filter-bar .filter-date.el-range-editor:hover) {
  background: var(--surface);
  box-shadow: 0 0 0 1px var(--card-border);
}

.filter-date :deep(.el-range-editor.el-input__wrapper),
.filter-date :deep(.el-input__wrapper) {
  min-height: var(--fb-ctl-h);
  height: var(--fb-ctl-h);
  background: var(--bg-pale);
  border-radius: var(--fb-radius);
  box-shadow: 0 0 0 1px transparent;
}

.filter-date :deep(.el-input__prefix),
.filter-date :deep(.el-input__suffix) {
  flex: 0 0 auto;
}

.filter-date :deep(.el-range-separator) {
  color: var(--text-muted);
  padding: 0 4px;
}

.filter-date :deep(.el-range-input) {
  font-size: 12.5px;
}

/*
  右侧动作组：不推到容器最右端。
  改造前是 margin-left:auto，于是「发现时间」占 420 后剩下 378px 全成了按钮前的空白，
  按钮孤零零悬在右边，与它要提交的那排条件在视觉上断了联系。
  这里改成紧跟条件（gap 由父级 flex 提供），按钮与最后一个条件保持同一个 8px 节奏。
*/
.cell-actions {
  flex: 0 0 auto;
  gap: 8px;
}

.btn-search {
  min-width: 72px;
}

.btn-more {
  position: relative;
  font-weight: 500;
}

.more-text {
  margin-right: 2px;
}

/* 次级条件还有生效项时，在按钮上带个数字，收起也知道"里面还有东西" */
.more-badge {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  min-width: 16px;
  height: 16px;
  padding: 0 4px;
  margin: 0 2px;
  border-radius: 8px;
  background: var(--tone-indigo);
  color: #fff;
  font-size: 10px;
  line-height: 1;
  font-variant-numeric: tabular-nums;
}

.more-arrow {
  font-size: 12px;
  transition: transform 220ms cubic-bezier(0.25, 0.1, 0.25, 1);
}

.more-arrow.is-open {
  transform: rotate(180deg);
}

/*
  展开/收起用 grid-template-rows 0fr → 1fr 过渡。
  比 max-height 猜一个大数更准（内容多少都不会露半行），
  比 v-if 硬切更稳（不会让下面的列表突然上跳）。
*/
.filter-secondary {
  display: grid;
  grid-template-rows: 0fr;
  transition: grid-template-rows 260ms cubic-bezier(0.25, 0.1, 0.25, 1),
              opacity 200ms ease;
  opacity: 0;
}

.filter-secondary.is-open {
  grid-template-rows: 1fr;
  opacity: 1;
}

.filter-secondary-inner {
  overflow: hidden;
  min-height: 0;
}

.filter-row-secondary {
  padding-top: var(--fb-gap-y);
}

/* 三行右沿统一贴容器右边（1339），查询区因此是一个右对齐的完整矩形 */
.cell-reset,
.cell-more {
  margin-left: auto;
}

/* 生效条件回显 */
.active-filters {
  display: flex;
  align-items: center;
  gap: 8px;
  flex-wrap: wrap;
  margin-top: 12px;
  padding-top: 12px;
  border-top: 1px dashed var(--card-border);
}

.active-label {
  font-size: 12px;
  color: var(--text-muted);
  white-space: nowrap;
}

/*
  chip 用 button 而不是 el-tag：它必须可聚焦、可回车触发、有明确的 × 语义。
  el-tag 的 closable × 只是一个 span，键盘走不到，读屏器也只念标签文字不念"可清除"。
*/
.active-chip {
  display: inline-flex;
  align-items: center;
  gap: 4px;
  height: 24px;
  padding: 0 4px 0 8px;
  border: 1px solid var(--tone-amber);
  border-radius: 8px;
  background: var(--tone-amber-soft);
  color: var(--tone-amber);
  font-size: 11.5px;
  line-height: 1;
  cursor: pointer;
  transition: background-color 140ms ease, border-color 140ms ease;
}

.active-chip:hover {
  background: var(--tone-amber);
  color: #fff;
}

.active-chip:focus-visible {
  outline: 2px solid var(--tone-indigo);
  outline-offset: 2px;
}

.chip-x {
  font-size: 11px;
  opacity: 0.75;
}

.chip-clear-all {
  border: 0;
  background: none;
  padding: 0 2px;
  font-size: 11.5px;
  color: var(--text-muted);
  cursor: pointer;
  text-decoration: underline;
  text-underline-offset: 2px;
}

.chip-clear-all:hover {
  color: var(--tone-red);
}

.chip-clear-all:focus-visible {
  outline: 2px solid var(--tone-indigo);
  outline-offset: 2px;
  border-radius: 4px;
}

/*
  窄屏：容器宽度在这套页面里从 895 到 1090 不等（侧栏收起/展开、不同页的 padding 都不同），
  所以不能用固定的断点猜。让搜索框先缩、时间范围跟着缩，实在放不下才换行。
*/
@media (max-width: 1360px) {
  .cell-keyword {
    flex: 1 1 200px;
    max-width: none;
  }

  .filter-date {
    width: 260px;
  }
}

@media (max-width: 1100px) {
  .filter-date {
    width: 230px;
  }

  .cell-select :deep(.el-select) {
    width: 120px;
  }
}

/* 尊重系统"减少动效"设置 */
@media (prefers-reduced-motion: reduce) {
  .filter-secondary,
  .more-arrow,
  .filter-control :deep(.el-input__wrapper),
  .filter-control :deep(.el-select__wrapper) {
    transition: none;
  }
}
</style>
