<template>
  <div class="llm-page">
    <div class="page-header">
      <div class="ph-left">
        <h2 class="elite-title">大模型配置</h2>
        <p class="subtitle">
          模型只接管「措辞层」：意图识别、取数、结论、依据与动作仍由确定性代码产出。
          模型不可用时自动回退规则回答，不会因为接口波动导致问答不可用。
        </p>
      </div>
      <div class="ph-right">
        <span class="state-chip" :class="stateTone">
          <i class="dot"></i>{{ stateText }}
        </span>
      </div>
    </div>

    <div class="llm-grid">
      <!-- 左：表单 -->
      <el-card class="elite-card main-card" shadow="never" v-loading="loading">
        <div class="card-head">
          <div>
            <div class="card-title">接口配置</div>
            <div class="card-sub">兼容 OpenAI 协议的 /chat/completions；地址填根地址或完整端点都能识别</div>
          </div>
          <el-switch v-model="form.enabled" inline-prompt active-text="启用" inactive-text="关闭" />
        </div>

        <div class="field">
          <label>接口地址</label>
          <el-input
            v-model="form.baseUrl"
            placeholder="https://api.deepseek.com/v1"
            clearable
            @input="onAddrInput"
          />
          <div class="hint">
            <template v-if="previewEndpoint">
              实际调用：<code>{{ previewEndpoint }}</code>
            </template>
            <template v-else>填到域名或 /v1 均可，系统会自动补齐 /chat/completions</template>
          </div>
          <div class="presets">
            <button v-for="p in PRESETS" :key="p.name" class="preset" @click="applyPreset(p)">
              {{ p.name }}
            </button>
          </div>
        </div>

        <div class="row-2">
          <div class="field">
            <label>模型名</label>
            <el-input v-model="form.model" placeholder="deepseek-chat" clearable />
          </div>
          <div class="field">
            <label>API Key</label>
            <el-input
              v-model="form.apiKey"
              type="password"
              show-password
              :placeholder="cfg?.hasApiKey ? `已保存 ${cfg.apiKeyMasked}，留空表示不修改` : '粘贴服务商提供的密钥'"
            />
            <div class="hint">
              密钥只写入服务端数据库，读取接口只返回掩码；页面上看不到明文
            </div>
          </div>
        </div>

        <div class="field">
          <label>模型参与方式</label>
          <el-radio-group v-model="form.scope" class="scope-group">
            <el-radio-button value="wording">只润色措辞</el-radio-button>
            <el-radio-button value="analysis">只追加研判</el-radio-button>
            <el-radio-button value="full">润色 + 研判</el-radio-button>
          </el-radio-group>
          <div class="scope-desc">{{ scopeDesc }}</div>
        </div>

        <el-collapse class="adv">
          <el-collapse-item title="高级参数（一般不用改）" name="adv">
            <div class="adv-grid">
              <div class="field">
                <label>温度 {{ form.temperature.toFixed(2) }}</label>
                <el-slider v-model="form.temperature" :min="0" :max="1" :step="0.05" />
                <div class="hint">越低越稳定；写报告建议 0.2–0.4，超过 0.7 容易自由发挥</div>
              </div>
              <div class="field">
                <label>最大输出 Token</label>
                <el-input-number v-model="form.maxTokens" :min="128" :max="4000" :step="100" controls-position="right" />
              </div>
              <div class="field">
                <label>单次超时（毫秒）</label>
                <el-input-number v-model="form.timeoutMs" :min="3000" :max="40000" :step="1000" controls-position="right" />
                <div class="hint">超过该时间直接回退规则原文，不阻塞问答</div>
              </div>
            </div>
          </el-collapse-item>
        </el-collapse>

        <div class="actions">
          <el-button :loading="testing" @click="doTest">
            <el-icon class="mr-1"><Connection /></el-icon>测试连接
          </el-button>
          <el-button type="primary" :loading="saving" @click="doSave">
            <el-icon class="mr-1"><Check /></el-icon>保存配置
          </el-button>
          <el-button v-if="cfg?.enabled" text type="danger" @click="quickDisable">临时关闭模型</el-button>
        </div>

        <div v-if="testResult" class="test-result" :class="testResult.ok ? 'ok' : 'fail'">
          <div class="tr-head">
            <el-icon><component :is="testResult.ok ? CircleCheck : CircleClose" /></el-icon>
            <span>{{ testResult.ok ? '连通正常' : '连通失败' }}</span>
            <span class="tr-ms">{{ testResult.ms }} ms</span>
          </div>
          <div class="tr-body">{{ testResult.ok ? '实际调用：' + testResult.endpoint : testResult.message }}</div>
          <div v-if="testResult.reply" class="tr-reply">模型回复：{{ testResult.reply }}</div>
        </div>

        <div v-if="cfg" class="last-test">
          最近一次测试：
          <template v-if="cfg.lastTestAt">
            <span :class="cfg.lastTestOk ? 'ok' : 'fail'">{{ cfg.lastTestOk ? '通过' : '失败' }}</span>
            · {{ cfg.lastTestAt }} · {{ cfg.lastTestMsg }}
          </template>
          <template v-else>尚未测试</template>
          <span class="src">配置来源：{{ cfg.source === 'db' ? '页面保存（数据库）' : '环境变量 / 配置文件' }}</span>
        </div>
      </el-card>

      <!-- 右：说明 -->
      <div class="side">
        <el-card class="elite-card side-card" shadow="never">
          <div class="side-title">分层边界</div>
          <ul class="facts">
            <li><b>事实层</b>：资产、告警、基线、合规数据全部来自现网只读查询，模型接触不到数据源</li>
            <li><b>结论层</b>：结论一句话、置信度、依据条目、可执行动作由规则引擎产出，模型不改</li>
            <li><b>措辞层</b>：模型只把已装配好的底稿改写得更通顺，或补一段研判</li>
          </ul>
          <div class="side-note">所以模型再怎么说，也不会让「未发现失陷」变成「已失陷」，更不会凭空多出数字。</div>
        </el-card>

        <el-card class="elite-card side-card" shadow="never">
          <div class="side-title">三道守卫</div>
          <ul class="facts">
            <li><b>数字守卫</b>：改写后出现底稿里没有的数字 → 整段回退</li>
            <li><b>结构守卫</b>：丢掉「关键发现」「依据」「管理口径」等小节 → 回退</li>
            <li><b>篇幅守卫</b>：过短（疑似漏内容）或过长（疑似自由发挥）→ 回退</li>
          </ul>
          <div class="side-note">回退不是静默的：回答的「执行过程」里会多一步红色的「模型措辞未生效」，写明是超时、鉴权还是守卫拦下。</div>
        </el-card>

        <el-card class="elite-card side-card tip" shadow="never">
          <div class="side-title">选型建议</div>
          <ul class="facts">
            <li>先跑「只润色措辞」，确认口径稳定后再开「润色 + 研判」</li>
            <li>研讨报类问题用长上下文模型；值班问答用响应快的轻量模型</li>
            <li>接口地址走内网出口时，注意服务端所在网络的出网策略与证书信任</li>
          </ul>
        </el-card>
      </div>
    </div>
  </div>
