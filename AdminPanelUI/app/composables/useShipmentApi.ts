import type {
    CancelShipmentPayload,
    CarrierCode,
    CreateShipmentPayload,
    DispatchShipmentPayload,
    MarkShipmentDeliveredPayload,
    ShipmentListResponse,
    ShipmentListQuery,
    ShipmentPageResponse,
    ShipmentMutationResponse,
    ShipmentDeleteResponse,
    ShipmentPermanentDeleteResponse,
    ShipmentOrderOptions,
    ShipmentRecovery,
    ShipmentRecoveryPayload,
} from "~/types/shipment";

export const CARRIER_OPTIONS: Array<{ label: string; value: CarrierCode }> = [
    { label: "手动物流", value: "manual" },
    { label: "4PX", value: "4px" },
    { label: "YunExpress", value: "yunexpress" },
    { label: "17TRACK", value: "17track" },
];

/** 管理端运单 API，对齐 AdminShipmentController 的订单运单与状态流转接口。 */
export const useShipmentApi = () => {
    const config = useRuntimeConfig();
    const adminApiBase = (config.public.adminApiBase as string) || "http://127.0.0.1:8080/admin/api";
    const { get, post, delete: remove } = useHttp(adminApiBase);

    function createIdempotencyKey(operation: string): string {
        const randomPart = globalThis.crypto?.randomUUID?.()
            ?? `${Date.now()}-${Math.random().toString(36).slice(2)}`;
        return `admin-shipment-${operation}-${randomPart}`;
    }

    function readRecovery(result: ShipmentRecovery): ShipmentRecovery {
        if (typeof result?.retryable !== "boolean"
            || [result.task_status, result.last_error_code, result.task_type].some(value => (
                value != null && typeof value !== "string"
            ))
            || (result.mail_review_task_ids !== undefined && (
                !Array.isArray(result.mail_review_task_ids)
                || result.mail_review_task_ids.some(id => !Number.isSafeInteger(id) || id <= 0)
            ))) {
            throw new Error("服务器返回的物流任务状态不完整");
        }
        return result;
    }

    return {
        listAll(query: ShipmentListQuery) {
            return get<ShipmentPageResponse>("/shipments", { ...query });
        },

        get(shipmentNo: string) {
            return get<ShipmentMutationResponse>(`/shipments/${encodeURIComponent(shipmentNo)}`);
        },

        list(orderNo: string) {
            return get<ShipmentListResponse>(`/orders/${encodeURIComponent(orderNo)}/shipments`);
        },

        async orderOptions(orderNo: string) {
            const result = await get<ShipmentOrderOptions>(`/orders/${encodeURIComponent(orderNo)}/shipment-options`);
            if (typeof result?.can_create !== "boolean" || typeof result.can_dispatch !== "boolean"
                || (result.block_reason != null && typeof result.block_reason !== "string")
                || !Array.isArray(result.carriers) || result.carriers.some(carrier => (
                    !carrier || !CARRIER_OPTIONS.some(option => option.value === carrier.carrier_code)
                    || typeof carrier.requires_tracking_no !== "boolean"
                ))) {
                throw new Error("服务器返回的物流操作选项不完整");
            }
            return result;
        },

        async recovery(shipmentNo: string) {
            const result = await get<ShipmentRecovery>(`/shipments/${encodeURIComponent(shipmentNo)}/recovery`);
            return readRecovery(result);
        },

        retryRecovery(shipmentNo: string, payload: ShipmentRecoveryPayload) {
            return post<ShipmentRecovery, ShipmentRecoveryPayload>(
                `/shipments/${encodeURIComponent(shipmentNo)}/recovery`,
                payload,
                { payloadMode: "query" },
            ).then(readRecovery);
        },

        create(orderNo: string, payload: CreateShipmentPayload) {
            return post<ShipmentMutationResponse, CreateShipmentPayload>(
                `/orders/${encodeURIComponent(orderNo)}/shipments`,
                payload,
                {
                    payloadMode: "query",
                    headers: { "Idempotency-Key": createIdempotencyKey("create") },
                },
            );
        },

        dispatch(shipmentNo: string, payload: DispatchShipmentPayload) {
            return post<ShipmentMutationResponse, DispatchShipmentPayload>(
                `/shipments/${encodeURIComponent(shipmentNo)}/dispatch`,
                payload,
                {
                    payloadMode: "query",
                    headers: { "Idempotency-Key": createIdempotencyKey("dispatch") },
                },
            );
        },

        cancel(shipmentNo: string, payload: CancelShipmentPayload) {
            return post<ShipmentMutationResponse, CancelShipmentPayload>(
                `/shipments/${encodeURIComponent(shipmentNo)}/cancel`,
                payload,
                {
                    payloadMode: "query",
                    headers: { "Idempotency-Key": createIdempotencyKey("cancel") },
                },
            );
        },

        markDelivered(shipmentNo: string, payload: MarkShipmentDeliveredPayload) {
            return post<ShipmentMutationResponse, MarkShipmentDeliveredPayload>(
                `/shipments/${encodeURIComponent(shipmentNo)}/delivered`,
                payload,
                {
                    payloadMode: "query",
                    headers: { "Idempotency-Key": createIdempotencyKey("delivered") },
                },
            );
        },

        deleteShipment(shipmentNo: string) {
            return remove<ShipmentDeleteResponse>(`/shipments/${encodeURIComponent(shipmentNo)}`);
        },

        permanentlyDeleteShipment(shipmentNo: string) {
            return remove<ShipmentPermanentDeleteResponse>(
                `/shipments/${encodeURIComponent(shipmentNo)}/permanent`,
            );
        },
    };
};
