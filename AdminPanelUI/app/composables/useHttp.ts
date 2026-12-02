import {createDiscreteApi, type MessageApi} from "naive-ui";
import {createFetch, type FetchOptions} from "ofetch";
import {effectScope} from "vue";
import type {AdminSession, AdminSessionRole, ApiResult, LoginResponse, UserInfo} from "~/types/http";

type ParamMode = "query" | "json";
type QueryParams = Record<string, unknown>;
type JsonBody = BodyInit | Record<string, any> | null | undefined;

interface RefreshResponse {
    access_token: string;
    expires_in: number;
}

interface RequestFailure {
    status: number;
    message: string;
    data?: ApiResult<unknown>;
}

interface RefreshAttempt {
    token: string | null;
    status: number;
    message: string;
    missingRefreshToken: boolean;
}

interface AccessActor {
    id: string;
    role: string;
}

export interface HttpRequestOptions<T> extends Omit<FetchOptions<"json">, "baseURL" | "query" | "params" | "body"> {
    method?: "GET" | "POST" | "PUT" | "DELETE" | "PATCH";
    payloadMode?: ParamMode;
    params?: QueryParams;
    body?: T;
    /** 发起操作的账号 ID。重试同时校验发起时的会话角色。 */
    expectedAdminUserId?: number;
}

const UNAUTHORIZED_STATUS = 401;
const MAX_REFRESH_ATTEMPTS = 2;
const SESSION_TTL_SECONDS = 60 * 60 * 24 * 7;
const TOKEN_COOKIE = "admin_auth_token";
const USER_COOKIE = "admin_user_info";
export const SUPPORT_TICKETS_PATH = "/support-tickets";

// 同一浏览器中的并发鉴权失败只发起一次刷新，避免 refresh token 轮换时产生不必要的竞争。
const clientRefreshPromises = new Map<AdminSessionRole, Promise<RefreshAttempt>>();
const clientLogoutPromises = new Map<AdminSessionRole, Promise<void>>();
let clientSessionExpired = false;
let clientSessionCleanupPromise: Promise<void> | null = null;
let clientSessionRevision = 0;
let clientAuthCookies: ReturnType<typeof createAuthCookies> | undefined;
let messageApi: MessageApi | null = null;

export function isAdminSessionRole(role: unknown): role is AdminSessionRole {
    return role === "ADMIN" || role === "SUPPORT";
}

export function isSupportTicketPath(path: string): boolean {
    return path === SUPPORT_TICKETS_PATH || path.startsWith(`${SUPPORT_TICKETS_PATH}/`);
}

function createAuthCookies() {
    // Access token 与用户资料由后台前端保存，refresh token 由后端以 HttpOnly Cookie 保存。
    const options = {maxAge: SESSION_TTL_SECONDS, sameSite: "lax" as const, path: "/"};
    return {
        token: useCookie<string | null>(TOKEN_COOKIE, options),
        user: useCookie<UserInfo | null>(USER_COOKIE, options),
    };
}

function useAdminAuthState() {
    // 客户端的路由、布局和请求同步读取同一份会话，Cookie 监听随应用存活。
    const cookies = import.meta.client
        ? (clientAuthCookies ??= effectScope(true).run(createAuthCookies)!)
        : createAuthCookies();
    const {token, user} = cookies;
    const auth = {
        token: readonly(token),
        user: readonly(user),
        setAuth(accessToken: string, userInfo: UserInfo) {
            if (import.meta.client) {
                clientSessionRevision++;
                clientSessionExpired = false;
            }
            token.value = accessToken;
            user.value = userInfo;
        },
        clearAuth() {
            if (import.meta.client) {
                clientSessionRevision++;
                clientSessionExpired = true;
            }
            token.value = null;
            user.value = null;
        },
    };
    return {token, user, auth};
}

export function useAdminAuth() {
    return useAdminAuthState().auth;
}

function normalizeAuthorization(token?: string | null) {
    const rawToken = token?.trim();
    if (!rawToken) {
        return "";
    }

    if (/^bearer\s+/i.test(rawToken)) {
        return rawToken;
    }

    return `Bearer ${rawToken}`;
}

function readAccessActor(token?: string | null): AccessActor | null {
    try {
        const payload = token?.trim().replace(/^bearer\s+/i, "").split(".")[1];
        if (!payload) return null;
        const claims = JSON.parse(atob(payload.replace(/-/g, "+").replace(/_/g, "/")));
        if (claims.typ !== "access" || !/^\d+$/.test(String(claims.sub)) || typeof claims.role !== "string") return null;
        return {id: String(claims.sub), role: claims.role};
    } catch {
        return null;
    }
}

