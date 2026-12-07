-- jabet schema; idempotent. Copy into your migration tool (Flyway, Liquibase) if you use one.

create table if not exists jabet_run (
    run_id      text primary key,
    tree_name   text        not null,
    tree_version     int    not null,
    tree_fingerprint text   not null,
    state       text        not null,
    blackboard  text        not null,
    version     bigint      not null,
    status      text        not null,
    lease_owner text,
    lease_until timestamptz,
    parked      boolean     not null default false,
    wake_at     timestamptz,
    waiting_tasks text[]    not null default '{}',
    created_at  timestamptz not null default now(),
    updated_at  timestamptz not null default now()
);

create index if not exists jabet_run_finished on jabet_run (updated_at) where status <> 'ACTIVE';

create table if not exists jabet_task (
    task_id       text primary key,
    run_id        text        not null,
    tree_name     text,
    tree_version  int,
    tree_fingerprint text,
    node_id       text        not null,
    input         text        not null,
    status        text        not null,
    result        text,
    error         text,
    error_kind    text,
    error_type    text,
    worker        text,
    claimed_until timestamptz,
    attempts      int         not null default 0,
    skip_notify   boolean     not null default false,
    created_at    timestamptz not null default now(),
    finished_at   timestamptz
);

-- added after the first release
alter table jabet_task add column if not exists error_kind text;
alter table jabet_task add column if not exists error_type text;
-- rows from before fingerprints get none, so that no runtime resumes them with a changed tree
alter table jabet_run add column if not exists tree_fingerprint text not null default '';
alter table jabet_task add column if not exists tree_fingerprint text;
alter table jabet_run add column if not exists tree_version int not null default 1;
alter table jabet_task add column if not exists tree_version int;
alter table jabet_task add column if not exists skip_notify boolean not null default false;
alter table jabet_run add column if not exists parked boolean not null default false;
alter table jabet_run add column if not exists wake_at timestamptz;
alter table jabet_run add column if not exists waiting_tasks text[] not null default '{}';

-- parked runs aren't takeover candidates
drop index if exists jabet_run_takeover;
create index if not exists jabet_run_takeover_unparked on jabet_run (lease_until)
    where status = 'ACTIVE' and not parked;

create index if not exists jabet_run_parked on jabet_run (wake_at) where status = 'ACTIVE' and parked;

create index if not exists jabet_task_open on jabet_task (created_at) where status in ('PENDING', 'RUNNING');

create index if not exists jabet_task_finished on jabet_task (finished_at) where finished_at is not null;

-- tasks are deleted together with their run (run retention)
create index if not exists jabet_task_run on jabet_task (run_id);

create table if not exists jabet_run_event (
    event_id   bigserial primary key,
    run_id     text        not null references jabet_run (run_id) on delete cascade,
    event      text        not null,
    created_at timestamptz not null default now()
);

create index if not exists jabet_run_event_run on jabet_run_event (run_id, event_id);

-- live pods and the trees they have registered (RunStore.heartbeat), to detect orphaned work
create table if not exists jabet_pod (
    owner     text primary key,
    last_seen timestamptz not null
);

create table if not exists jabet_pod_tree (
    owner            text not null references jabet_pod (owner) on delete cascade,
    tree_name        text not null,
    tree_version     int  not null,
    tree_fingerprint text not null,
    primary key (owner, tree_name, tree_version, tree_fingerprint)
);

-- semaphores (RunStore.acquirePermit): one counter row per (name, key) with the current limit, locked
-- by every acquire / release of the key; the slots' holders, and the waiters in FIFO order (waiter_id)
create table if not exists jabet_permit (
    name         text not null,
    key          text not null,
    permit_limit int  not null,
    primary key (name, key)
);

create table if not exists jabet_permit_holder (
    name        text        not null,
    key         text        not null,
    run_id      text        not null references jabet_run (run_id) on delete cascade,
    node_id     text        not null,
    acquired_at timestamptz not null default now(),
    primary key (name, key, run_id, node_id)
);

create index if not exists jabet_permit_holder_run on jabet_permit_holder (run_id);

create table if not exists jabet_permit_waiter (
    waiter_id     bigserial primary key,
    name          text        not null,
    key           text        not null,
    run_id        text        not null references jabet_run (run_id) on delete cascade,
    node_id       text        not null,
    waiting_since timestamptz not null default now(),
    unique (name, key, run_id, node_id)
);

create index if not exists jabet_permit_waiter_queue on jabet_permit_waiter (name, key, waiter_id);

create index if not exists jabet_permit_waiter_run on jabet_permit_waiter (run_id);
