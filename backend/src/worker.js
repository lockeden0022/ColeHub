const DEFAULT_SOURCES = {
  free: [
    "https://stremio-source-hub.alistair-castanedahugh750.workers.dev/u/aloha.b115c90116aee1fde82f03cea819b360/manifest.json"
  ],
  premium: [
    "https://stremio-source-hub.alistair-castanedahugh750.workers.dev/u/aloha.b115c90116aee1fde82f03cea819b360/manifest.json"
  ]
};

const json = (data, status = 200) =>
  new Response(JSON.stringify(data), {
    status,
    headers: { "Content-Type": "application/json", "Access-Control-Allow-Origin": "*" }
  });

const err = (message, status = 400) => json({ error: message }, status);

async function getSources(env) {
  const raw = await env.CONFIG.get("sources", "json");
  return raw || DEFAULT_SOURCES;
}

async function getEntitlement(env, installId) {
  const row = await env.CONFIG.get(`entitlement:${installId}`, "json");
  if (!row) return { tier: "free", expires_at: null };
  if (row.expires_at && new Date(row.expires_at) < new Date()) {
    return { tier: "free", expires_at: row.expires_at, expired: true };
  }
  return { tier: row.tier, expires_at: row.expires_at };
}

async function touchInstall(env, installId) {
  const key = `install:${installId}`;
  const existing = await env.CONFIG.get(key, "json");
  const now = new Date().toISOString().replace("T", " ").slice(0, 19);
  await env.CONFIG.put(key, JSON.stringify({
    id: installId,
    created_at: existing?.created_at || now,
    last_seen: now,
    note: existing?.note || "",
    banned: existing?.banned || 0
  }));
}

function requireAdmin(request, env) {
  const auth = request.headers.get("Authorization") || "";
  const token = auth.replace(/^Bearer\s+/i, "");
  if (!env.ADMIN_TOKEN || token !== env.ADMIN_TOKEN) return false;
  return true;
}

function genCode() {
  const chars = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789";
  const part = () => Array.from(crypto.getRandomValues(new Uint8Array(4)))
    .map(b => chars[b % chars.length]).join("");
  return `${part()}-${part()}`;
}

