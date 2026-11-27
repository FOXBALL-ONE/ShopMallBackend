import {isAdminSessionRole, isSupportTicketPath, SUPPORT_TICKETS_PATH, useAdminAuth} from "~/composables/useHttp";

export default defineNuxtRouteMiddleware((to) => {
    const runtimeConfig = useRuntimeConfig();
    const {token, user, clearAuth} = useAdminAuth();
    const role = user.value?.role;
    const authenticated = Boolean(token.value && isAdminSessionRole(role));

    if (authenticated && role === "SUPPORT") {
        if (!isSupportTicketPath(to.path)) return navigateTo(SUPPORT_TICKETS_PATH);
        return;
    }
    if (!runtimeConfig.public.loginAuthEnabled) return;

    if (to.path === "/login") {
        if (authenticated) return navigateTo("/");
        return;
    }
    if (!authenticated) {
        clearAuth();
        return navigateTo("/login");
    }
});