</template>

<script setup lang="ts">
import { computed, onMounted, reactive, ref } from 'vue'
import { notify } from '@/components/feedback/toastStore'
import { CircleCheck, CircleClose } from '@element-plus/icons-vue'
import { getLlmConfig, saveLlmConfig, testLlm, type LlmConfigView, type LlmTestResult } from '@/api/llm'

interface Preset {
  name: string
  baseUrl: string
  model: string
}

/** 常见服务商只是"快填"，不改变调用协议 —— 全部走 OpenAI 兼容端点 */
const PRESETS: Preset[] = [
  { name: 'DeepSeek', baseUrl: 'https://api.deepseek.com/v1', model: 'deepseek-chat' },
  { name: '通义千问', baseUrl: 'https://dashscope.aliyuncs.com/compatible-mode/v1', model: 'qwen-plus' },
  { name: '智谱 GLM', baseUrl: 'https://open.bigmodel.cn/api/paas/v4', model: 'glm-4-flash' },
  { name: 'Kimi', baseUrl: 'https://api.moonshot.cn/v1', model: 'moonshot-v1-8k' },
  { name: 'OpenAI', baseUrl: 'https://api.openai.com/v1', model: 'gpt-4o-mini' },
  { name: '本地 Ollama', baseUrl: 'http://127.0.0.1:11434/v1', model: 'qwen2.5:7b' },
]

