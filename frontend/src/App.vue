<script setup>
import { onMounted, ref } from 'vue'
import ProductImport from './components/ProductImport.vue'

const connection = ref('正在连接后端…')
const connectionState = ref('pending')

/** 获取后端健康状态，在顶部提供当前服务可用性的反馈。 */
async function checkConnection() {
  try {
    const response = await fetch('/api/health')
    if (!response.ok) {
      throw new Error('Health check failed')
    }
    const result = await response.json()
    connectionState.value = result.status === 'UP' ? 'online' : 'offline'
    connection.value = result.status === 'UP' ? '后端已连接' : '后端状态异常'
  } catch {
    connectionState.value = 'offline'
    connection.value = '后端未连接'
  }
}

onMounted(checkConnection)
</script>

<template>
  <a class="skip-link" href="#workbench">跳到工作台</a>
  <header class="masthead">
    <div class="shell masthead-inner">
      <a class="wordmark" href="#top" aria-label="Ozon Agent 工作台首页">
        <span class="brand-glyph" aria-hidden="true"><i></i><i></i><i></i></span>
        <span>Ozon<span class="wordmark-light">Agent</span></span>
      </a>
      <nav aria-label="主导航">
        <a class="nav-active" href="#workbench">创作工作台</a>
      </nav>
      <span role="status" class="connection" :data-state="connectionState">
        <i aria-hidden="true"></i>{{ connection }}
      </span>
    </div>
  </header>
  <main id="workbench" class="shell">
    <ProductImport />
  </main>
  <footer class="shell studio-footer">
    <span>Ozon Agent <span class="footer-divider">/</span> 商品影像工作台</span>
    <a href="#top">返回顶部 ↑</a>
  </footer>
</template>
