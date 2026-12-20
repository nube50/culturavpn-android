const express = require("express");
const QRCode = require("qrcode");
const { getDb, withTransaction } = require("../db/database");
const { verifyToken, signToken, generateCouponCode } = require("../utils/crypto");
const otpProvider = require("../providers/otpProvider");
const customerService = require("../services/customerService");
const pointsService = require("../services/pointsService");
const glassService = require("../services/glassService");
const couponService = require("../services/couponService");
const analyticsService = require("../services/analyticsService");
const automationService = require("../services/automationService");
const eventListener = require("../services/eventListener");

function createLoyaltyRouter({ getIo, dataStore }) {
  const router = express.Router();

  function getClientIp(req) {
    const fwd = req.headers["x-forwarded-for"];
    if (typeof fwd === "string" && fwd.trim()) {
      return fwd.split(",")[0].trim();
    }
    return req.ip || req.socket?.remoteAddress || "";
  }

  function getBaseUrl(req) {
    if (process.env.LOYALTY_PUBLIC_URL) {
      return String(process.env.LOYALTY_PUBLIC_URL).replace(/\/+$/, "");
    }
    const proto = req.headers["x-forwarded-proto"] || req.protocol || "https";
    const host = req.headers["x-forwarded-host"] || req.get("host");
    return `${proto}://${host}`;
  }

  function requireCustomerAuth(req, res, next) {
    const auth = req.headers.authorization || "";
    const token = auth.startsWith("Bearer ") ? auth.slice(7).trim() : "";
    const parsed = verifyToken(token, "jwt");
    if (!parsed || !parsed.sub || parsed.role !== "customer") {
      return res.status(401).json({ error: "Sesión de cliente inválida o expirada" });
    }
    req.customerId = Number(parsed.sub);
    return next();
  }

  function optionalCustomerAuth(req, res, next) {
    const auth = req.headers.authorization || "";
    const token = auth.startsWith("Bearer ") ? auth.slice(7).trim() : "";
    const parsed = verifyToken(token, "jwt");
    if (parsed && parsed.sub && parsed.role === "customer") {
      req.customerId = Number(parsed.sub);
    }
    next();
  }

  function requirePosPin(req, res, next) {
    const cfg = dataStore ? (dataStore.getConfig() || {}) : {};
    const expectedPin = String(cfg.pin || process.env.POS_PIN || "1234");
    const provided = String(req.headers["x-pos-pin"] || req.query.pin || "").trim();
    if (!provided || provided !== expectedPin) {
      return res.status(401).json({ error: "PIN del POS requerido o incorrecto" });
    }
    return next();
  }

  // ==================== PÚBLICO / QR / AUTH OTP ====================

  router.post("/qr/resolve", optionalCustomerAuth, (req, res) => {
    try {
      const { token, mesaId, campaignCode, sourceType, deviceFingerprint, ref } = req.body || {};
      const result = customerService.resolveQrAndTrackSession({
        token,
        mesaId,
        campaignCode,
        sourceType: sourceType || "direct",
        deviceFingerprint: deviceFingerprint || req.headers["x-device-fp"] || "anon",
        ip: getClientIp(req),
        userAgent: req.headers["user-agent"] || "",
        authenticatedCustomerId: req.customerId || null,
        ref,
        dataStoreRef: dataStore
      });

      const io = getIo ? getIo() : null;
      if (result.linkedToMesa && result.mesaId && io) {
        io.emit("loyalty:table_updated", { mesaId: result.mesaId });
      }
      res.json(result);
    } catch (err) {
      res.status(err.status || 400).json({ error: err.message });
    }
  });

  router.post("/auth/request-otp", async (req, res) => {
    try {
      const { phone } = req.body || {};
      const result = await customerService.requestOtp({
        phone,
        ip: getClientIp(req)
      });
      res.json(result);
    } catch (err) {
      res.status(err.status || 400).json({ error: err.message });
    }
  });

  router.post("/auth/verify-otp", (req, res) => {
    try {
      const {
        phone,
        code,
        name,
        birthday,
        marketingConsent,
        privacyAccepted,
        referralCode,
        sessionUid,
        mesaId,
        ticketToken
      } = req.body || {};

      const result = customerService.verifyOtpAndAuthenticate({
        phone,
        code,
        name,
        birthday,
        marketingConsent: Boolean(marketingConsent),
        privacyAccepted: Boolean(privacyAccepted),
        referralCode,
        sessionUid,
        mesaId,
        ticketToken,
        ip: getClientIp(req),
        userAgent: req.headers["user-agent"] || "",
        dataStoreRef: dataStore
      });

      const io = getIo ? getIo() : null;
      if (result.linkedToMesa && io) {
        io.emit("loyalty:table_updated", { mesaId: result.linkedToMesa });
      }
      res.json(result);
    } catch (err) {
      res.status(err.status || 400).json({ error: err.message });
    }
  });

  // ==================== APP DEL CLIENTE (/me/*) ====================

  router.get("/me/dashboard", requireCustomerAuth, (req, res) => {
    try {
      res.json(customerService.getCustomerSummary(req.customerId, dataStore));
    } catch (err) {
      res.status(err.status || 500).json({ error: err.message });
    }
  });

  router.post("/me/select-subcuenta", requireCustomerAuth, (req, res) => {
    try {
      const { mesaId, cuentaId } = req.body || {};
      if (!mesaId) return res.status(400).json({ error: "mesaId es requerido" });
      const linkRes = customerService.linkCustomerToTable({
        mesaId: Number(mesaId),
        customerId: req.customerId,
        cuentaId: cuentaId !== undefined && cuentaId !== null && cuentaId !== "" ? Number(cuentaId) : null,
        linkedVia: "customer_select",
        dataStoreRef: dataStore
      });
      const io = getIo ? getIo() : null;
      if (io) io.emit("loyalty:table_updated", { mesaId: Number(mesaId) });
      res.json({
        ok: true,
        attributedOrders: linkRes.attributedOrders || [],
        dashboard: customerService.getCustomerSummary(req.customerId, dataStore)
      });
    } catch (err) {
      res.status(err.status || 400).json({ error: err.message });
    }
  });

  router.get("/me/glasses", requireCustomerAuth, (req, res) => {
    try {
      res.json(glassService.getCustomerGlasses(req.customerId));
    } catch (err) {
      res.status(500).json({ error: err.message });
    }
  });

  router.get("/me/coupons", requireCustomerAuth, (req, res) => {
    try {
      res.json(couponService.listCustomerCoupons(req.customerId));
    } catch (err) {
      res.status(500).json({ error: err.message });
    }
  });

  router.get("/me/rewards", requireCustomerAuth, (req, res) => {
    try {
      const db = getDb();
      const rewards = db.prepare("SELECT * FROM rewards_catalog WHERE active = 1 ORDER BY points_cost ASC").all();
      const balance = pointsService.getBalance(req.customerId);
      res.json({ rewards, balance });
    } catch (err) {
      res.status(500).json({ error: err.message });
    }
  });

  router.post("/me/rewards/:id/redeem", requireCustomerAuth, (req, res) => {
    try {
      const idempotencyKey = req.headers["idempotency-key"] || req.body?.idempotencyKey || `redeem:${req.customerId}:${req.params.id}:${Date.now()}`;
      const result = pointsService.redeemReward({
        customerId: req.customerId,
        rewardId: req.params.id,
        idempotencyKey: String(idempotencyKey)
      });
      res.json(result);
    } catch (err) {
      res.status(err.status || 400).json({ error: err.message });
    }
  });

  router.get("/me/tier", requireCustomerAuth, (req, res) => {
    try {
      const summary = customerService.getCustomerSummary(req.customerId);
      res.json({ current: summary.customer.tier, ...summary.tiers });
    } catch (err) {
      res.status(err.status || 500).json({ error: err.message });
    }
  });

  router.put("/me/profile", requireCustomerAuth, (req, res) => {
    try {
      const summary = customerService.updateCustomerProfile(
        req.customerId,
        req.body || {},
        getClientIp(req),
        req.headers["user-agent"] || ""
      );
      res.json(summary);
    } catch (err) {
      res.status(err.status || 400).json({ error: err.message });
    }
  });

  router.post("/me/claim-ticket", requireCustomerAuth, (req, res) => {
    try {
      const { token, ventaId } = req.body || {};
      let targetVentaId = ventaId;
      if (token) {
        const parsed = verifyToken(token, "hmac");
        if (!parsed || parsed.kind !== "ticket") {
          return res.status(400).json({ error: "Token de ticket inválido o expirado" });
        }
        targetVentaId = parsed.ventaId;
      }
      if (!targetVentaId) {
        return res.status(400).json({ error: "Token o ID de venta requerido" });
      }
      const result = eventListener.claimUnclaimedOrder(req.customerId, targetVentaId, dataStore);
      res.json(result);
    } catch (err) {
      res.status(err.status || 400).json({ error: err.message });
    }
  });

  router.post("/me/notifications/read", requireCustomerAuth, (req, res) => {
    try {
      const db = getDb();
      const nowIso = new Date().toISOString();
      db.prepare("UPDATE customer_notifications SET read_at = ? WHERE customer_id = ? AND read_at IS NULL").run(nowIso, req.customerId);
      res.json({ ok: true });
    } catch (err) {
      res.status(500).json({ error: err.message });
    }
  });

  router.post("/me/nps", requireCustomerAuth, (req, res) => {
    try {
      const { orderId, score, comment } = req.body || {};
      const numScore = Number(score);
      if (!orderId || !Number.isInteger(numScore) || numScore < 1 || numScore > 10) {
        return res.status(400).json({ error: "Calificación entre 1 y 10 requerida" });
      }
      const db = getDb();
      const ord = db.prepare("SELECT * FROM loyalty_orders WHERE id = ? AND customer_id = ?").get(Number(orderId), req.customerId);
      if (!ord) {
        return res.status(404).json({ error: "Orden no encontrada" });
      }
      db.prepare(`
        INSERT OR IGNORE INTO customer_surveys (customer_id, order_id, score, comment, created_at)
        VALUES (?, ?, ?, ?, ?)
      `).run(req.customerId, ord.id, numScore, String(comment || "").slice(0, 500), new Date().toISOString());
      res.json({ ok: true });
    } catch (err) {
      res.status(500).json({ error: err.message });
    }
  });

  // ==================== INTERNOS POS (MESERO / CAJA) ====================

  router.get("/pos/tables-summary", requirePosPin, (req, res) => {
    try {
      res.json({ tables: customerService.getAllActiveTablesSummary() });
    } catch (err) {
      res.status(500).json({ error: err.message });
    }
  });

  router.get("/pos/table/:mesaId", requirePosPin, (req, res) => {
    try {
      const customers = customerService.getTableCustomers(req.params.mesaId);
      const unclaimedOrders = customerService.getTableUnclaimedOrders(req.params.mesaId);
      res.json({ mesaId: Number(req.params.mesaId), customers, unclaimedOrders });
    } catch (err) {
      res.status(500).json({ error: err.message });
    }
  });

  router.post("/pos/table/:mesaId/link", requirePosPin, (req, res) => {
    try {
      const { customerId, cuentaId } = req.body || {};
      const result = customerService.linkCustomerToTable({
        mesaId: req.params.mesaId,
        customerId,
        cuentaId: cuentaId || null,
        linkedVia: "pos_manual",
        dataStoreRef: dataStore
      });
      const io = getIo ? getIo() : null;
      if (io) io.emit("loyalty:table_updated", { mesaId: Number(req.params.mesaId) });
      res.json(result);
    } catch (err) {
      res.status(err.status || 400).json({ error: err.message });
    }
  });

  router.post("/pos/orders/:posSaleId/assign", requirePosPin, (req, res) => {
    try {
      const { customerId } = req.body || {};
      if (!customerId) return res.status(400).json({ error: "customerId requerido" });
      const result = eventListener.claimUnclaimedOrder(Number(customerId), req.params.posSaleId, dataStore);
      const io = getIo ? getIo() : null;
      if (io && result.order?.mesa_id) {
        io.emit("loyalty:table_updated", { mesaId: Number(result.order.mesa_id) });
      }
      res.json(result);
    } catch (err) {
      res.status(err.status || 400).json({ error: err.message });
    }
  });

  router.delete("/pos/table/:mesaId/link/:customerId", requirePosPin, (req, res) => {
    try {
      const result = customerService.unlinkCustomerFromTable(req.params.mesaId, req.params.customerId);
      const io = getIo ? getIo() : null;
      if (io) io.emit("loyalty:table_updated", { mesaId: Number(req.params.mesaId) });
      res.json(result);
    } catch (err) {
      res.status(500).json({ error: err.message });
    }
  });

  router.get("/pos/customers/search", requirePosPin, (req, res) => {
    try {
      res.json({ customers: customerService.searchCustomers(req.query.q || "") });
    } catch (err) {
      res.status(500).json({ error: err.message });
    }
  });

  router.post("/pos/coupons/validate", requirePosPin, (req, res) => {
    try {
      const { code } = req.body || {};
      res.json(couponService.validateCoupon(code));
    } catch (err) {
      res.status(400).json({ error: err.message });
    }
  });

  router.post("/pos/coupons/redeem", requirePosPin, (req, res) => {
    try {
      const { code, mesaId, ventaId, actor } = req.body || {};
      const idempotencyKey = req.headers["idempotency-key"] || req.body?.idempotencyKey || null;
      const result = couponService.redeemCoupon({
        code,
        idempotencyKey,
        mesaId,
        ventaId,
        actor: actor || "pos"
      });
      const io = getIo ? getIo() : null;
      if (io) {
        if (mesaId) io.emit("loyalty:table_updated", { mesaId: Number(mesaId) });
        if (result.coupon?.customer_id) {
          eventListener.emitToCustomer(result.coupon.customer_id, "loyalty:coupon_redeemed", result.coupon);
        }
      }
      res.json(result);
    } catch (err) {
      res.status(err.status || 400).json({ error: err.message });
    }
  });

  router.post("/pos/links/generate", requirePosPin, async (req, res) => {
    try {
      const { mesaId, label, ttlHours } = req.body || {};
      const ttlSeconds = ttlHours ? Number(ttlHours) * 3600 : 60 * 60 * 24 * 7;
      const token = signToken(
        {
          kind: "custom_link",
          mesaId: mesaId ? Number(mesaId) : null,
          label: String(label || "enlace_pos").slice(0, 60)
        },
        ttlSeconds,
        "hmac"
      );
      const url = `${getBaseUrl(req)}/club?t=${encodeURIComponent(token)}`;
      const qrSvg = await QRCode.toString(url, { type: "svg", margin: 1, width: 220 });
      res.json({ url, token, qrSvg });
    } catch (err) {
      res.status(500).json({ error: err.message });
    }
  });

  router.get("/pos/qr/mesa/:mesaId", requirePosPin, async (req, res) => {
    try {
      const mesaId = Number(req.params.mesaId);
      const token = signToken({ kind: "mesa", mesaId }, null, "hmac");
      const url = `${getBaseUrl(req)}/club?t=${encodeURIComponent(token)}`;
      const qrSvg = await QRCode.toString(url, { type: "svg", margin: 1, width: 240 });
      res.json({ mesaId, url, token, qrSvg });
    } catch (err) {
      res.status(500).json({ error: err.message });
    }
  });

  router.get("/pos/qr/ticket/:ventaId", requirePosPin, async (req, res) => {
    try {
      const ventaId = String(req.params.ventaId);
      const mesaId = req.query.mesaId ? Number(req.query.mesaId) : null;
      const token = signToken({ kind: "ticket", ventaId, mesaId }, 60 * 60 * 24, "hmac");
      const url = `${getBaseUrl(req)}/club?t=${encodeURIComponent(token)}`;
      const qrSvg = await QRCode.toString(url, { type: "svg", margin: 1, width: 240 });
      res.json({ ventaId, url, token, qrSvg, expiresInHours: 24 });
    } catch (err) {
      res.status(500).json({ error: err.message });
    }
  });

  // ==================== ADMINISTRACIÓN ====================

  router.get("/admin/overview", requirePosPin, (req, res) => {
    try {
      res.json(analyticsService.getAdminOverview());
    } catch (err) {
      res.status(500).json({ error: err.message });
    }
  });

  router.get("/admin/customers", requirePosPin, (req, res) => {
    try {
      res.json({ customers: customerService.searchCustomers(req.query.q || "") });
    } catch (err) {
      res.status(500).json({ error: err.message });
    }
  });

  router.get("/admin/customers/:id/ledger", requirePosPin, (req, res) => {
    try {
      const summary = customerService.getCustomerSummary(req.params.id);
      res.json(summary);
    } catch (err) {
      res.status(err.status || 404).json({ error: err.message });
    }
  });

  router.post("/admin/points/adjust", requirePosPin, (req, res) => {
    try {
      const { customerId, pointsDelta, reason } = req.body || {};
      const idempotencyKey = req.headers["idempotency-key"] || req.body?.idempotencyKey;
      const result = pointsService.adjustPoints({ customerId, pointsDelta, reason, idempotencyKey, actor: "admin" });
      res.json(result);
    } catch (err) {
      res.status(err.status || 400).json({ error: err.message });
    }
  });

  router.post("/admin/points/:id/reverse", requirePosPin, (req, res) => {
    try {
      const result = pointsService.reverseEntry(req.params.id, req.body?.reason || "Reversión manual", "admin");
      res.json(result);
    } catch (err) {
      res.status(err.status || 400).json({ error: err.message });
    }
  });

  router.post("/admin/glass-ledger/:id/reverse", requirePosPin, (req, res) => {
    try {
      const result = glassService.reverseGlassEntry(req.params.id, req.body?.reason || "Reversión manual", "admin");
      res.json(result);
    } catch (err) {
      res.status(err.status || 400).json({ error: err.message });
    }
  });

  // Campañas de Vaso CRUD
  router.get("/admin/glass-campaigns", requirePosPin, (req, res) => {
    try {
      const rows = getDb().prepare("SELECT * FROM glass_campaigns ORDER BY id DESC").all();
      res.json({ campaigns: rows });
    } catch (err) {
      res.status(500).json({ error: err.message });
    }
  });

  router.post("/admin/glass-campaigns", requirePosPin, (req, res) => {
    try {
      const b = req.body || {};
      if (!b.name || !b.rewardTitle) {
        return res.status(400).json({ error: "Nombre y premio son obligatorios" });
      }
      const now = new Date().toISOString();
      const db = getDb();
      const info = db.prepare(`
        INSERT INTO glass_campaigns (
          name, description, trigger_type, trigger_config_json,
          segments_per_unit, max_segments_per_day, total_segments,
          reward_title, reward_description, reward_type, reward_value,
          coupon_expiry_days, valid_from, valid_until, attribution_window_hours,
          reset_on_complete, active, created_at, updated_at
        ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
      `).run(
        String(b.name).trim(),
        String(b.description || "").trim(),
        b.triggerType || "category",
        JSON.stringify(b.triggerConfig || {}),
        Math.max(1, Number(b.segmentsPerUnit || 1)),
        Math.max(1, Number(b.maxSegmentsPerDay || 6)),
        Math.max(1, Number(b.totalSegments || 10)),
        String(b.rewardTitle).trim(),
        String(b.rewardDescription || "").trim(),
        b.rewardType || "free_product",
        Number(b.rewardValue || 0),
        Math.max(1, Number(b.couponExpiryDays || 30)),
        b.validFrom || now,
        b.validUntil || null,
        Math.max(1, Number(b.attributionWindowHours || 24)),
        b.resetOnComplete === false ? 0 : 1,
        b.active === false ? 0 : 1,
        now,
        now
      );
      res.status(201).json({ campaign: db.prepare("SELECT * FROM glass_campaigns WHERE id = ?").get(info.lastInsertRowid) });
    } catch (err) {
      res.status(400).json({ error: err.message });
    }
  });

  router.put("/admin/glass-campaigns/:id", requirePosPin, (req, res) => {
    try {
      const db = getDb();
      const existing = db.prepare("SELECT * FROM glass_campaigns WHERE id = ?").get(Number(req.params.id));
      if (!existing) return res.status(404).json({ error: "Campaña no encontrada" });
      const b = req.body || {};
      const now = new Date().toISOString();
      db.prepare(`
        UPDATE glass_campaigns SET
          name = ?, description = ?, trigger_type = ?, trigger_config_json = ?,
          segments_per_unit = ?, max_segments_per_day = ?, total_segments = ?,
          reward_title = ?, reward_description = ?, reward_type = ?, reward_value = ?,
          coupon_expiry_days = ?, valid_from = ?, valid_until = ?, attribution_window_hours = ?,
          reset_on_complete = ?, active = ?, updated_at = ?
        WHERE id = ?
      `).run(
        b.name !== undefined ? String(b.name).trim() : existing.name,
        b.description !== undefined ? String(b.description).trim() : existing.description,
        b.triggerType || existing.trigger_type,
        b.triggerConfig !== undefined ? JSON.stringify(b.triggerConfig) : existing.trigger_config_json,
        b.segmentsPerUnit !== undefined ? Math.max(1, Number(b.segmentsPerUnit)) : existing.segments_per_unit,
        b.maxSegmentsPerDay !== undefined ? Math.max(1, Number(b.maxSegmentsPerDay)) : existing.max_segments_per_day,
        b.totalSegments !== undefined ? Math.max(1, Number(b.totalSegments)) : existing.total_segments,
        b.rewardTitle !== undefined ? String(b.rewardTitle).trim() : existing.reward_title,
        b.rewardDescription !== undefined ? String(b.rewardDescription).trim() : existing.reward_description,
        b.rewardType || existing.reward_type,
        b.rewardValue !== undefined ? Number(b.rewardValue) : existing.reward_value,
        b.couponExpiryDays !== undefined ? Number(b.couponExpiryDays) : existing.coupon_expiry_days,
        b.validFrom !== undefined ? b.validFrom : existing.valid_from,
        b.validUntil !== undefined ? b.validUntil : existing.valid_until,
        b.attributionWindowHours !== undefined ? Number(b.attributionWindowHours) : existing.attribution_window_hours,
        b.resetOnComplete !== undefined ? (b.resetOnComplete ? 1 : 0) : existing.reset_on_complete,
        b.active !== undefined ? (b.active ? 1 : 0) : existing.active,
        now,
        existing.id
      );
      res.json({ campaign: db.prepare("SELECT * FROM glass_campaigns WHERE id = ?").get(existing.id) });
    } catch (err) {
      res.status(400).json({ error: err.message });
    }
  });

  // Reglas de Puntos
  router.get("/admin/point-rules", requirePosPin, (req, res) => {
    res.json({ rules: pointsService.getPointRules() });
  });

  router.put("/admin/point-rules", requirePosPin, (req, res) => {
    try {
      const db = getDb();
      const merged = { ...pointsService.getPointRules(db), ...(req.body || {}) };
      db.prepare(`
        INSERT INTO loyalty_settings (key, value_json, updated_at) VALUES ("point_rules", ?, ?)
        ON CONFLICT(key) DO UPDATE SET value_json = excluded.value_json, updated_at = excluded.updated_at
      `).run(JSON.stringify(merged), new Date().toISOString());
      res.json({ rules: merged });
    } catch (err) {
      res.status(400).json({ error: err.message });
    }
  });

  // Catálogo de Recompensas CRUD
  router.get("/admin/rewards", requirePosPin, (req, res) => {
    const rows = getDb().prepare("SELECT * FROM rewards_catalog ORDER BY points_cost ASC").all();
    res.json({ rewards: rows });
  });

  router.post("/admin/rewards", requirePosPin, (req, res) => {
    try {
      const b = req.body || {};
      if (!b.name || !b.pointsCost) return res.status(400).json({ error: "Nombre y costo en puntos obligatorios" });
      const now = new Date().toISOString();
      const db = getDb();
      const info = db.prepare(`
        INSERT INTO rewards_catalog (
          name, description, category, points_cost, reward_type, reward_value,
          coupon_expiry_days, stock, min_tier_order, image_emoji, active, created_at, updated_at
        ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
      `).run(
        String(b.name).trim(),
        String(b.description || "").trim(),
        b.category || "bebidas",
        Math.max(1, Number(b.pointsCost)),
        b.rewardType || "free_product",
        Number(b.rewardValue || 0),
        Math.max(1, Number(b.couponExpiryDays || 30)),
        b.stock !== undefined && b.stock !== null && b.stock !== "" ? Number(b.stock) : null,
        Number(b.minTierOrder || 0),
        b.imageEmoji || "🍺",
        b.active === false ? 0 : 1,
        now,
        now
      );
      res.status(201).json({ reward: db.prepare("SELECT * FROM rewards_catalog WHERE id = ?").get(info.lastInsertRowid) });
    } catch (err) {
      res.status(400).json({ error: err.message });
    }
  });

  router.put("/admin/rewards/:id", requirePosPin, (req, res) => {
    try {
      const db = getDb();
      const ex = db.prepare("SELECT * FROM rewards_catalog WHERE id = ?").get(Number(req.params.id));
      if (!ex) return res.status(404).json({ error: "Recompensa no encontrada" });
      const b = req.body || {};
      const now = new Date().toISOString();
      db.prepare(`
        UPDATE rewards_catalog SET
          name = ?, description = ?, category = ?, points_cost = ?, reward_type = ?,
          reward_value = ?, coupon_expiry_days = ?, stock = ?, min_tier_order = ?,
          image_emoji = ?, active = ?, updated_at = ?
        WHERE id = ?
      `).run(
        b.name !== undefined ? String(b.name).trim() : ex.name,
        b.description !== undefined ? String(b.description).trim() : ex.description,
        b.category || ex.category,
        b.pointsCost !== undefined ? Math.max(1, Number(b.pointsCost)) : ex.points_cost,
        b.rewardType || ex.reward_type,
        b.rewardValue !== undefined ? Number(b.rewardValue) : ex.reward_value,
        b.couponExpiryDays !== undefined ? Number(b.couponExpiryDays) : ex.coupon_expiry_days,
        b.stock !== undefined ? (b.stock === null || b.stock === "" ? null : Number(b.stock)) : ex.stock,
        b.minTierOrder !== undefined ? Number(b.minTierOrder) : ex.min_tier_order,
        b.imageEmoji || ex.image_emoji,
        b.active !== undefined ? (b.active ? 1 : 0) : ex.active,
        now,
        ex.id
      );
      res.json({ reward: db.prepare("SELECT * FROM rewards_catalog WHERE id = ?").get(ex.id) });
    } catch (err) {
      res.status(400).json({ error: err.message });
    }
  });

  // Tiers
  router.get("/admin/tiers", requirePosPin, (req, res) => {
    const rows = getDb().prepare("SELECT * FROM loyalty_tiers ORDER BY sort_order ASC").all();
    res.json({ tiers: rows });
  });

  router.put("/admin/tiers/:id", requirePosPin, (req, res) => {
    try {
      const db = getDb();
      const ex = db.prepare("SELECT * FROM loyalty_tiers WHERE id = ?").get(Number(req.params.id));
      if (!ex) return res.status(404).json({ error: "Tier no encontrado" });
      const b = req.body || {};
      db.prepare(`
        UPDATE loyalty_tiers SET
          name = ?, min_lifetime_points = ?, min_lifetime_spent = ?, points_multiplier = ?,
          benefits_json = ?, badge_color = ?, active = ?
        WHERE id = ?
      `).run(
        b.name !== undefined ? String(b.name).trim() : ex.name,
        b.minLifetimePoints !== undefined ? Number(b.minLifetimePoints) : ex.min_lifetime_points,
        b.minLifetimeSpent !== undefined ? Number(b.minLifetimeSpent) : ex.min_lifetime_spent,
        b.pointsMultiplier !== undefined ? Number(b.pointsMultiplier) : ex.points_multiplier,
        b.benefits !== undefined ? JSON.stringify(b.benefits) : ex.benefits_json,
        b.badgeColor || ex.badge_color,
        b.active !== undefined ? (b.active ? 1 : 0) : ex.active,
        ex.id
      );
      res.json({ tier: db.prepare("SELECT * FROM loyalty_tiers WHERE id = ?").get(ex.id) });
    } catch (err) {
      res.status(400).json({ error: err.message });
    }
  });

  // Campañas QR / Enlaces
  router.get("/admin/qr-campaigns", requirePosPin, async (req, res) => {
    try {
      const rows = getDb().prepare("SELECT * FROM loyalty_qr_campaigns ORDER BY id DESC").all();
      const base = getBaseUrl(req);
      const campaigns = await Promise.all(
        rows.map(async (r) => {
          const token = signToken({ kind: "campaign", code: r.code, sourceType: r.source_type, mesaId: r.mesa_id }, null, "hmac");
          const url = `${base}/club?t=${encodeURIComponent(token)}`;
          const qrSvg = await QRCode.toString(url, { type: "svg", margin: 1, width: 180 });
          return { ...r, url, qrSvg };
        })
      );
      res.json({ campaigns });
    } catch (err) {
      res.status(500).json({ error: err.message });
    }
  });

  router.post("/admin/qr-campaigns", requirePosPin, async (req, res) => {
    try {
      const b = req.body || {};
      if (!b.name) return res.status(400).json({ error: "Nombre de campaña QR obligatorio" });
      const code = (b.code ? String(b.code).trim().toUpperCase().replace(/[^A-Z0-9_-]/g, "") : "") || generateCouponCode("EVT");
      const db = getDb();
      const now = new Date().toISOString();
      const info = db.prepare(`
        INSERT INTO loyalty_qr_campaigns (code, name, description, source_type, mesa_id, bonus_points, expires_at, max_uses, active, created_at)
        VALUES (?, ?, ?, ?, ?, ?, ?, ?, 1, ?)
      `).run(
        code,
        String(b.name).trim(),
        String(b.description || "").trim(),
        b.sourceType || "qr_campaign",
        b.mesaId ? Number(b.mesaId) : null,
        Math.max(0, Number(b.bonusPoints || 0)),
        b.expiresAt || null,
        b.maxUses ? Number(b.maxUses) : null,
        now
      );
      const row = db.prepare("SELECT * FROM loyalty_qr_campaigns WHERE id = ?").get(info.lastInsertRowid);
      const token = signToken({ kind: "campaign", code: row.code, sourceType: row.source_type, mesaId: row.mesa_id }, null, "hmac");
      const url = `${getBaseUrl(req)}/club?t=${encodeURIComponent(token)}`;
      const qrSvg = await QRCode.toString(url, { type: "svg", margin: 1, width: 220 });
      res.status(201).json({ campaign: { ...row, url, qrSvg } });
    } catch (err) {
      res.status(400).json({ error: err.message });
    }
  });

  router.put("/admin/qr-campaigns/:id", requirePosPin, (req, res) => {
    try {
      const db = getDb();
      const ex = db.prepare("SELECT * FROM loyalty_qr_campaigns WHERE id = ?").get(Number(req.params.id));
      if (!ex) return res.status(404).json({ error: "Campaña QR no encontrada" });
      const b = req.body || {};
      db.prepare(`
        UPDATE loyalty_qr_campaigns SET active = ?, expires_at = ?, bonus_points = ? WHERE id = ?
      `).run(
        b.active !== undefined ? (b.active ? 1 : 0) : ex.active,
        b.expiresAt !== undefined ? b.expiresAt : ex.expires_at,
        b.bonusPoints !== undefined ? Number(b.bonusPoints) : ex.bonus_points,
        ex.id
      );
      res.json({ campaign: db.prepare("SELECT * FROM loyalty_qr_campaigns WHERE id = ?").get(ex.id) });
    } catch (err) {
      res.status(400).json({ error: err.message });
    }
  });

  // Cupones Admin
  router.get("/admin/coupons", requirePosPin, (req, res) => {
    const db = getDb();
    couponService.syncExpiredCoupons(db);
    const rows = db.prepare(`
      SELECT cp.*, c.name AS customer_name, c.phone_last4
      FROM coupons cp
      INNER JOIN loyalty_customers c ON c.id = cp.customer_id
      ORDER BY cp.created_at DESC
      LIMIT 100
    `).all();
    res.json({ coupons: rows });
  });

  router.post("/admin/coupons/:id/revoke", requirePosPin, (req, res) => {
    try {
      const coupon = couponService.revokeCoupon(req.params.id, req.body?.reason || "Revocado por admin");
      res.json({ coupon });
    } catch (err) {
      res.status(err.status || 400).json({ error: err.message });
    }
  });

  // Automatizaciones y OTP
  router.get("/admin/automations", requirePosPin, (req, res) => {
    const db = getDb();
    const jobs = db.prepare("SELECT * FROM automation_configs ORDER BY job_key ASC").all();
    const dispatches = db.prepare(`
      SELECT ad.*, c.name AS customer_name
      FROM automation_dispatches ad
      INNER JOIN loyalty_customers c ON c.id = ad.customer_id
      ORDER BY ad.created_at DESC LIMIT 30
    `).all();
    res.json({ jobs, dispatches });
  });

  router.put("/admin/automations/:jobKey", requirePosPin, (req, res) => {
    try {
      const db = getDb();
      const ex = db.prepare("SELECT * FROM automation_configs WHERE job_key = ?").get(req.params.jobKey);
      if (!ex) return res.status(404).json({ error: "Job no encontrado" });
      const b = req.body || {};
      db.prepare(`
        UPDATE automation_configs SET enabled = ?, config_json = ?, updated_at = ? WHERE job_key = ?
      `).run(
        b.enabled !== undefined ? (b.enabled ? 1 : 0) : ex.enabled,
        b.config !== undefined ? JSON.stringify(b.config) : ex.config_json,
        new Date().toISOString(),
        ex.job_key
      );
      res.json({ job: db.prepare("SELECT * FROM automation_configs WHERE job_key = ?").get(ex.job_key) });
    } catch (err) {
      res.status(400).json({ error: err.message });
    }
  });

  router.post("/admin/automations", requirePosPin, (req, res) => {
    try {
      const db = getDb();
      const b = req.body || {};
      const jobKey = String(b.job_key || "").trim();
      const name = String(b.name || "").trim();
      if (!jobKey || !name) {
        return res.status(400).json({ error: "job_key y name son obligatorios" });
      }
      const ex = db.prepare("SELECT * FROM automation_configs WHERE job_key = ?").get(jobKey);
      if (ex) return res.status(409).json({ error: "Ya existe un job con esa clave" });
      const nowIso = new Date().toISOString();
      db.prepare(`
        INSERT INTO automation_configs (job_key, name, enabled, config_json, updated_at)
        VALUES (?, ?, 1, ?, ?)
      `).run(jobKey, name, JSON.stringify(b.config || {}), nowIso);
      const created = db.prepare("SELECT * FROM automation_configs WHERE job_key = ?").get(jobKey);
      res.status(201).json({ job: created });
    } catch (err) {
      res.status(400).json({ error: err.message });
    }
  });

  router.post("/admin/automations/preview", requirePosPin, (req, res) => {
    try {
      const db = getDb();
      const b = req.body || {};
      const triggerType = b.trigger_type;
      const triggerConfig = b.trigger_config || {};
      if (!triggerType) {
        return res.status(400).json({ error: "trigger_type es requerido" });
      }
      const now = new Date();
      const result = automationService.previewJob(triggerType, triggerConfig, db, now);
      res.json(result);
    } catch (err) {
      res.status(400).json({ error: err.message });
    }
  });

  router.post("/admin/automations/run", requirePosPin, (req, res) => {
    try {
      const summary = automationService.runAllJobs({ onlyJob: req.body?.jobKey || null });
      res.json({ ok: true, summary });
    } catch (err) {
      res.status(500).json({ error: err.message });
    }
  });

  router.get("/admin/otp-config", requirePosPin, (req, res) => {
    const cfg = otpProvider.getOtpConfig();
    res.json({
      config: {
        ...cfg,
        whatsappToken: cfg.whatsappToken ? "***CONFIGURADO***" : "",
        twilioAuthToken: cfg.twilioAuthToken ? "***CONFIGURADO***" : "",
        webhookSecret: cfg.webhookSecret ? "***CONFIGURADO***" : ""
      }
    });
  });

  router.put("/admin/otp-config", requirePosPin, (req, res) => {
    try {
      const db = getDb();
      const current = otpProvider.getOtpConfig();
      const b = req.body || {};
      const next = {
        provider: b.provider || current.provider,
        defaultCountry: b.defaultCountry || current.defaultCountry || "+57",
        whatsappPhoneNumberId: b.whatsappPhoneNumberId !== undefined ? b.whatsappPhoneNumberId : current.whatsappPhoneNumberId,
        whatsappToken: b.whatsappToken && b.whatsappToken !== "***CONFIGURADO***" ? b.whatsappToken : current.whatsappToken,
        whatsappTemplateName: b.whatsappTemplateName !== undefined ? b.whatsappTemplateName : current.whatsappTemplateName,
        twilioAccountSid: b.twilioAccountSid !== undefined ? b.twilioAccountSid : current.twilioAccountSid,
        twilioAuthToken: b.twilioAuthToken && b.twilioAuthToken !== "***CONFIGURADO***" ? b.twilioAuthToken : current.twilioAuthToken,
        twilioFrom: b.twilioFrom !== undefined ? b.twilioFrom : current.twilioFrom,
        webhookUrl: b.webhookUrl !== undefined ? b.webhookUrl : current.webhookUrl,
        webhookSecret: b.webhookSecret && b.webhookSecret !== "***CONFIGURADO***" ? b.webhookSecret : current.webhookSecret
      };
      db.prepare(`
        INSERT INTO loyalty_settings (key, value_json, updated_at) VALUES ("otp_provider", ?, ?)
        ON CONFLICT(key) DO UPDATE SET value_json = excluded.value_json, updated_at = excluded.updated_at
      `).run(JSON.stringify(next), new Date().toISOString());
      res.json({ ok: true, provider: next.provider });
    } catch (err) {
      res.status(400).json({ error: err.message });
    }
  });

  return router;
}

module.exports = createLoyaltyRouter;