const loading = ref(false)
const saving = ref(false)
const testing = ref(false)
const cfg = ref<LlmConfigView | null>(null)
const testResult = ref<LlmTestResult | null>(null)
const previewEndpoint = ref('')

const form = reactive({
  enabled: false,
  baseUrl: '',
  model: '',
  apiKey: '',
  scope: 'wording',
  temperature: 0.3,
  maxTokens: 900,
  timeoutMs: 15000,
})

const stateText = computed(() => {
  if (!cfg.value) return '未加载'
  if (!cfg.value.enabled) return cfg.value.configured ? '已关闭（可随时启用）' : '未配置'
  if (!cfg.value.ready) return '已启用但配置不全'
  return '已启用 · 模型参与回答'
})

const stateTone = computed(() => {
  if (!cfg.value) return 'gray'
  if (cfg.value.enabled && cfg.value.ready) return 'green'
  if (!cfg.value.configured) return 'amber'
  return 'gray'
})

const scopeDesc = computed(() => {
  const map: Record<string, string> = {
    wording:
      '模型改写整段正文：句子更短、先说结论后说依据；结论、依据条目、动作与数字保持不变。演示口径最稳，建议先用这一档。',
    analysis:
      '原文完全不动，只在末尾追加一节「模型研判」，用三条以内说明归因与优先动作；适合已经在用规则回答、只想多一点分析视角的场景。',
    full: '改写正文并在末尾追加「模型研判」。信息量最大，但模型参与度也最高，建议先跑通「只润色」再切过来。',
  }
  return map[form.scope] || ''
})

onMounted(load)

async function load() {
  loading.value = true
  try {
    const data = await getLlmConfig()
    cfg.value = data
    form.enabled = data.enabled
    form.baseUrl = data.baseUrl
    form.model = data.model
    form.scope = data.scope || 'wording'
    form.temperature = Number(data.temperature ?? 0.3)
    form.maxTokens = data.maxTokens ?? 900
    form.timeoutMs = data.timeoutMs ?? 15000
    form.apiKey = ''
    previewEndpoint.value = data.endpoint
  } catch {
    // 拦截器已提示
  } finally {
    loading.value = false
  }
}

/** 本地预览拼接结果，避免"我填了 /v1 却被拼成 /v1/v1"这类疑问 */
function onAddrInput() {
  const raw = form.baseUrl.trim().replace(/\/+$/, '')
  if (!raw) {
    previewEndpoint.value = ''
    return
  }
  if (raw.endsWith('/chat/completions')) previewEndpoint.value = raw
  else if (/\/v\d+[a-z]*$/.test(raw)) previewEndpoint.value = raw + '/chat/completions'
  else previewEndpoint.value = raw + '/v1/chat/completions'
}

function applyPreset(p: Preset) {
  form.baseUrl = p.baseUrl
  form.model = p.model
  onAddrInput()
}

async function doTest() {
  if (!form.baseUrl.trim()) {
    notify.warning('请先填接口地址')
    return
  }
  if (!form.apiKey.trim() && !cfg.value?.hasApiKey) {
    notify.warning('请先填 API Key')
    return
  }
  testing.value = true
  testResult.value = null
  try {
    const payload: Record<string, any> = {
      baseUrl: form.baseUrl.trim(),
      model: form.model.trim(),
      timeoutMs: form.timeoutMs,
    }
    if (form.apiKey.trim()) payload.apiKey = form.apiKey.trim()
    testResult.value = await testLlm(payload)
    if (testResult.value.ok) notify.success('连通正常', undefined, 'llm-test')
  } catch {
    // 拦截器已提示
  } finally {
    testing.value = false
    await refreshQuiet()
  }
}

