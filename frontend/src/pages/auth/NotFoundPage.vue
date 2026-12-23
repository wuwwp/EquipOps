<script setup lang="ts">
import { useRouter } from 'vue-router'
import { useAuthStore } from '@/stores/auth'
import { ROLE_HOME } from '@/utils/labels'

const router = useRouter()
const auth = useAuthStore()

function goHome(): void {
  router.replace(auth.user ? ROLE_HOME[auth.user.role] : '/login')
}
</script>

<template>
  <div class="result-page">
    <div class="result-card panel">
      <div class="result-code">404</div>
      <h1>页面走失了</h1>
      <p>这个地址没有对应的工作台页面。可能是链接已失效，或你打开了一个尚未接入的功能入口。</p>
      <el-button type="primary" @click="goHome">返回工作区</el-button>
    </div>
  </div>
</template>

<style scoped>
.result-page {
  min-height: 100vh;
  display: grid;
  place-items: center;
  padding: 24px;
  background: var(--eq-paper);
}

.result-card {
  width: min(100%, 460px);
  padding: 34px 30px;
}

.result-code {
  color: var(--eq-amber);
  font-family: var(--eq-font-num);
  font-size: 40px;
  font-weight: 700;
  line-height: 1;
  margin-bottom: 12px;
}

.result-card h1 {
  font-size: 20px;
  margin-bottom: 10px;
}

.result-card p {
  color: var(--eq-muted);
  margin-bottom: 22px;
  line-height: 1.7;
}
</style>