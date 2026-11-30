<script setup>
import { onMounted, ref } from 'vue'

const connection = ref('正在连接后端…')

async function checkConnection() {
  try {
    const response = await fetch('/api/health')
    if (!response.ok) throw new Error('Health check failed')
    const result = await response.json()
    connection.value = result.status === 'UP' ? '后端已连接' : '后端状态异常'
  } catch {
    connection.value = '连接失败，请确认后端已启动后刷新页面。'
  }
}

onMounted(checkConnection)
</script>

<template>
  <main>
    <h1>Ozon 商品套图工作台</h1>
    <p role="status">{{ connection }}</p>
  </main>
</template>

<style scoped>
main {
  max-width: 64rem;
  margin: 12vh auto;
  padding: 0 2rem;
  color: #203047;
  font-family: system-ui, sans-serif;
}
</style>
