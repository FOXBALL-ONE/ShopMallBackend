import { computed } from "vue";
import type {
    AssignSupportTicketPayload,
    SupportServiceType,
    SupportTicketActor,
    SupportTicketAssignmentResponse,
    SupportTicketAssignee,
    SupportTicketDetail,
    SupportTicketListQuery,
    SupportTicketListResponse,
    SupportTicketMessageResponse,
    SupportTicketPriority,
    SupportTicketStatus,
    SupportTicketUpdateResponse,
    UpdateSupportTicketPayload,
} from "~/types/support-ticket";

export const SUPPORT_TICKET_STATUS_OPTIONS: Array<{ label: string; value: SupportTicketStatus }> = [
    { label: "待处理", value: "OPEN" },
    { label: "处理中", value: "IN_PROGRESS" },
    { label: "已解决", value: "RESOLVED" },
    { label: "已关闭", value: "CLOSED" },
];

export const SUPPORT_TICKET_PRIORITY_OPTIONS: Array<{ label: string; value: SupportTicketPriority }> = [
    { label: "低", value: "LOW" },
    { label: "中", value: "MEDIUM" },
    { label: "高", value: "HIGH" },
];

export const SUPPORT_SERVICE_TYPE_OPTIONS: Array<{ label: string; value: SupportServiceType }> = [
    { label: "售前咨询", value: "PRE_SALES" },
    { label: "售后支持", value: "AFTER_SALES" },
];

export function createSupportTicketIdempotencyKey(operation: "update" | "message"): string {
    const randomPart = globalThis.crypto?.randomUUID?.()
        ?? `${Date.now()}-${Math.random().toString(36).slice(2)}`;
    return `admin-ticket-${operation}-${randomPart}`;
}

export const useSupportTicketApi = () => {
    const runtimeConfig = useRuntimeConfig();
    const adminApiBase = (runtimeConfig.public.adminApiBase as string) || "http://127.0.0.1:8080/admin/api";
    const { get, getBlob, post, put, user } = useHttp(adminApiBase);
    const actor = computed<SupportTicketActor | null>(() => {
        const id = user.value?.id;
        const role = String(user.value?.role);
        return id && (role === "ADMIN" || role === "SUPPORT") ? { id, role } : null;
    });

    return {
        actor,

        list(query: SupportTicketListQuery, expectedAdminUserId: number) {
            return get<SupportTicketListResponse>("/support-tickets", { ...query }, {
                cache: "no-store",
                expectedAdminUserId,
            });
        },

        getOne(ticketId: number, expectedAdminUserId: number, beforeMessageId?: number, messageSize = 50) {
            return get<SupportTicketDetail>(`/support-tickets/${ticketId}`, {
                message_size: messageSize,
                ...(beforeMessageId === undefined ? {} : { before_message_id: beforeMessageId }),
            }, {
                cache: "no-store",
                expectedAdminUserId,
            });
        },

        downloadAttachment(ticketId: number, attachmentId: number, expectedAdminUserId: number) {
            if (!Number.isSafeInteger(ticketId) || ticketId <= 0 || !Number.isSafeInteger(attachmentId) || attachmentId <= 0) {
                throw new Error("附件缺少有效的工单或附件编号，请刷新工单后重试。");
            }
            // Use the resource identity so older signed URLs never leave this client.
            return getBlob(`/support-tickets/${ticketId}/attachments/${attachmentId}/download`, expectedAdminUserId);
        },

        listAssignees(expectedAdminUserId: number) {
            return get<{ list: SupportTicketAssignee[] }>("/support-tickets/assignees", undefined, {
                cache: "no-store",
                expectedAdminUserId,
            });
        },

        update(ticketId: number, payload: UpdateSupportTicketPayload, key: string, expectedAdminUserId: number) {
            return put<SupportTicketUpdateResponse, UpdateSupportTicketPayload>(
                `/support-tickets/${ticketId}`,
                payload,
                {
                    payloadMode: "query",
                    headers: { "Idempotency-Key": key },
                    expectedAdminUserId,
                },
            );
        },

        assign(ticketId: number, payload: AssignSupportTicketPayload, expectedAdminUserId: number) {
            return put<SupportTicketAssignmentResponse, AssignSupportTicketPayload>(
                `/support-tickets/${ticketId}/assignment`,
                payload,
                {
                    payloadMode: "query",
                    expectedAdminUserId,
                },
            );
        },

        sendMessage(ticketId: number, content: string | null, files: File[], key: string, expectedAdminUserId: number) {
            const formData = new FormData();
            if (content) {
                formData.append("content", content);
            }
            files.forEach((file) => formData.append("files", file, file.name));

            return post<SupportTicketMessageResponse, FormData>(
                `/support-tickets/${ticketId}/messages`,
                formData,
                {
                    payloadMode: "json",
                    headers: { "Idempotency-Key": key },
                    expectedAdminUserId,
                },
            );
        },
    };
};
