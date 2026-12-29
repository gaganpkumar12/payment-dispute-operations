create table if not exists inbox (
  event_id text primary key, envelope jsonb not null, arrived_at timestamptz not null default now()
);
create table if not exists fact (
  kind text not null, entity text not null, payment text not null,
  revision bigint not null, body jsonb not null, primary key(kind, entity)
);
create index if not exists fact_payment on fact(payment, kind);
create table if not exists dispute (
  id text primary key, payment text not null, deadline timestamptz not null,
  state text not null check (state in ('OPEN','QUEUED','SUBMITTED','EXPIRED')),
  approved jsonb, reviewer text, receipt text
);
create table if not exists audit (
  seq bigserial primary key, case_id text not null references dispute,
  at timestamptz not null default clock_timestamp(), action text not null, detail text not null
);
create table if not exists submission_job (
  case_id text primary key references dispute, next_run timestamptz not null default now(),
  attempts int not null default 0
);
create table if not exists processor_acceptance (
  idempotency_key text primary key, receipt uuid not null, packet jsonb not null,
  accepted_at timestamptz not null default clock_timestamp()
);

create table if not exists approval_history (
 seq bigserial primary key, case_id text not null references dispute,
 reviewer text not null, packet jsonb not null, approved_at timestamptz not null default clock_timestamp()
);
alter table submission_job add column if not exists parked_reason text;