async function doSave() {
  if (form.enabled && (!form.baseUrl.trim() || !form.model.trim())) {
    notify.warning('启用前请填完整地址与模型名')
    return
  }
  if (form.enabled && !form.apiKey.trim() && !cfg.value?.hasApiKey) {
    notify.warning('启用前请填 API Key')
    return
  }
  saving.value = true
  try {
    const payload: Record<string, any> = {
      enabled: form.enabled,
      baseUrl: form.baseUrl.trim(),
      model: form.model.trim(),
      scope: form.scope,
      temperature: form.temperature,
      maxTokens: form.maxTokens,
      timeoutMs: form.timeoutMs,
    }
    if (form.apiKey.trim()) payload.apiKey = form.apiKey.trim()
    const data = await saveLlmConfig(payload)
    cfg.value = data
    form.apiKey = ''
    notify.success(data.enabled ? '已保存并生效' : '已保存', data.enabled ? '问答将按新配置调用模型' : '模型当前为关闭状态')
  } catch {
    // 拦截器已提示
  } finally {
    saving.value = false
  }
}

async function quickDisable() {
  saving.value = true
  try {
    cfg.value = await saveLlmConfig({ enabled: false })
    form.enabled = false
    notify.success('已关闭模型', '问答回到规则模式')
  } finally {
    saving.value = false
  }
}

async function refreshQuiet() {
  try {
    cfg.value = await getLlmConfig()
  } catch {
    /* 静默：测试结果已经给过反馈 */
  }
}
</script>

<style scoped>
.llm-page {
  padding: 4px 2px 24px;
}

.page-header {
  display: flex;
  align-items: flex-start;
  justify-content: space-between;
  gap: 16px;
  margin-bottom: 18px;
}

.elite-title {
  font-size: 22px;
  font-weight: 700;
  color: var(--text-primary);
  margin: 0 0 6px;
  letter-spacing: -0.2px;
}

.subtitle {
  margin: 0;
  max-width: 760px;
  font-size: 13px;
  line-height: 1.7;
  color: var(--text-muted);
}

.state-chip {
  display: inline-flex;
  align-items: center;
  gap: 6px;
  padding: 6px 12px;
  border-radius: 999px;
  font-size: 12px;
  font-weight: 600;
  white-space: nowrap;
  background: rgba(100, 116, 139, 0.08);
  color: var(--text-muted);
}

.state-chip .dot {
  width: 6px;
  height: 6px;
  border-radius: 50%;
  background: currentColor;
}

.state-chip.green {
  background: rgba(16, 185, 129, 0.12);
  color: #047857;
}

.state-chip.amber {
  background: rgba(245, 158, 11, 0.14);
  color: #b45309;
}

.llm-grid {
  display: grid;
  grid-template-columns: minmax(0, 1.75fr) minmax(0, 1fr);
  gap: 16px;
  align-items: start;
}

@media (max-width: 1180px) {
  .llm-grid {
    grid-template-columns: minmax(0, 1fr);
  }
}

.main-card {
  border-radius: 16px;
  border: 1px solid var(--card-border);
}

.card-head {
  display: flex;
  align-items: flex-start;
  justify-content: space-between;
  gap: 12px;
  padding-bottom: 14px;
  border-bottom: 1px solid rgba(226, 232, 240, 0.7);
  margin-bottom: 16px;
}

.card-title {
  font-size: 15px;
  font-weight: 700;
  color: var(--text-primary);
}

.card-sub {
  margin-top: 4px;
  font-size: 12px;
  color: var(--text-muted);
}

.field {
  margin-bottom: 16px;
}

.field > label {
  display: block;
  font-size: 12px;
  font-weight: 600;
  color: var(--text-secondary);
  margin-bottom: 6px;
}

.hint {
  margin-top: 6px;
  font-size: 11.5px;
  color: var(--text-light);
  line-height: 1.6;
}