function getResponseStatus(response: ApiResult<unknown>): number {
    return Number(response.status) || 500;
}

function getResponseMessage(response: ApiResult<unknown>): string {
    return response.message ?? "Request failed";
}

function isAuthenticationFailure(status: number): boolean {
    return status === UNAUTHORIZED_STATUS;
}

function requestFailure(error: unknown): RequestFailure {
    const value = error as {
        response?: {status?: number; _data?: ApiResult<unknown>};
        data?: ApiResult<unknown>;
        statusCode?: number;
        statusMessage?: string;
        message?: string;
    };
    const data = value.response?._data ?? value.data;
    const rawStatus = value.response?.status ?? value.statusCode ?? data?.status;
    const status = Number(rawStatus);

    return {
        status: Number.isFinite(status) && status > 0 ? status : 500,
        message: data?.message ?? value.statusMessage ?? value.message ?? "Request failed",
        data,
    };
}

function isRefreshTokenMissing(failure: RequestFailure): boolean {
    return isAuthenticationFailure(failure.status)
        && /未提供刷新令牌|refresh[\s_-]*token\s*(?:is\s*)?(?:missing|not provided)|missing\s+refresh/i.test(failure.message);
}

function toRequestError(failure: RequestFailure) {
    return createError({
        statusCode: failure.status,
        statusMessage: failure.message,
        data: failure.data,
    });
}

function notifyAuthentication(type: "warning" | "error", content: string) {
    if (import.meta.server) {
        return;
    }

    messageApi ??= createDiscreteApi(["message"]).message;
    if (type === "error") {
        messageApi.error(content);
    } else {
        messageApi.warning(content);
    }
}

