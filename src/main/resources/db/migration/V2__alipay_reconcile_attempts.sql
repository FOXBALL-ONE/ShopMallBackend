-- 支付宝待支付订单查单轮询次数：临时关闭异步回调后，改由服务端每隔若干秒轮询查单确认收款，
-- 单个待支付订单最多轮询固定次数（默认 50），用本列持久化已轮询次数以跨调度周期与重启累计。
alter table orders add column alipay_reconcile_attempts integer not null default 0;
