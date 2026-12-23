<script setup lang="ts">
import { reactive, ref } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { isApiClientError, normalizeApiError } from '@/api/client'
import { useAuthStore } from '@/stores/auth'
import { ROLE_HOME, ROLE_LABELS } from '@/utils/labels'

const route = useRoute()
const router = useRouter()
const auth = useAuthStore()

const form = reactive({
  username: '',
  password: '',
})
const submitting = ref(false)
const errorMessage = ref('')

const demoNames = [
  { username: 'operator1', role: '操作工 / H5' },
  { username: 'technician1', role: '维修工 / H5' },
  { username: 'supervisor1', role: '维修主管 / 电脑端' },
  { username: 'storekeeper1', role: '备件员 / 电脑端' },
]

function useDemo(username: string): void {
  form.username = username
  form.password = ''
}

async function submit(): Promise<void> {
  if (submitting.value) return
  errorMessage.value = ''
  const username = form.username.trim().toLowerCase()
  if (!/^[a-z0-9_]{3,32}$/.test(username)) {
    errorMessage.value = '用户名需为 3–32 位小写字母、数字或下划线'
    return
  }
  if (form.password.length < 8) {
    errorMessage.value = '密码至少 8 位'
    return
  }
  submitting.value = true
  try {
    const user = await auth.login(username, form.password)
    const redirect = typeof route.query.redirect === 'string' && route.query.redirect.startsWith('/')
      ? route.query.redirect
      : ''
    await router.replace(redirect || ROLE_HOME[user.role])
  } catch (error) {
    const apiError = normalizeApiError(error)
    if (isApiClientError(error) && apiError.status === 429 && apiError.retryAfter) {
      errorMessage.value = `${apiError.message}（约 ${apiError.retryAfter} 秒后可重试）`
    } else {
      errorMessage.value = apiError.message
    }
  } finally {
    submitting.value = false
  }
}
</script>

<template>
  <main class="login-page">
    <section class="login-brand" aria-label="系统介绍">
      <div class="login-brand-inner">
        <div class="login-kicker">EQUIPMENT RESPONSE DESK</div>
        <h1>EquipOps<br />设备故障应急台</h1>
        <p class="login-lead">
          从现场报修到安全作业、备件发料与验收关单，把每一次设备异常留在同一条可追溯的处理链上。
        </p>
        <div class="login-rule" />
        <dl class="login-facts">
          <div>
            <dt>作业口径</dt>
            <dd>一设备一档案 · 一故障一工单 · 一许可一版本</dd>
          </div>
          <div>
            <dt>现场入口</dt>
            <dd>操作工 / 维修工手机 H5 · 主管 / 备件员电脑端</dd>
          </div>
        </dl>
      </div>
    </section>

    <section class="login-side">
      <div class="login-card panel">
        <div class="login-card-head">
          <h2>登录工作台</h2>
          <p>请使用你的车间账号进入对应工作区。</p>
        </div>

        <form class="login-form" novalidate @submit.prevent="submit">
          <label class="field-label" for="login-username">用户名</label>
          <el-input
            id="login-username"
            v-model="form.username"
            size="large"
            autocomplete="username"
            placeholder="例如 operator1"
            :disabled="submitting"
          />

          <label class="field-label" for="login-password">密码</label>
          <el-input
            id="login-password"
            v-model="form.password"
            size="large"
            type="password"
            autocomplete="current-password"
            placeholder="至少 8 位字母和数字"
            :disabled="submitting"
            show-password
            @keyup.enter="submit"
          />

          <div v-if="errorMessage" class="login-error" role="alert">{{ errorMessage }}</div>

          <el-button type="primary" size="large" native-type="submit" :loading="submitting" class="login-submit">
            进入工作台
          </el-button>
        </form>

        <div class="demo-accounts">
          <div class="demo-title">演示账号</div>
          <div class="demo-grid">
            <button
              v-for="item in demoNames"
              :key="item.username"
              class="demo-account"
              type="button"
              :disabled="submitting"
              @click="useDemo(item.username)"
            >
              <span class="mono-num">{{ item.username }}</span>
              <span>{{ item.role }}</span>
            </button>
          </div>
          <p class="demo-hint">密码由部署环境的 <code>DEMO_PASSWORD</code> 提供，不在前端写死。</p>
        </div>
      </div>
    </section>
  </main>
</template>

<style scoped>
.login-page {
  min-height: 100vh;
  display: grid;
  grid-template-columns: minmax(0, 1.05fr) minmax(420px, 0.95fr);
  background: var(--eq-paper);
}

.login-brand {
  position: relative;
  display: flex;
  align-items: center;
  padding: 56px clamp(28px, 6vw, 84px);
  background: var(--eq-ink);
  color: #f2f6f3;
  overflow: hidden;
}