export const useHttp = (baseURL?: string) => {
    const {token: authToken, user: authUser, auth} = useAdminAuthState();
    const runtimeConfig = useRuntimeConfig();
    const route = useRoute();
    const authApiBase = (runtimeConfig.public.apiBase as string) || "http://127.0.0.1:8080/api";
    const adminApiBase = (runtimeConfig.public.adminApiBase as string) || "http://127.0.0.1:8080/admin/api";
    const apiBase = baseURL || authApiBase;

    const http = createFetch({
        defaults: {
            baseURL: apiBase,
            credentials: "include",
            headers: {
                Accept: "application/json",
            },
        },
    });
    const authHttp = createFetch({
        defaults: {
            baseURL: authApiBase,
            credentials: "include",
            headers: {
                Accept: "application/json",
            },
        },
    });
    const supportSessionHttp = createFetch({
        defaults: {
            baseURL: adminApiBase,
            credentials: "include",
            headers: {
                Accept: "application/json",
            },
        },
    });

    const postSession = <T>(role: AdminSessionRole, action: "login" | "refresh" | "logout", body?: URLSearchParams) => {
        if (role === "SUPPORT") {
            return supportSessionHttp<ApiResult<T>>(`/session/${action}`, {method: "POST", body, retry: 0});
        }
        return authHttp<ApiResult<T>>(`/auth/${action}`, {method: "POST", body, retry: 0});
    };

    const login = async (role: AdminSessionRole, credentials: {identifier: string; password: string}) => {
        if (import.meta.client) await clientLogoutPromises.get(role)?.catch(() => undefined);
        try {
            const response = await postSession<LoginResponse>(role, "login", new URLSearchParams(credentials));
            const status = getResponseStatus(response);
            if (status < 200 || status >= 300) {
                throw toRequestError({status, message: getResponseMessage(response), data: response});
            }
            return response.data;
        } catch (error: unknown) {
            throw toRequestError(requestFailure(error));
        }
    };

    const logout = (role: AdminSessionRole = authUser.value?.role === "SUPPORT" ? "SUPPORT" : "ADMIN"): Promise<void> => {
        const close = async () => {
            // 等同通道的刷新 Cookie 写回后再清理，避免刷新响应在登出后重新写入 Cookie。
            if (import.meta.client) await clientRefreshPromises.get(role);
            await postSession<Record<string, never>>(role, "logout");
        };
        if (import.meta.server) return close();
        const pending = clientLogoutPromises.get(role);
        if (pending) return pending;
        const promise = close().finally(() => clientLogoutPromises.delete(role));
        clientLogoutPromises.set(role, promise);
        return promise;
    };

    const expireSession = async (role: AdminSessionRole, message: string) => {
        if (import.meta.server) {
            auth.clearAuth();
            return;
        }
        if (clientSessionCleanupPromise) {
            return clientSessionCleanupPromise;
        }

        clientSessionCleanupPromise = (async () => {
            auth.clearAuth();
            await logout(role).catch(() => undefined);
            notifyAuthentication("error", message);
            if (route.path !== "/login") {
                await navigateTo("/login");
            }
        })().finally(() => {
            clientSessionCleanupPromise = null;
        });
        return clientSessionCleanupPromise;
    };

    const refreshAccessToken = (role: AdminSessionRole, attempt: number): Promise<RefreshAttempt> => {
        const refresh = async (): Promise<RefreshAttempt> => {
            try {
                const response = await postSession<RefreshResponse>(role, "refresh");
                const status = getResponseStatus(response);
                const message = getResponseMessage(response);
                const token = response.data?.access_token?.trim();
                if (status >= 200 && status < 300 && token) {
                    return {token, status, message, missingRefreshToken: false};
                }

                const failure = {status, message};
                return {
                    token: null,
                    status,
                    message,
                    missingRefreshToken: isRefreshTokenMissing(failure),
                };
            } catch (error: unknown) {
                const failure = requestFailure(error);
                return {
                    token: null,
                    status: failure.status,
                    message: failure.message,
                    missingRefreshToken: isRefreshTokenMissing(failure),
                };
            }
        };

        if (import.meta.server) {
            return refresh();
        }
        const pending = clientRefreshPromises.get(role);
        if (pending) return pending;

        notifyAuthentication(
            "warning",
            attempt === 1 ? "登录状态已过期，正在刷新 Access Token" : "登录状态仍未恢复，正在再次刷新 Access Token",
        );
        const promise = refresh().finally(() => clientRefreshPromises.delete(role));
        clientRefreshPromises.set(role, promise);
        return promise;
    };

    const requestBase = async <TResponse, TPayload = Record<string, unknown>>(
        url: string,
        payload?: TPayload,
        options: HttpRequestOptions<TPayload> = {},
        readFile?: (headers: Headers) => Promise<ApiResult<TResponse>>,
    ): Promise<ApiResult<TResponse>> => {
        const {payloadMode = "query", method = "GET", params, body, expectedAdminUserId, ...fetchOptions} = options;
        const query = payloadMode === "query"
            ? (params ?? (payload as QueryParams | undefined))
            : params;
        const requestBody = payloadMode === "json"
            ? ((body ?? payload) as JsonBody)
            : undefined;
        const path = `/${url.replace(/^\//, "")}`.split(/[?#]/, 1)[0] ?? "";
        const isAdminApi = apiBase.replace(/\/+$/, "") === adminApiBase.replace(/\/+$/, "");
        const isTicketApi = isAdminApi && isSupportTicketPath(path)
            && !/(?:^|\/)\.{1,2}(?:\/|$)|\\|%(?:25|2e|2f|5c)/i.test(path);
        const isOwnSession = isAdminApi && method === "GET" && /^\/session\/?$/.test(path);
        const isSupportSessionEndpoint = isAdminApi && /^\/session\/(?:login|refresh|logout)\/?$/.test(path);
        const isAuthEndpoint = isSupportSessionEndpoint
            || (apiBase === authApiBase && /^\/auth\/(?:login|refresh|logout)\/?$/.test(path));
        const supportAllowed = isTicketApi || isOwnSession || isSupportSessionEndpoint;
        const initialUser = authUser.value;
        const initialTokenActor = readAccessActor(authToken.value);
        const initialId = initialUser?.id == null ? initialTokenActor?.id : String(initialUser.id);
        const initialRole = initialUser?.role ?? initialTokenActor?.role;
        const refreshRole = initialRole === "SUPPORT" ? "SUPPORT" : "ADMIN";
        const sessionRevision = clientSessionRevision;
        const bindActor = expectedAdminUserId !== undefined || (isTicketApi && isAdminSessionRole(initialRole));
        let replayWithRefreshedToken = false;
        let sentToken = authToken.value;

        const isCurrentSession = () => (!import.meta.client || (sessionRevision === clientSessionRevision
            && !clientLogoutPromises.has(refreshRole)))
            && (initialId === undefined
                ? authUser.value?.id == null
                : (authUser.value?.id == null ? readAccessActor(authToken.value)?.id : String(authUser.value.id)) === initialId)
            && initialRole === (authUser.value?.role ?? readAccessActor(authToken.value)?.role);
        const changedActor = () => createError({statusCode: 403, statusMessage: "后台会话已变化，请核对账号和权限后重试"});
        const send = async () => {
            const requestHeaders = new Headers(fetchOptions.headers as HeadersInit | undefined);
            const token = authToken.value;
            const actor = readAccessActor(token);
            const authorization = normalizeAuthorization(token);
            if (import.meta.client && clientLogoutPromises.has(refreshRole)) throw changedActor();
            if ((authUser.value?.role === "SUPPORT" || actor?.role === "SUPPORT") && !supportAllowed) throw changedActor();
            if (isOwnSession && initialId !== undefined && actor?.id !== initialId) throw changedActor();
            if (bindActor) {
                if (!isCurrentSession() || !initialId || authUser.value?.role !== initialRole
                    || (initialRole !== "ADMIN" && !(isTicketApi && initialRole === "SUPPORT"))
                    || (expectedAdminUserId !== undefined && authUser.value?.id !== expectedAdminUserId)
                    || actor?.id !== initialId || actor.role !== initialRole) {
                    throw changedActor();
                }
            }
            if (authorization && (bindActor || isOwnSession || replayWithRefreshedToken || !requestHeaders.has("Authorization"))) {
                requestHeaders.set("Authorization", authorization);
            }

            sentToken = token;
            if (readFile) {
                const response = await readFile(requestHeaders);
                if (!isCurrentSession()) throw changedActor();
                return response;
            }

            const response = await http<ApiResult<TResponse>>(url, {
                method,
                ...fetchOptions,
                ...(bindActor ? {retry: 0} : {}),
                query,
                headers: requestHeaders,
                body: requestBody,
            });
            const status = getResponseStatus(response);
            if (status < 200 || status >= 300) {
                throw createError({
                    statusCode: status,
                    statusMessage: getResponseMessage(response),
                    data: response,
                });
            }
            if (bindActor && !isCurrentSession()) throw changedActor();
            if (isOwnSession && isCurrentSession() && authToken.value === token) {
                const session = response.data as AdminSession;
                if (actor && session && String(session.id) === actor.id && session.role === actor.role
                    && isAdminSessionRole(session.role)) {
                    authUser.value = session;
                }
            }
            return response;
        };

        let failure: RequestFailure;
        try {
            return await send();
        } catch (error: unknown) {
            failure = requestFailure(error);
        }

        // 登录、刷新和登出自身不代表 access token 失效，不能对它们递归刷新。
        if (isAuthEndpoint || !isAuthenticationFailure(failure.status)) {
            throw toRequestError(failure);
        }
        if (import.meta.client && clientSessionExpired) {
            throw createError({
                statusCode: failure.status,
                statusMessage: "登录已失效，请重新登录",
                data: failure.data,
            });
        }

        // A simultaneous request may already have renewed the token while this response was in flight.
        if (isCurrentSession() && sentToken !== authToken.value && authToken.value) {
            replayWithRefreshedToken = true;
            try {
                return await send();
            } catch (error: unknown) {
                failure = requestFailure(error);
                if (!isAuthenticationFailure(failure.status)) throw toRequestError(failure);
            }
        }

        for (let attempt = 1; attempt <= MAX_REFRESH_ATTEMPTS; attempt++) {
            if (!isCurrentSession()) {
                throw changedActor();
            }
            const previousToken = authToken.value;
            const previousRole = authUser.value?.role;
            const refreshed = await refreshAccessToken(refreshRole, attempt);
            if (!isCurrentSession() || (authToken.value !== previousToken && authToken.value !== refreshed.token)) {
                throw changedActor();
            }
            if (authUser.value?.role !== previousRole) throw changedActor();
            if (!refreshed.token) {
                if (refreshed.missingRefreshToken) {
                    await expireSession(refreshRole, "后台会话已失效，请重新登录");
                    throw createError({
                        statusCode: refreshed.status,
                        statusMessage: refreshed.message,
                    });
                }
                if (!isAuthenticationFailure(refreshed.status)) {
                    if (attempt === MAX_REFRESH_ATTEMPTS) {
                        notifyAuthentication("error", "刷新 Access Token 失败，请稍后重试");
                        throw createError({
                            statusCode: refreshed.status,
                            statusMessage: refreshed.message,
                        });
                    }
                    continue;
                }
                if (refreshRole === "SUPPORT" || attempt === MAX_REFRESH_ATTEMPTS) {
                    await expireSession(refreshRole, "后台会话已失效，请重新登录");
                    throw createError({
                        statusCode: refreshed.status,
                        statusMessage: refreshed.message,
                    });
                }
                continue;
            }

            const actor = readAccessActor(refreshed.token);
            if (!actor || actor.role !== refreshRole || (initialId !== undefined && actor.id !== initialId)) throw changedActor();
            authToken.value = refreshed.token;
            replayWithRefreshedToken = true;
            try {
                return await send();
            } catch (error: unknown) {
                failure = requestFailure(error);
            }
            if (!isAuthenticationFailure(failure.status)) {
                throw toRequestError(failure);
            }
        }

        await expireSession(refreshRole, "后台会话已失效，请重新登录");
        throw createError({
            statusCode: failure.status,
            statusMessage: failure.message,
            data: failure.data,
        });
    };

    const request = async <TResponse, TPayload = Record<string, unknown>>(
        url: string,
        payload?: TPayload,
        options: HttpRequestOptions<TPayload> = {},
    ): Promise<TResponse> => {
        const response = await requestBase<TResponse, TPayload>(url, payload, options);

        return response.data;
    };

    return {
        ...auth,
        login,
        logout,
        request,
        requestRaw: requestBase,
        getBlob: async (url: string, expectedAdminUserId: number) => {
            const result = await requestBase<Blob>(url, undefined, {expectedAdminUserId}, async (headers) => {
                headers.set("Accept", "*/*");
                const response = await http.raw(url, {
                    method: "GET",
                    headers,
                    cache: "no-store",
                    redirect: "error",
                    retry: 0,
                    responseType: "blob",
                    ignoreResponseError: true,
                });
                if (response.status >= 400) {
                    const data: ApiResult<unknown> | undefined = await response._data?.text()
                        .then(text => JSON.parse(text)).catch(() => undefined);
                    throw toRequestError({status: response.status, message: data?.message ?? (response.statusText || "附件下载失败"), data});
                }
                if (response._data == null || response.status < 200 || response.status >= 300) {
                    throw createError({statusCode: 502, statusMessage: "附件响应缺少文件内容"});
                }
                return {status: response.status, message: response.statusText, data: response._data};
            });
            return result.data;
        },
        get: <TResponse>(url: string, params?: QueryParams, options?: Omit<HttpRequestOptions<QueryParams>, "method" | "payloadMode" | "params" | "body">) =>
            request<TResponse>(url, params, {
                ...options,
                method: "GET",
                payloadMode: "query",
            }),
        getRaw: <TResponse>(url: string, params?: QueryParams, options?: Omit<HttpRequestOptions<QueryParams>, "method" | "payloadMode" | "params" | "body">) =>
            requestBase<TResponse>(url, params, {
                ...options,
                method: "GET",
                payloadMode: "query",
            }),
        post: <TResponse, TPayload = QueryParams>(url: string, payload?: TPayload, options?: Omit<HttpRequestOptions<TPayload>, "method">) =>
            request<TResponse, TPayload>(url, payload, {
                ...options,
                method: "POST",
            }),
        postRaw: <TResponse, TPayload = QueryParams>(url: string, payload?: TPayload, options?: Omit<HttpRequestOptions<TPayload>, "method">) =>
            requestBase<TResponse, TPayload>(url, payload, {
                ...options,
                method: "POST",
            }),
        put: <TResponse, TPayload = QueryParams>(url: string, payload?: TPayload, options?: Omit<HttpRequestOptions<TPayload>, "method">) =>
            request<TResponse, TPayload>(url, payload, {
                ...options,
                method: "PUT",
            }),
        putRaw: <TResponse, TPayload = QueryParams>(url: string, payload?: TPayload, options?: Omit<HttpRequestOptions<TPayload>, "method">) =>
            requestBase<TResponse, TPayload>(url, payload, {
                ...options,
                method: "PUT",
            }),
        patch: <TResponse, TPayload = QueryParams>(url: string, payload?: TPayload, options?: Omit<HttpRequestOptions<TPayload>, "method">) =>
            request<TResponse, TPayload>(url, payload, {
                ...options,
                method: "PATCH",
            }),
        patchRaw: <TResponse, TPayload = QueryParams>(url: string, payload?: TPayload, options?: Omit<HttpRequestOptions<TPayload>, "method">) =>
            requestBase<TResponse, TPayload>(url, payload, {
                ...options,
                method: "PATCH",
            }),
        delete: <TResponse>(url: string, params?: QueryParams, options?: Omit<HttpRequestOptions<QueryParams>, "method" | "payloadMode" | "params" | "body">) =>
            request<TResponse>(url, params, {
                ...options,
                method: "DELETE",
                payloadMode: "query",
            }),
        deleteRaw: <TResponse>(url: string, params?: QueryParams, options?: Omit<HttpRequestOptions<QueryParams>, "method" | "payloadMode" | "params" | "body">) =>
            requestBase<TResponse>(url, params, {
                ...options,
                method: "DELETE",
                payloadMode: "query",
            }),
    };
};
