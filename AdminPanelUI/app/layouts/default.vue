<script setup lang="ts">
import { Activity, Boxes, Cloud, ClipboardList, Gauge, LayoutDashboard, LifeBuoy, LogOut, Megaphone, Package, RefreshCw, RotateCcw, ScrollText, Sparkles, Truck, Users } from '@lucide/vue'
import { computed, h, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import type { Component } from 'vue'
import type { MenuOption } from 'naive-ui'
import { isSupportTicketPath, SUPPORT_TICKETS_PATH } from '~/composables/useHttp'
import type { AdminSession } from '~/types/http'

const route = useRoute()
const router = useRouter()

function renderMenuIcon(icon: Component) {
  return () => h(icon, { size: 20, strokeWidth: 1.8 })
}

const menuOptions: MenuOption[] = [
  { label: '仪表盘', key: 'dashboard', icon: renderMenuIcon(LayoutDashboard) },
  { label: '用户管理', key: 'users', icon: renderMenuIcon(Users) },
  { label: '商品管理', key: 'products', icon: renderMenuIcon(Package) },
  { label: '商品元数据', key: 'product-metadata', icon: renderMenuIcon(Boxes) },
  { label: '订单管理', key: 'orders', icon: renderMenuIcon(ClipboardList) },
  { label: '账期日结', key: 'settlements', icon: renderMenuIcon(ScrollText) },
  { label: '支付任务', key: 'payment-tasks', icon: renderMenuIcon(RotateCcw) },
  { label: '物流管理', key: 'shipments', icon: renderMenuIcon(Truck) },
  { label: '工单支持', key: 'support-tickets', icon: renderMenuIcon(LifeBuoy) },
  { label: '公告管理', key: 'announcements', icon: renderMenuIcon(Megaphone) },
  { label: '首页推荐', key: 'home-recommendations', icon: renderMenuIcon(Sparkles) },
  { label: '系统监控', key: 'system-status', icon: renderMenuIcon(Activity) },
  { label: 'Cloudflare 节点', key: 'cloudflare-trace', icon: renderMenuIcon(Cloud) },
  { label: '限速设置', key: 'rate-limits', icon: renderMenuIcon(Gauge) },
  { label: '日志中心', key: 'logs', icon: renderMenuIcon(ScrollText) },
]

const activeMenuKey = computed(() => {
  if (route.path.startsWith('/users')) return 'users'
  if (route.path.startsWith('/product-metadata')) return 'product-metadata'
  if (route.path.startsWith('/products')) return 'products'
  if (route.path.startsWith('/orders')) return 'orders'
  if (route.path.startsWith('/settlements')) return 'settlements'
  if (route.path.startsWith('/payment-tasks')) return 'payment-tasks'
  if (route.path.startsWith('/shipments')) return 'shipments'
  if (isSupportTicketPath(route.path)) return 'support-tickets'
  if (route.path.startsWith('/announcements')) return 'announcements'
  if (route.path.startsWith('/home-recommendations')) return 'home-recommendations'
  if (route.path.startsWith('/system-status')) return 'system-status'
  if (route.path.startsWith('/cloudflare-trace')) return 'cloudflare-trace'
  if (route.path.startsWith('/rate-limits')) return 'rate-limits'
  if (route.path.startsWith('/logs')) return 'logs'
  return 'dashboard'
})

function handleMenuSelect(key: string) {
  if (key === 'dashboard') {
    navigateTo('/')
  } else if (key === 'users') {
    navigateTo('/users')
  } else if (key === 'products') {
    navigateTo('/products')
  } else if (key === 'product-metadata') {
    navigateTo('/product-metadata')
  } else if (key === 'orders') {
    navigateTo('/orders')
  } else if (key === 'settlements') {
    navigateTo('/settlements')
  } else if (key === 'payment-tasks') {
    navigateTo('/payment-tasks')
  } else if (key === 'shipments') {
    navigateTo('/shipments')
  } else if (key === 'support-tickets') {
    navigateTo(SUPPORT_TICKETS_PATH)
  } else if (key === 'announcements') {
    navigateTo('/announcements')
  } else if (key === 'home-recommendations') {
    navigateTo('/home-recommendations')
  } else if (key === 'system-status') {
    navigateTo('/system-status')
  } else if (key === 'cloudflare-trace') {
    navigateTo('/cloudflare-trace')
  } else if (key === 'rate-limits') {
    navigateTo('/rate-limits')
  } else if (key === 'logs') {
    navigateTo('/logs')
  }
}

const logoutLoading = ref(false)
const runtimeConfig = useRuntimeConfig()
const adminApiBase = (runtimeConfig.public.adminApiBase as string) || 'http://127.0.0.1:8080/admin/api'
const { get: getAdmin, token, user, logout, clearAuth } = useHttp(adminApiBase)
const isSupport = computed(() => user.value?.role === 'SUPPORT')
const visibleMenuOptions = computed(() => isSupport.value
  ? menuOptions.filter(option => option.key === 'support-tickets')
  : menuOptions)
const canShowPage = computed(() => !isSupport.value || isSupportTicketPath(route.path))
const sessionReady = ref(false)
const sessionLoading = ref(false)
const sessionError = ref(false)
const workspaceReady = computed(() => isSupport.value
  ? sessionReady.value && Boolean(token.value)
  : !runtimeConfig.public.loginAuthEnabled || Boolean(token.value && user.value?.role === 'ADMIN'))
const administratorName = computed(() => {
  const fullName = [user.value?.first_name, user.value?.last_name].filter(Boolean).join(' ')
  return fullName || user.value?.username || (isSupport.value ? '客服' : '管理员')
})

watch(canShowPage, (allowed) => {
  if (!allowed) void router.replace(SUPPORT_TICKETS_PATH)
})

const siderCollapsed = ref(false)
let narrowScreenQuery: MediaQueryList | undefined
let mounted = false
let sessionSequence = 0

function handleNarrowScreenChange(event: MediaQueryListEvent) {
  if (event.matches) siderCollapsed.value = true
}

async function verifySession() {
  if (!token.value || !mounted) return
  const sequence = ++sessionSequence
  sessionLoading.value = true
  sessionError.value = false
  try {
    const session = await getAdmin<AdminSession>('/session', undefined, { cache: 'no-store' })
    if (sequence !== sessionSequence) return
    sessionReady.value = session.id === user.value?.id && session.role === user.value?.role
    if (!sessionReady.value) sessionError.value = true
  } catch {
    if (sequence === sessionSequence) sessionError.value = Boolean(token.value)
  } finally {
    if (sequence === sessionSequence) sessionLoading.value = false
  }
}

watch([() => user.value?.id, () => user.value?.role], () => {
  sessionSequence++
  sessionReady.value = false
  sessionLoading.value = false
  sessionError.value = false
  if (isSupport.value) void verifySession()
}, { flush: 'sync' })

onMounted(() => {
  mounted = true
  narrowScreenQuery = window.matchMedia('(max-width: 900px)')
  siderCollapsed.value = narrowScreenQuery.matches
  narrowScreenQuery.addEventListener('change', handleNarrowScreenChange)
  return verifySession()
})

onBeforeUnmount(() => {
  mounted = false
  sessionSequence++
  narrowScreenQuery?.removeEventListener('change', handleNarrowScreenChange)
})

async function handleLogout() {
  logoutLoading.value = true
  try {
    await logout()
  } catch {
    // 本地登录态仍需清除，后端刷新令牌会按自身有效期失效。
  } finally {
    clearAuth()
    logoutLoading.value = false
    await navigateTo('/login')
  }
}
</script>

<template>
  <NConfigProvider>
    <NMessageProvider>
      <NDialogProvider>
        <NNotificationProvider>
          <NLayout has-sider style="height: 100vh">
            <NLayoutSider
              bordered
              collapse-mode="width"
              :collapsed="siderCollapsed"
              :collapsed-width="64"
              :width="220"
              show-trigger
              @collapse="siderCollapsed = true"
              @expand="siderCollapsed = false"
            >
              <div class="logo">
                <span>{{ siderCollapsed ? 'SM' : 'ShopMall' }}</span>
              </div>
              <NMenu
                v-if="workspaceReady"
                :value="activeMenuKey"
                :options="visibleMenuOptions"
                :collapsed-width="64"
                :collapsed-icon-size="22"
                @update:value="handleMenuSelect"
              />
            </NLayoutSider>

            <NLayout>
              <NLayoutHeader bordered class="header">
                <div class="header-title">{{ isSupport ? '客服后台' : '管理后台' }}</div>
                <NSpace>
                  <NText depth="3" class="administrator-name">{{ administratorName }}</NText>
                  <NTooltip>
                    <template #trigger>
                      <NButton class="header-action" aria-label="刷新" @click="$router.go(0)">
                        <template #icon><RefreshCw :size="16" /></template>
                        <span class="header-action-label">刷新</span>
                      </NButton>
                    </template>
                    刷新
                  </NTooltip>
                  <NTooltip>
                    <template #trigger>
                      <NButton
                        class="header-action"
                        type="primary"
                        tertiary
                        aria-label="退出登录"
                        :loading="logoutLoading"
                        @click="handleLogout"
                      >
                        <template #icon><LogOut :size="16" /></template>
                        <span class="header-action-label">退出登录</span>
                      </NButton>
                    </template>
                    退出登录
                  </NTooltip>
                </NSpace>
              </NLayoutHeader>

              <NLayoutContent class="content">
                <slot v-if="canShowPage && workspaceReady" />
                <NAlert v-else-if="isSupport && sessionError" type="error">
                  暂时无法核对后台会话。
                  <NButton size="small" quaternary :loading="sessionLoading" @click="verifySession">重试</NButton>
                </NAlert>
                <NText v-else-if="isSupport && !workspaceReady" depth="3" role="status">正在恢复后台会话…</NText>
              </NLayoutContent>
            </NLayout>
          </NLayout>
        </NNotificationProvider>
      </NDialogProvider>
    </NMessageProvider>
  </NConfigProvider>
</template>

<style scoped>
.logo {
  height: 56px;
  display: flex;
  align-items: center;
  justify-content: center;
  font-size: 18px;
  font-weight: 600;
  border-bottom: 1px solid var(--n-border-color, #efeff5);
}

.header {
  height: 56px;
  display: flex;
  align-items: center;
  justify-content: space-between;
  padding: 0 24px;
}

.header-title {
  font-size: 16px;
  font-weight: 600;
}

.content {
  padding: 24px;
}

@media (max-width: 720px) {
  .header {
    padding: 0 12px;
  }

  .administrator-name {
    display: none;
  }

  .content {
    padding: 12px;
  }
}

@media (max-width: 480px) {
  .header {
    padding: 0 8px;
  }

  .header-title {
    font-size: 14px;
    white-space: nowrap;
  }

  .header-action {
    width: 32px;
    padding: 0;
  }

  .header-action-label {
    display: none;
  }
}
</style>
