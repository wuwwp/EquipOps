<script setup lang="ts">
import { useRouter } from 'vue-router'
import { useAuthStore } from '@/stores/auth'

const router = useRouter()
const auth = useAuthStore()

function goHome(): void {
  if (!auth.user) {
    router.replace('/login')
    return
  }
  router.replace('/')
}
</script>

<template>
  <div class="result-page">
    <div class="result-card panel">
      <div class="result-code">403</div>
      <h1>当前账号无权访问这个页面</h1>
      <p>你的角色与页面要求不匹配。请回到自己的工作区，或联系维修主管确认权限。</p>
      <el-button type="primary" @click="goHome">返回我的工作区</el-button>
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
  text-align: left;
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