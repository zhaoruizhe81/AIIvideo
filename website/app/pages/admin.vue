<script setup lang="ts">
import { Eye, EyeOff, LockKeyhole, LogOut } from 'lucide-vue-next'
import type { SourceItem } from '#shared/types'

useHead({ title: '资源管理', meta: [{ name: 'robots', content: 'noindex, nofollow' }] })

type Session = { authenticated: boolean, configured: boolean }
type Metadata = Pick<SourceItem, 'name' | 'category' | 'description'>
const headers = { 'x-aii-admin': '1' }
const session = ref<Session>()
const password = ref('')
const revealed = ref(false)
const sources = ref<SourceItem[]>()
const selectedId = ref('')
const selected = computed(() => sources.value?.find(item => item.id === selectedId.value))
const dirty = ref(false)
const progress = ref('')
const busy = computed(() => !!progress.value)
const error = ref('')
const notice = ref('')

watch(notice, (message, _, onCleanup) => {
  if (!message) return
  const timer = setTimeout(() => { notice.value = '' }, 6000)
  onCleanup(() => clearTimeout(timer))
})

function clearSession() {
  session.value = { authenticated: false, configured: true }
  sources.value = undefined
  selectedId.value = ''
  dirty.value = false
  password.value = ''
  revealed.value = false
}

function reportError(message: string) {
  notice.value = ''
  error.value = message
}

async function run(label: string, action: () => Promise<void>) {
  if (busy.value) return
  progress.value = label
  error.value = notice.value = ''
  try {
    await action()
  } catch (cause) {
    const e = cause as { statusCode?: number, data?: { message?: string } }
    if (e.statusCode === 401 && session.value?.authenticated) {
      clearSession()
      reportError('登录已过期，请重新登录。')
    } else {
      reportError(e.data?.message || '请求失败，请检查网络连接后重试。')
    }
  } finally {
    progress.value = ''
  }
}

async function loadSources() {
  sources.value = await $fetch<SourceItem[]>('/api/admin/sources')
  selectedId.value = sources.value[0]?.id ?? ''
}

function checkSession() {
  return run('正在检查登录状态…', async () => {
    session.value = await $fetch<Session>('/api/admin/session')
    if (session.value.authenticated) await loadSources()
  })
}

onMounted(checkSession)

function login() {
  return run('正在登录…', async () => {
    await $fetch('/api/admin/login', { method: 'POST', headers, body: { password: password.value } })
    password.value = ''
    revealed.value = false
    session.value = { configured: true, authenticated: true }
    await loadSources()
  })
}

function canDiscard() {
  return !dirty.value || window.confirm('资源信息尚未保存，确定放弃修改吗？')
}

function logout() {
  if (!canDiscard()) return
  return run('正在退出…', async () => {
    await $fetch('/api/admin/logout', { method: 'POST', headers, body: {} })
    clearSession()
    notice.value = '已退出登录。'
  })
}

function selectSource(id: string) {
  if (id === selectedId.value || !canDiscard()) return
  dirty.value = false
  error.value = notice.value = ''
  selectedId.value = id
}

function upload(file: File, id: string) {
  if (!canDiscard()) return
  return run(`正在上传 ${file.name}…`, async () => {
    const body = new FormData()
    body.append('file', file)
    if (id) body.append('id', id)
    const item = await $fetch<SourceItem>('/api/admin/upload', { method: 'POST', headers, body })
    sources.value = [item, ...(sources.value ?? []).filter(other => other.id !== item.id)]
    selectedId.value = item.id
    dirty.value = false
    notice.value = `「${item.name}」已上传为草稿。${item.publishedVersionId ? '原版本仍在线。' : '确认发布后才会公开。'}`
  })
}