async function handleApi(request, env, url) {
  const path = url.pathname;
  const method = request.method;

  if (method === "OPTIONS") {
    return new Response(null, {
      headers: {
        "Access-Control-Allow-Origin": "*",
        "Access-Control-Allow-Methods": "GET,POST,PUT,DELETE,OPTIONS",
        "Access-Control-Allow-Headers": "Content-Type,Authorization"
      }
    });
  }

  // ---------- Public app endpoints ----------

  if (path === "/api/register" && method === "POST") {
    const body = await request.json().catch(() => ({}));
    const installId = body.install_id;
    if (!installId || typeof installId !== "string" || installId.length < 8 || installId.length > 64) {
      return err("invalid install_id");
    }
    await touchInstall(env, installId);
    return json({ ok: true });
  }

  if (path === "/api/config" && method === "GET") {
    const installId = url.searchParams.get("install_id") || "";
    if (installId.length >= 8) await touchInstall(env, installId);
    const install = installId.length >= 8
      ? await env.CONFIG.get(`install:${installId}`, "json")
      : null;
    if (install?.banned) return err("banned", 403);
    const ent = installId.length >= 8
      ? await getEntitlement(env, installId)
      : { tier: "free", expires_at: null };
    const sources = await getSources(env);
    const list = ent.tier === "premium"
      ? [...(sources.premium || []), ...(sources.free || []).filter(u => !(sources.premium || []).includes(u))]
      : (sources.free || []);
    return json({
      tier: ent.tier,
      expires_at: ent.expires_at,
      sources: [...new Set(list)]
    });
  }

  if (path === "/api/me" && method === "GET") {
    const installId = url.searchParams.get("install_id") || "";
    if (installId.length < 8) return err("missing install_id");
    const ent = await getEntitlement(env, installId);
    return json({ install_id: installId, ...ent });
  }

  if (path === "/api/activate" && method === "POST") {
    const body = await request.json().catch(() => ({}));
    const { install_id: installId, code } = body;
    if (!installId || !code) return err("missing install_id or code");
    const normalized = String(code).trim().toUpperCase();
    const row = await env.CONFIG.get(`code:${normalized}`, "json");
    if (!row) return err("Mã kích hoạt không tồn tại", 404);
    if (row.revoked) return err("Mã kích hoạt đã bị thu hồi", 403);
    if (row.redeemed_by && row.redeemed_by !== installId) {
      return err("Mã kích hoạt đã được sử dụng trên thiết bị khác", 409);
    }
    await touchInstall(env, installId);
    const now = new Date().toISOString().replace("T", " ").slice(0, 19);
    row.redeemed_by = installId;
    row.redeemed_at = now;
    await env.CONFIG.put(`code:${normalized}`, JSON.stringify(row));
    await env.CONFIG.put(`entitlement:${installId}`, JSON.stringify({
      tier: row.tier, activated_at: now, expires_at: row.expires_at || null
    }));
    return json({ ok: true, tier: row.tier, expires_at: row.expires_at || null });
  }

  // ---------- Admin endpoints ----------

  if (path.startsWith("/api/admin/")) {
    if (!requireAdmin(request, env)) return err("unauthorized", 401);

    if (path === "/api/admin/sources" && method === "GET") {
      return json(await getSources(env));
    }

    if (path === "/api/admin/sources" && method === "PUT") {
      const body = await request.json().catch(() => null);
      if (!body || !Array.isArray(body.free) || !Array.isArray(body.premium)) {
        return err("expected {free: [...urls], premium: [...urls]}");
      }
      for (const u of [...body.free, ...body.premium]) {
        if (typeof u !== "string" || !u.startsWith("https://")) {
          return err("all sources must be https URLs");
        }
      }
      await env.CONFIG.put("sources", JSON.stringify({ free: body.free, premium: body.premium }));
      return json({ ok: true });
    }

    if (path === "/api/admin/installs" && method === "GET") {
      const keys = await env.CONFIG.list({ prefix: "install:", limit: 500 });
      const installs = [];
      for (const k of keys.keys) {
        const inst = await env.CONFIG.get(k.name, "json");
        if (!inst) continue;
        const ent = await env.CONFIG.get(`entitlement:${inst.id}`, "json");
        installs.push({
          ...inst,
          tier: ent?.tier || "free",
          expires_at: ent?.expires_at || null
        });
      }
      installs.sort((a, b) => (b.last_seen || "").localeCompare(a.last_seen || ""));
      return json({ installs });
    }

    const installMatch = path.match(/^\/api\/admin\/installs\/([^/]+)$/);
    if (installMatch && method === "PUT") {
      const body = await request.json().catch(() => ({}));
      const id = decodeURIComponent(installMatch[1]);
      const inst = await env.CONFIG.get(`install:${id}`, "json");
      if (inst) {
        if (body.note !== undefined) inst.note = body.note;
        if (body.banned !== undefined) inst.banned = body.banned ? 1 : 0;
        await env.CONFIG.put(`install:${id}`, JSON.stringify(inst));
      }
      if (body.tier !== undefined) {
        const now = new Date().toISOString().replace("T", " ").slice(0, 19);
        await env.CONFIG.put(`entitlement:${id}`, JSON.stringify({
          tier: body.tier, activated_at: now, expires_at: body.expires_at ?? null
        }));
      }
      return json({ ok: true });
    }

    if (path === "/api/admin/codes" && method === "GET") {
      const keys = await env.CONFIG.list({ prefix: "code:", limit: 500 });
      const codes = [];
      for (const k of keys.keys) {
        const c = await env.CONFIG.get(k.name, "json");
        if (c) codes.push({ code: k.name.slice(5), ...c });
      }
      codes.sort((a, b) => (b.created_at || "").localeCompare(a.created_at || ""));
      return json({ codes });
    }

    if (path === "/api/admin/codes" && method === "POST") {
      const body = await request.json().catch(() => ({}));
      const count = Math.min(Math.max(parseInt(body.count) || 1, 1), 100);
      const tier = body.tier === "free" ? "free" : "premium";
      const note = body.note || "";
      const expiresAt = body.expires_at || null;
      const codes = [];
      const now = new Date().toISOString().replace("T", " ").slice(0, 19);
      for (let i = 0; i < count; i++) {
        const code = genCode();
        codes.push(code);
        await env.CONFIG.put(`code:${code}`, JSON.stringify({
          tier, note, created_at: now, expires_at: expiresAt,
          redeemed_by: null, redeemed_at: null, revoked: 0
        }));
      }
      return json({ codes });
    }

    const revokeMatch = path.match(/^\/api\/admin\/codes\/([^/]+)\/revoke$/);
    if (revokeMatch && method === "POST") {
      const codeKey = `code:${decodeURIComponent(revokeMatch[1])}`;
      const c = await env.CONFIG.get(codeKey, "json");
      if (c) {
        c.revoked = 1;
        await env.CONFIG.put(codeKey, JSON.stringify(c));
      }
      return json({ ok: true });
    }

    if (path === "/api/admin/stats" && method === "GET") {
      const installKeys = await env.CONFIG.list({ prefix: "install:", limit: 1000 });
      const entKeys = await env.CONFIG.list({ prefix: "entitlement:", limit: 1000 });
      let premium = 0;
      for (const k of entKeys.keys) {
        const e = await env.CONFIG.get(k.name, "json");
        if (e?.tier === "premium") premium++;
      }
      const codeKeys = await env.CONFIG.list({ prefix: "code:", limit: 1000 });
      let codesAvail = 0;
      for (const k of codeKeys.keys) {
        const c = await env.CONFIG.get(k.name, "json");
        if (c && !c.redeemed_by && !c.revoked) codesAvail++;
      }
      return json({
        installs: installKeys.keys.length, premium, codes_available: codesAvail
      });
    }

    return err("not found", 404);
  }

  return err("not found", 404);
}

export default {
  async fetch(request, env, ctx) {
    const url = new URL(request.url);
    if (url.pathname.startsWith("/api/")) {
      try {
        return await handleApi(request, env, url);
      } catch (e) {
        return json({ error: "internal error" }, 500);
      }
    }
    return env.ASSETS.fetch(request);
  }
};
