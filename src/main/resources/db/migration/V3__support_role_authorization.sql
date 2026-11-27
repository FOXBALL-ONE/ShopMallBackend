-- V1 中 users.role 的未命名 CHECK 由 PostgreSQL 命名为 users_role_check。
alter table users
    drop constraint users_role_check,
    add constraint users_role_check check (role in ('CUSTOMER', 'ADMIN', 'SUPPORT')),
    add column auth_version bigint not null default 0,
    add constraint users_auth_version_check check (auth_version >= 0);

-- 登录和用户详情使用空字符串表示缺失姓名。V2 的存量账号可能保存为 NULL。
update users
set first_name = coalesce(first_name, ''),
    last_name = coalesce(last_name, '')
where first_name is null or last_name is null;

create table support_role_audit (
    actor_id bigint not null,
    user_id bigint not null,
    operation varchar(12) not null,
    previous_role varchar(20) not null,
    role varchar(20) not null,
    previous_enabled boolean not null,
    enabled boolean not null,
    previous_status varchar(20) not null,
    status varchar(20) not null,
    auth_version bigint not null,
    changed_at timestamp(6) without time zone not null,
    reason varchar(200),
    released_ticket_count integer not null,
    constraint support_role_audit_pkey primary key (user_id, auth_version),
    constraint support_role_audit_actor_fkey foreign key (actor_id) references users (id),
    constraint support_role_audit_user_fkey foreign key (user_id) references users (id),
    constraint support_role_audit_operation_check check (operation in ('GRANT', 'REVOKE', 'DISABLE', 'RESTORE')),
    constraint support_role_audit_previous_role_check check (previous_role in ('CUSTOMER', 'ADMIN', 'SUPPORT')),
    constraint support_role_audit_role_check check (role in ('CUSTOMER', 'ADMIN', 'SUPPORT')),
    constraint support_role_audit_previous_status_check check (previous_status in ('ACTIVE', 'INACTIVE', 'DELETED')),
    constraint support_role_audit_status_check check (status in ('ACTIVE', 'INACTIVE', 'DELETED')),
    constraint support_role_audit_auth_version_check check (auth_version > 0),
    constraint support_role_audit_released_ticket_count_check check (released_ticket_count >= 0)
);

create index idx_support_role_audit_actor on support_role_audit (actor_id);
create index idx_support_tickets_active_handler on support_tickets (handled_by, id)
    where handled_by is not null and status in ('OPEN', 'IN_PROGRESS', 'RESOLVED');