function update(body: Metadata | { publishedVersionId: string | null }) {
  const source = selected.value
  if (!source) return
  const verb = 'publishedVersionId' in body ? (body.publishedVersionId ? '发布' : '下架') : '保存'
  return run(`正在${verb}…`, async () => {
    const item = await $fetch<SourceItem>(`/api/admin/sources/${encodeURIComponent(source.id)}`, {
      method: 'PATCH', headers, body,
    })
    sources.value = sources.value?.map(other => other.id === item.id ? item : other)
    const live = item.versions.find(v => v.id === item.publishedVersionId)
    notice.value = `「${item.name}」已${verb}${verb === '发布' && live ? `版本 ${live.version}` : ''}。`
  })
}
</script>

<template>
  <div class="source-admin">
    <div v-if="!session?.authenticated" class="admin-login admin-panel">
      <LockKeyhole class="login-icon" :size="28" aria-hidden="true" />
      <h1>管理员登录</h1>
      <template v-if="session">
        <p id="password-hint" class="admin-hint">
          <template v-if="session.configured">请使用服务器环境变量 <code>AII_ADMIN_PASSWORD</code> 中的密码登录。</template>
          <template v-else>请先将服务器环境变量 <code>AII_ADMIN_PASSWORD</code> 设为至少 16 位的密码，再重新检查。</template>
        </p>
        <form v-if="session.configured" @submit.prevent="login">
          <label for="admin-password">管理密码</label>
          <div class="password-field">
            <input id="admin-password" v-model="password" class="admin-input" :type="revealed ? 'text' : 'password'"
              autocomplete="current-password" aria-describedby="password-hint" required :disabled="busy">
            <button type="button" :aria-label="revealed ? '隐藏密码' : '显示密码'" @click="revealed = !revealed">
              <component :is="revealed ? EyeOff : Eye" :size="19" aria-hidden="true" />
            </button>
          </div>
          <button class="admin-btn primary" type="submit" :disabled="busy || !password">登录</button>
        </form>
      </template>
      <button v-if="!session?.configured && !busy && (session || error)" class="admin-btn" @click="checkSession">重新检查</button>
    </div>

    <template v-else>
      <header class="admin-header">
        <h1>资源管理</h1>
        <button class="admin-btn" :disabled="busy" @click="logout"><LogOut :size="16" aria-hidden="true" />退出登录</button>
      </header>
      <template v-if="sources">
        <AdminUploader :sources="sources" :busy="busy" @upload="upload" @invalid="reportError" />
        <p v-if="!sources.length" class="admin-hint empty-library">还没有资源。上传第一个源文件，即可预览并发布。</p>
        <div v-else class="admin-workspace">
          <section class="admin-panel source-picker" aria-label="选择资源">
            <h2>全部资源 <span>{{ sources.length }}</span></h2>
            <div class="source-list">
              <button v-for="item in sources" :key="item.id" :disabled="busy" :aria-pressed="item.id === selectedId" @click="selectSource(item.id)">
                <strong>{{ item.name }}</strong>
                <small :class="{ 'admin-live': item.publishedVersionId }">{{ item.publishedVersionId ? '已上线' : '未上线' }}</small>
              </button>
            </div>
          </section>
          <AdminSourceEditor v-if="selected" :key="selected.id" :source="selected" :busy="busy" @dirty="dirty = $event" @update="update" />
        </div>
      </template>
      <button v-else-if="!busy" class="admin-btn" @click="checkSession">重新加载资源</button>
    </template>

    <div class="admin-feedback" :class="{ floating: session?.authenticated }" aria-live="polite">
      <p v-if="error" role="alert">{{ error }}</p>
      <p v-else-if="progress || notice" role="status">{{ progress || notice }}</p>
      <button v-if="session?.authenticated && (error || notice)" @click="error = notice = ''">关闭</button>
    </div>
  </div>
</template>

