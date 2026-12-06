// Cell-You-Lure pairing: issues and redeems one-time device pairing codes.
// The code itself is never stored (only its SHA-256), a code works once, and it expires after 10 minutes.
import "jsr:@supabase/functions-js/edge-runtime.d.ts";
import { createClient } from "npm:@supabase/supabase-js@2";

const db = createClient(
  Deno.env.get("SUPABASE_URL")!,
  Deno.env.get("SUPABASE_SERVICE_ROLE_KEY")!,
  { auth: { persistSession: false } },
);

const ALPHABET = "23456789ABCDEFGHJKLMNPQRSTUVWXYZ"; // no 0/O/1/I
const CODE_LEN = 6;
const TTL_MS = 10 * 60 * 1000;
const MAX_CREATES_PER_HOUR = 30;
const MAX_FAILS_PER_15M = 10;

const json = (status: number, body: unknown) =>
  new Response(JSON.stringify(body), {
    status,
    headers: { "Content-Type": "application/json" },
  });

async function sha256(s: string): Promise<string> {
  const buf = await crypto.subtle.digest("SHA-256", new TextEncoder().encode(s));
  return Array.from(new Uint8Array(buf)).map((b) => b.toString(16).padStart(2, "0")).join("");
}

function newCode(): string {
  const bytes = crypto.getRandomValues(new Uint8Array(CODE_LEN));
  return Array.from(bytes).map((b) => ALPHABET[b % ALPHABET.length]).join("");
}

function normalize(code: string): string {
  return code.toUpperCase().replace(/[^A-Z0-9]/g, "").replace(/O/g, "0").replace(/I/g, "1");
}

async function countRecent(ip: string, kind: string, sinceMs: number): Promise<number> {
  const { count } = await db
    .from("cly_pair_attempts")
    .select("id", { count: "exact", head: true })
    .eq("ip", ip)
    .eq("kind", kind)
    .gt("at", new Date(Date.now() - sinceMs).toISOString());
  return count ?? 0;
}

const str = (v: unknown, max: number) =>
  typeof v === "string" && v.length > 0 && v.length <= max ? v : null;

Deno.serve(async (req) => {
  if (req.method !== "POST") return json(405, { error: "POST only" });
  const ip = (req.headers.get("x-forwarded-for") ?? "unknown").split(",")[0].trim();

  let body: Record<string, unknown>;
  try {
    body = await req.json();
  } catch {
    return json(400, { error: "bad json" });
  }

  // Housekeeping: drop expired codes and old attempt records.
  const now = new Date().toISOString();
  await db.from("cly_pair_codes").delete().lt("expires_at", now);
  await db.from("cly_pair_attempts").delete().lt("at", new Date(Date.now() - 2 * 3600_000).toISOString());

  if (body.action === "create") {
    const primaryId = str(body.primary_id, 64);
    const primaryName = str(body.primary_name, 64);
    const pairKey = str(body.pair_key, 128);
    if (!primaryId || !primaryName || !pairKey) return json(400, { error: "missing fields" });
    if ((await countRecent(ip, "create", 3600_000)) >= MAX_CREATES_PER_HOUR) {
      return json(429, { error: "too many codes, try later" });
    }
    await db.from("cly_pair_attempts").insert({ ip, kind: "create" });
    const expiresAt = new Date(Date.now() + TTL_MS).toISOString();
    for (let i = 0; i < 5; i++) {
      const code = newCode();
      const { error } = await db.from("cly_pair_codes").insert({
        code_hash: await sha256(code),
        primary_id: primaryId,
        primary_name: primaryName,
        pair_key: pairKey,
        expires_at: expiresAt,
      });
      if (!error) return json(200, { code, expires_at: expiresAt });
      if (error.code !== "23505") return json(500, { error: "could not save code" });
    }
    return json(500, { error: "could not allocate code" });
  }

  if (body.action === "redeem") {
    const raw = str(body.code, 32);
    if (!raw) return json(400, { error: "missing code" });
    if ((await countRecent(ip, "fail", 15 * 60_000)) >= MAX_FAILS_PER_15M) {
      return json(429, { error: "too many wrong codes, wait 15 minutes" });
    }
    // delete ... returning makes redemption atomic: a code can only be used once.
    const { data, error } = await db
      .from("cly_pair_codes")
      .delete()
      .eq("code_hash", await sha256(normalize(raw)))
      .gt("expires_at", now)
      .select("primary_id, primary_name, pair_key");
    if (error) return json(500, { error: "lookup failed" });
    if (!data || data.length === 0) {
      await db.from("cly_pair_attempts").insert({ ip, kind: "fail" });
      return json(404, { error: "code not found, already used, or expired" });
    }
    return json(200, data[0]);
  }

  return json(400, { error: "unknown action" });
});