.hint code {
  font-family: var(--font-mono, ui-monospace, monospace);
  background: rgba(79, 70, 229, 0.07);
  color: var(--primary-color);
  padding: 1px 6px;
  border-radius: 4px;
  font-size: 11px;
  word-break: break-all;
}

.presets {
  display: flex;
  flex-wrap: wrap;
  gap: 8px;
  margin-top: 10px;
}

.preset {
  border: 1px dashed rgba(148, 163, 184, 0.55);
  background: transparent;
  color: var(--text-muted);
  font-size: 12px;
  padding: 4px 10px;
  border-radius: 999px;
  cursor: pointer;
  transition: all 0.18s ease;
}

.preset:hover {
  border-color: var(--primary-color);
  color: var(--primary-color);
  background: rgba(79, 70, 229, 0.05);
}

.row-2 {
  display: grid;
  grid-template-columns: minmax(0, 1fr) minmax(0, 1.2fr);
  gap: 16px;
}

@media (max-width: 760px) {
  .row-2 {
    grid-template-columns: minmax(0, 1fr);
  }
}

.scope-group {
  display: flex;
  flex-wrap: wrap;
}

.scope-desc {
  margin-top: 8px;
  font-size: 12px;
  line-height: 1.7;
  color: var(--text-muted);
  background: rgba(248, 250, 252, 0.9);
  border-left: 2px solid var(--primary-color);
  padding: 8px 12px;
  border-radius: 0 8px 8px 0;
}

.adv {
  margin-bottom: 8px;
  border-top: 1px solid rgba(226, 232, 240, 0.7);
}

.adv-grid {
  display: grid;
  grid-template-columns: minmax(0, 1.4fr) minmax(0, 1fr) minmax(0, 1fr);
  gap: 18px;
}

@media (max-width: 900px) {
  .adv-grid {
    grid-template-columns: minmax(0, 1fr);
  }
}

.actions {
  display: flex;
  align-items: center;
  gap: 10px;
  padding-top: 14px;
  border-top: 1px solid rgba(226, 232, 240, 0.7);
}

.test-result {
  margin-top: 14px;
  border-radius: 10px;
  padding: 12px 14px;
  font-size: 12.5px;
  line-height: 1.7;
}

.test-result.ok {
  background: rgba(16, 185, 129, 0.08);
  border: 1px solid rgba(16, 185, 129, 0.25);
  color: #065f46;
}

.test-result.fail {
  background: rgba(239, 68, 68, 0.06);
  border: 1px solid rgba(239, 68, 68, 0.25);
  color: #991b1b;
}

.tr-head {
  display: flex;
  align-items: center;
  gap: 6px;
  font-weight: 700;
}

.tr-ms {
  margin-left: auto;
  font-weight: 500;
  opacity: 0.75;
}

.tr-body {
  margin-top: 4px;
  word-break: break-word;
}

.tr-reply {
  margin-top: 4px;
  opacity: 0.8;
}

.last-test {
  margin-top: 12px;
  font-size: 11.5px;
  color: var(--text-light);
  line-height: 1.8;
}

.last-test .ok {
  color: #047857;
  font-weight: 600;
}

.last-test .fail {
  color: #b91c1c;
  font-weight: 600;
}

.last-test .src {
  margin-left: 10px;
}

.side {
  display: flex;
  flex-direction: column;
  gap: 14px;
}

.side-card {
  border-radius: 16px;
  border: 1px solid var(--card-border);
}

.side-title {
  font-size: 13px;
  font-weight: 700;
  color: var(--text-primary);
  margin-bottom: 10px;
}

.facts {
  margin: 0;
  padding-left: 16px;
  font-size: 12px;
  line-height: 1.75;
  color: var(--text-muted);
}

.facts li {
  margin-bottom: 8px;
}

.facts b {
  color: var(--text-secondary);
}

.side-note {
  margin-top: 10px;
  padding: 10px 12px;
  border-radius: 8px;
  background: rgba(79, 70, 229, 0.05);
  font-size: 11.5px;
  line-height: 1.7;
  color: var(--text-muted);
}

.side-card.tip .side-note,
.side-card.tip {
  background: transparent;
}
</style>