.login-brand::after {
  content: '';
  position: absolute;
  right: -120px;
  bottom: -140px;
  width: 420px;
  height: 420px;
  border: 1px solid rgba(216, 138, 0, 0.3);
  border-radius: 50%;
  box-shadow:
    0 0 0 42px rgba(216, 138, 0, 0.05),
    0 0 0 96px rgba(255, 255, 255, 0.03);
}

.login-brand-inner {
  position: relative;
  z-index: 1;
  max-width: 590px;
}

.login-kicker {
  color: var(--eq-amber);
  font-family: var(--eq-font-num);
  font-size: 12px;
  letter-spacing: 0.16em;
  margin-bottom: 20px;
}

.login-brand h1 {
  font-size: clamp(34px, 4.6vw, 60px);
  line-height: 1.12;
  letter-spacing: -0.02em;
  font-weight: 800;
}

.login-lead {
  margin-top: 22px;
  max-width: 480px;
  color: #c9d7d3;
  font-size: 16px;
  line-height: 1.85;
}

.login-rule {
  width: 100%;
  height: 3px;
  margin: 32px 0 22px;
  background: repeating-linear-gradient(
    90deg,
    var(--eq-amber) 0 34px,
    rgba(255, 255, 255, 0.18) 34px 46px,
    transparent 46px 100%
  );
}

.login-facts {
  margin: 0;
  display: grid;
  gap: 14px;
}

.login-facts div {
  display: grid;
  grid-template-columns: 84px 1fr;
  gap: 12px;
  align-items: baseline;
}

.login-facts dt {
  color: #90a5a0;
  font-size: 12px;
}

.login-facts dd {
  margin: 0;
  color: #e4eeea;
  font-size: 13px;
}

.login-side {
  display: flex;
  align-items: center;
  justify-content: center;
  padding: 32px 24px;
}

.login-card {
  width: min(100%, 460px);
  padding: 30px 30px 24px;
}

.login-card-head h2 {
  font-size: 24px;
  letter-spacing: -0.01em;
}

.login-card-head p {
  margin-top: 6px;
  color: var(--eq-muted);
  font-size: 13px;
}

.login-form {
  margin-top: 24px;
  display: flex;
  flex-direction: column;
  gap: 8px;
}

.field-label {
  margin-top: 8px;
  color: var(--eq-ink-soft);
  font-size: 12px;
  font-weight: 600;
}

.login-form :deep(.el-input__wrapper) {
  border-radius: 4px;
}

.login-error {
  margin-top: 8px;
  padding: 9px 10px;
  border: 1px solid #e5c4bf;
  border-radius: 4px;
  background: var(--eq-red-soft);
  color: var(--eq-red);
  font-size: 12px;
  line-height: 1.5;
}

.login-submit {
  width: 100%;
  margin-top: 14px;
  letter-spacing: 0.04em;
}

.demo-accounts {
  margin-top: 22px;
  padding-top: 18px;
  border-top: 1px solid var(--eq-line);
}

.demo-title {
  font-size: 12px;
  font-weight: 700;
  color: var(--eq-ink-soft);
  margin-bottom: 10px;
}

.demo-grid {
  display: grid;
  grid-template-columns: repeat(2, minmax(0, 1fr));
  gap: 8px;
}

.demo-account {
  display: flex;
  flex-direction: column;
  align-items: flex-start;
  gap: 2px;
  padding: 8px 10px;
  border: 1px solid var(--eq-line);
  border-radius: 4px;
  background: #fbfcfb;
  color: var(--eq-ink-soft);
  cursor: pointer;
  text-align: left;
}

.demo-account:hover {
  border-color: var(--eq-primary);
  background: var(--el-color-primary-light-9);
}

.demo-account .mono-num {
  color: var(--eq-primary);
  font-size: 12px;
  font-weight: 700;
}

.demo-account span:last-child {
  font-size: 11px;
  color: var(--eq-muted);
}

.demo-hint {
  margin-top: 10px;
  color: var(--eq-muted);
  font-size: 11px;
}

.demo-hint code {
  font-family: var(--eq-font-num);
  color: var(--eq-ink-soft);
}

@media (max-width: 980px) {
  .login-page {
    grid-template-columns: 1fr;
  }

  .login-brand {
    padding: 34px 24px 28px;
  }

  .login-brand h1 {
    font-size: 34px;
  }

  .login-lead,
  .login-rule,
  .login-facts {
    display: none;
  }

  .login-side {
    align-items: flex-start;
    padding: 20px 16px 36px;
  }
}

@media (max-width: 480px) {
  .login-card {
    padding: 22px 18px 18px;
  }

  .demo-grid {
    grid-template-columns: 1fr;
  }
}
</style>