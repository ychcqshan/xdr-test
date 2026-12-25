<template>
  <router-view />
  <!--
    全局反馈层：挂在 router-view 之外，页面切换时不会重建。
    toastStore 在挂载前会把所有调用降级到 ElMessage（见 toastStore.ts 的注释），
    所以这两个容器晚一拍就绪也不会丢掉早到的提示。
  -->
  <AppToast />
</template>

<script setup lang="ts">
import AppToast from '@/components/feedback/AppToast.vue'
</script>
