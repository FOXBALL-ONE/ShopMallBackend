-- 工单查询关联订单实体。补齐已存在于实体映射中的退款库存处理标记。
alter table orders
    add column if not exists refund_inventory_applied boolean not null default false;