<style>
.source-admin {
  --adm-line: #333b47;
  --adm-muted: #abb5c4;
  --adm-gold: #ffca45;
  color-scheme: dark;
  width: min(1120px, 92%);
  margin: 0 auto;
  padding: clamp(28px, 5vw, 64px) 0 108px;
  color: #f4f6f9;
  font-size: 15px;
  line-height: 1.55;
  overflow-wrap: anywhere;
}
.source-admin :is(h1, h2, h3, p) { margin: 0; }
.source-admin h1 { font-size: clamp(25px, 3vw, 32px); font-weight: 700; }
.source-admin h2 { font-size: 18px; font-weight: 650; }
.source-admin label { display: grid; gap: 7px; min-width: 0; font-size: 14px; font-weight: 550; }
.source-admin button { cursor: pointer; }
.source-admin :disabled { cursor: not-allowed; opacity: .56; }
.source-admin :focus-visible { outline: 2px solid var(--adm-gold); outline-offset: 3px; }
.source-admin .admin-hint { font-size: 14px; color: var(--adm-muted); line-height: 1.7; }
.source-admin .admin-panel { background: #151a21; border: 1px solid var(--adm-line); border-radius: 16px; padding: clamp(16px, 2.2vw, 26px); min-width: 0; }
.source-admin .admin-input {
  width: 100%; min-width: 0; min-height: 44px; border: 1px solid #47505d; border-radius: 9px;
  background: #0a0d12; padding: 9px 12px; font-size: 16px; color: inherit; font-weight: 400;
}
.source-admin .admin-btn {
  display: inline-flex; align-items: center; justify-content: center; gap: 8px;
  min-height: 44px; padding: 9px 15px; border-radius: 10px; font-size: 14px; font-weight: 600;
  border: 1px solid #48515f; background: #20262f; color: #f4f6f9;
}
.source-admin .admin-btn.primary { color: #191303; border-color: transparent; background: var(--adm-gold); }
.source-admin .admin-btn:enabled:hover { filter: brightness(1.13); }
.source-admin .admin-live { color: #75dfb9; }
</style>

<style scoped>
.admin-login { display: grid; gap: 16px; max-width: 430px; margin: 6vh auto 0; padding: clamp(22px, 4vw, 38px); }
.login-icon, code, .source-list [aria-pressed=true] strong { color: var(--adm-gold); }
.admin-login form { display: grid; gap: 10px; }
.password-field { position: relative; margin-bottom: 10px; }
.password-field input { padding-right: 48px; }
.password-field button { position: absolute; inset: 0 0 0 auto; display: grid; width: 44px; place-items: center; color: var(--adm-muted); }
.admin-header, .source-list button, .source-picker h2 { display: flex; justify-content: space-between; gap: 12px; align-items: center; }
.admin-header { margin-bottom: 24px; }
.admin-workspace { display: grid; grid-template-columns: minmax(215px, 26%) minmax(0, 1fr); gap: 20px; align-items: start; margin-top: 22px; }
.empty-library { text-align: center; padding-top: 45px; }
.source-picker { padding: 12px; }
.source-picker h2 { padding: 6px 10px 14px; }
.source-picker span, .source-list small:not(.admin-live) { color: var(--adm-muted); }
.source-list { display: grid; gap: 4px; max-height: 70vh; overflow-y: auto; padding: 4px; }
.source-list button { padding: 12px 10px; text-align: left; border-radius: 9px; }
.source-list button:hover { background: #202630; }
.source-list [aria-pressed=true] { background: #ffca4515; }
.source-list small { flex-shrink: 0; }
.admin-feedback { display: flex; align-items: center; justify-content: center; margin: 16px auto 0; gap: 16px; font-size: 14px; }
.admin-feedback [role=alert] { color: #ff9898; }
.admin-feedback.floating:not(:empty) {
  position: fixed; inset: auto 0 max(20px, env(safe-area-inset-bottom)); z-index: 30; width: fit-content;
  max-width: min(92vw, 620px); max-height: 30vh; overflow: auto; border: 1px solid #4a5565; background: #222933; border-radius: 12px;
  box-shadow: 0 10px 30px #0006; padding: 8px 16px;
}
.admin-feedback button { color: var(--adm-gold); flex-shrink: 0; min-height: 44px; }
@media (max-width: 760px) {
  .admin-workspace { grid-template-columns: minmax(0, 1fr); gap: 14px; }
  .source-list { max-height: 155px; }
}
</style>
