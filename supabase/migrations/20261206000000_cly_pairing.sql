-- Cell-You-Lure: one-time pairing codes. Only the cly-pair edge function (service role) touches these.
create table if not exists public.cly_pair_codes (
  code_hash    text primary key,               -- sha256 of the code; the code itself is never stored
  primary_id   text not null,
  primary_name text not null,
  pair_key     text not null,                  -- per-device key, deleted when redeemed or expired
  expires_at   timestamptz not null,
  created_at   timestamptz not null default now()
);
create index if not exists cly_pair_codes_expires_idx on public.cly_pair_codes (expires_at);

create table if not exists public.cly_pair_attempts (
  id      bigint generated always as identity primary key,
  ip      text not null,
  kind    text not null check (kind in ('create','fail')),
  at      timestamptz not null default now()
);
create index if not exists cly_pair_attempts_ip_idx on public.cly_pair_attempts (ip, kind, at);

alter table public.cly_pair_codes enable row level security;
alter table public.cly_pair_attempts enable row level security;
revoke all on public.cly_pair_codes from anon, authenticated;
revoke all on public.cly_pair_attempts from anon, authenticated;
