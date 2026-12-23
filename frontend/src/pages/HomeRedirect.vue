<script setup lang="ts">
import { useRouter } from 'vue-router'
import { useAuthStore } from '@/stores/auth'
import { ROLE_HOME } from '@/utils/labels'
const router = useRouter()
const auth = useAuthStore()
router.replace(auth.user ? ROLE_HOME[auth.user.role] : '/login')
</script>
<template><div /></template>