
const { getDb, withTransaction } = require("../db/database");
const pointsService = require("./pointsService");
const couponService = require("./couponService");
const { decryptPII } = require("../utils/crypto");
const otpProvider = require("../providers/otpProvider");
const { getFechaColombia } = require("../../../core/utils/fecha");

let intervalRef = null;

function renderTemplate(template, customer, payload = {}) {
  if (!template) return template;
  return template
    .replace(/\{\{nombre\}\}/g, customer?.name || '')
    .replace(/\{\{puntos\}\}/g, Number(payload.points || customer?.pointsBalance || 0).toLocaleString('es-CO'))
    .replace(/\{\{cup[oó]n\}\}/g, payload.couponCode || '')
    .replace(/\{\{mesa\}\}/g, payload.mesaNumero || '')
    .replace(/\{\{puntos_balance\}\}/g, Number(customer?.pointsBalance || 0).toLocaleString('es-CO'))
    .replace(/\{\{tier\}\}/g, customer?.tierName || '')
    .replace(/\{\{telefono\}\}/g, customer?.phoneMasked || '');
}

function dispatchOnce({ jobKey, idempotencyKey, customer, title, message, payload = {}, sendExternal = false }) {
  const db = getDb();
  const existing = db.prepare("SELECT id FROM automation_dispatches WHERE idempotency_key = ?").get(idempotencyKey);
  if (existing) return false;

  // Renderizar variables en título y mensaje
  const renderedTitle = renderTemplate(title, customer, payload);
  const renderedMessage = renderTemplate(message, customer, payload);

  const nowIso = new Date().toISOString();
  db.prepare(`
    INSERT INTO automation_dispatches (idempotency_key, job_key, customer_id, channel, status, payload_json, created_at)
    VALUES (?, ?, ?, 'in_app', 'sent', ?, ?)
  `).run(idempotencyKey, jobKey, customer.id, JSON.stringify(payload), nowIso);

  db.prepare(`
    INSERT INTO customer_notifications (customer_id, type, title, message, payload_json, channel, created_at)
    VALUES (?, ?, ?, ?, ?, 'in_app', ?)
  `).run(customer.id, `auto_${jobKey}`, renderedTitle, renderedMessage, JSON.stringify(payload), nowIso);

  if (sendExternal && customer.marketing_consent && customer.phone_enc) {
    const phone = decryptPII(customer.phone_enc);
    if (phone) {
      otpProvider.sendMessage({ phoneE164: phone, title: renderedTitle, message: renderedMessage }).catch(() => {});
    }
  }
  return true;
}

function classifyRfm(recencyDays, visits, totalSpent) {
  if (recencyDays === null) return "Nuevos sin compra";
  if (recencyDays <= 14 && visits >= 4 && totalSpent >= 150000) return "Champions";
  if (recencyDays <= 21 && visits >= 2) return "Leales";
  if (recencyDays <= 14 && visits === 1) return "Nuevos";
  if (recencyDays > 60) return "Dormidos";
  if (recencyDays >= 30) return "En Riesgo";
  return "Potenciales";
}

function previewJob(triggerType, triggerConfig, db, now) {
  let targets = [];

  switch (triggerType) {
    case "inactivity": {
      const days = Number(triggerConfig.inactiveDays || 30);
      const cutoff = new Date(now.getTime() - days * 86400000).toISOString();
      targets = db.prepare(`
        SELECT id FROM loyalty_customers
        WHERE last_visit_at IS NOT NULL AND last_visit_at <= ?
      `).all(cutoff);
      break;
    }
    case "birthday": {
      const todayCol = new Date().toLocaleString('sv-SE', { timeZone: 'America/Bogota' }).split(' ')[0];
      const mmdd = todayCol.slice(5, 10);
      targets = db.prepare(`
        SELECT id FROM loyalty_customers
        WHERE birthday IS NOT NULL AND substr(birthday, 6, 5) = ?
      `).all(mmdd);
      break;
    }
    case "spend_threshold": {
      const minSpent = Number(triggerConfig.minSpent || 100000);
      targets = db.prepare(`
        SELECT id FROM loyalty_customers
        WHERE total_spent >= ?
      `).all(minSpent);
      break;
    }
    case "rfm_segment": {
      const segment = triggerConfig.rfmSegment;
      if (segment) {
        const allCustomers = db.prepare("SELECT * FROM loyalty_customers WHERE status = 'active'").all();
        targets = allCustomers.filter((c) => {
          const recencyDays = c.last_visit_at
            ? Math.floor((now.getTime() - new Date(c.last_visit_at).getTime()) / 86400000)
            : null;
          return classifyRfm(recencyDays, Number(c.visits_count || 0), Number(c.total_spent || 0)) === segment;
        });
      }
      break;
    }
    case "day_of_week": {
      const dayOfWeek = Number(triggerConfig.dayOfWeek || now.getDay());
      if (now.getDay() === dayOfWeek) {
        targets = db.prepare("SELECT id FROM loyalty_customers WHERE status = 'active'").all();
      }
      break;
    }
    default:
      break;
  }

  return { estimated_customers: targets.length };
}

function runCustomJob(cfgRow, cfg, db, now, nowIso, todayCol) {
  const triggerType = cfg.trigger_type || "inactivity";
  const actionType = cfg.action_type || "send_message";
  const triggerConfig = cfg.trigger_config || {};
  const actionConfig = cfg.action_config || {};
  let sent = 0;
  let targets = [];

  // Obtener targets basado en trigger_type
  switch (triggerType) {
    case "inactivity": {
      const days = Number(triggerConfig.inactiveDays || 30);
      const cutoff = new Date(now.getTime() - days * 86400000).toISOString();
      targets = db.prepare(`
        SELECT * FROM loyalty_customers
        WHERE last_visit_at IS NOT NULL AND last_visit_at <= ?
      `).all(cutoff);
      break;
    }
    case "birthday": {
      const mmdd = todayCol.slice(5, 10);
      const year = todayCol.slice(0, 4);
      targets = db.prepare(`
        SELECT * FROM loyalty_customers
        WHERE birthday IS NOT NULL AND substr(birthday, 6, 5) = ?
      `).all(mmdd);
      break;
    }
    case "spend_threshold": {
      const minSpent = Number(triggerConfig.minSpent || 100000);
      targets = db.prepare(`
        SELECT * FROM loyalty_customers
        WHERE total_spent >= ?
      `).all(minSpent);
      break;
    }
    case "rfm_segment": {
      const segment = triggerConfig.rfmSegment;
      if (segment) {
        // Los segmentos RFM no están guardados en tabla; se calculan en tiempo real
        const allCustomers = db.prepare("SELECT * FROM loyalty_customers WHERE status = 'active'").all();
        targets = allCustomers.filter((c) => {
          const recencyDays = c.last_visit_at
            ? Math.floor((now.getTime() - new Date(c.last_visit_at).getTime()) / 86400000)
            : null;
          return classifyRfm(recencyDays, Number(c.visits_count || 0), Number(c.total_spent || 0)) === segment;
        });
      }
      break;
    }
    case "day_of_week": {
      const dayOfWeek = Number(triggerConfig.dayOfWeek || now.getDay());
      if (now.getDay() === dayOfWeek) {
        targets = db.prepare("SELECT * FROM loyalty_customers WHERE status = 'active'").all();
      }
      break;
    }
    default:
      break;
  }

  for (const c of targets) {
    const key = `${cfgRow.job_key}:${c.id}:${todayCol.slice(0, 7)}`;
    const ok = dispatchOnce({
      jobKey: cfgRow.job_key,
      idempotencyKey: key,
      customer: c,
      title: actionConfig.title || `Notificación de ${escHtml(cfgRow.name)}`,
      message: actionConfig.message || `Hola ${c.name}, tienes un mensaje de JM Bolirana Mix.`,
      sendExternal: actionConfig.sendExternal === true
    });

    if (ok) {
      if (actionType === "award_points" && actionConfig.points) {
        withTransaction((txDb) => {
          pointsService.appendLedgerEntryInTx(txDb, {
            idempotencyKey: `pts:${cfgRow.job_key}:${c.id}:${todayCol.slice(0, 7)}`,
            customerId: c.id,
            entryType: 'EARN_CUSTOM',
            pointsDelta: Number(actionConfig.points),
            description: actionConfig.description || `Puntos por ${cfgRow.name}`
          });
          pointsService.recalculateTierInTx(txDb, c.id);
        });
      }
      if (actionType === "issue_coupon" && actionConfig.title) {
        couponService.issueCoupon({
          idempotencyKey: `coupon:${cfgRow.job_key}:${c.id}:${todayCol.slice(0, 7)}`,
          customerId: c.id,
          sourceType: 'automation',
          title: actionConfig.title,
          rewardType: actionConfig.rewardType || 'free_product',
          rewardValue: Number(actionConfig.rewardValue || 0),
          expiryDays: Number(actionConfig.expiryDays || 15)
        });
      }
      sent += 1;
    }
  }

  db.prepare("UPDATE automation_configs SET last_run_at = ? WHERE job_key = ?").run(nowIso, cfgRow.job_key);
  return { sent };
}

function escHtml(s) {
  return String(s ?? '').replace(/[&<>"']/g, (c) => ({ '&': '&amp;', '<': '&lt;', '>': '&gt;', '"': '&quot;', "'": '&#39;' }[c]));
}

function runAllJobs({ onlyJob = null } = {}) {
  const db = getDb();
  const now = new Date();
  const nowIso = now.toISOString();
  const todayCol = getFechaColombia();
  const configs = db.prepare("SELECT * FROM automation_configs").all();
  const summary = {};

  for (const cfgRow of configs) {
    if (onlyJob && cfgRow.job_key !== onlyJob) continue;
    if (!cfgRow.enabled) {
      summary[cfgRow.job_key] = { skipped: true, reason: "disabled" };
      continue;
    }

    let cfg = {};
    try { cfg = JSON.parse(cfgRow.config_json || "{}"); } catch (_) { cfg = {}; }
    let sent = 0;

    if (cfgRow.job_key === "d1_no_return") {
      const hMin = new Date(now.getTime() - Number(cfg.hoursMax || 72) * 3600000).toISOString();
      const hMax = new Date(now.getTime() - Number(cfg.hoursMin || 24) * 3600000).toISOString();
      const targets = db.prepare(`
        SELECT * FROM loyalty_customers
        WHERE visits_count = 0 AND created_at BETWEEN ? AND ?
      `).all(hMin, hMax);
      for (const c of targets) {
        const key = `d1:${c.id}`;
        const ok = dispatchOnce({
          jobKey: cfgRow.job_key,
          idempotencyKey: key,
          customer: c,
          title: "¡Te esperamos en JM Bolirana Mix!",
          message: `Hola ${c.name}, registra tu primera compra hoy y empieza a llenar tu Vaso Polero.`,
          sendExternal: true
        });
        if (ok) {
          if (cfg.bonusCouponTitle) {
            couponService.issueCoupon({
              idempotencyKey: `auto:d1:${c.id}`,
              customerId: c.id,
              sourceType: 'automation',
              title: cfg.bonusCouponTitle,
              rewardType: cfg.rewardType || "discount_percent",
              rewardValue: cfg.bonusValue || 10,
              expiryDays: 14
            });
          }
          sent += 1;
        }
      }
    }

    if (cfgRow.job_key === "inactive_30d" || cfgRow.job_key === "inactive_60d") {
      const days = Number(cfg.inactiveDays || (cfgRow.job_key === "inactive_60d" ? 60 : 30));
      const cutoff = new Date(now.getTime() - days * 86400000).toISOString();
      const monthKey = todayCol.slice(0, 7);
      const targets = db.prepare(`
        SELECT * FROM loyalty_customers
        WHERE last_visit_at IS NOT NULL AND last_visit_at <= ?
      `).all(cutoff);
      for (const c of targets) {
        const key = `${cfgRow.job_key}:${c.id}:${monthKey}`;
        const ok = dispatchOnce({
          jobKey: cfgRow.job_key,
          idempotencyKey: key,
          customer: c,
          title: days >= 60 ? "¡Regalo especial por tu regreso!" : "¡Hace rato no te vemos!",
          message: cfg.message || `Hola ${c.name}, vuelve a JM Bolirana Mix y aprovecha beneficios exclusivos.`,
          sendExternal: true
        });
        if (ok) {
          if (cfg.couponTitle) {
            couponService.issueCoupon({
              idempotencyKey: `auto:${cfgRow.job_key}:${c.id}:${monthKey}`,
              customerId: c.id,
              sourceType: 'automation',
              title: cfg.couponTitle,
              rewardType: cfg.rewardType || 'free_product',
              rewardValue: cfg.rewardValue || 5000,
              expiryDays: 15
            });
          }
          sent += 1;
        }
      }
    }

    if (cfgRow.job_key === "birthday_promo") {
      const mmdd = todayCol.slice(5, 10);
      const year = todayCol.slice(0, 4);
      const targets = db.prepare(`
        SELECT * FROM loyalty_customers
        WHERE birthday IS NOT NULL AND substr(birthday, 6, 5) = ?
      `).all(mmdd);
      for (const c of targets) {
        const key = `bday:${c.id}:${year}`;
        const bonusPts = Number(cfg.bonusPoints || 150);
        const ok = dispatchOnce({
          jobKey: cfgRow.job_key,
          idempotencyKey: key,
          customer: c,
          title: `🎂 ¡Feliz cumpleaños, ${c.name}!`,
          message: `JM Bolirana Mix te regala +${bonusPts} puntos y un cupón cumpleañero.`,
          sendExternal: true
        });
        if (ok) {
          if (bonusPts > 0) {
            withTransaction((txDb) => {
              pointsService.appendLedgerEntryInTx(txDb, {
                idempotencyKey: `bday:pts:${c.id}:${year}`,
                customerId: c.id,
                entryType: 'EARN_BIRTHDAY',
                pointsDelta: bonusPts,
                description: `Regalo de cumpleaños ${year}`
              });
              pointsService.recalculateTierInTx(txDb, c.id);
            });
          }
          if (cfg.couponTitle) {
            couponService.issueCoupon({
              idempotencyKey: `bday:coupon:${c.id}:${year}`,
              customerId: c.id,
              sourceType: 'automation',
              title: cfg.couponTitle,
              rewardType: cfg.rewardType || 'free_product',
              rewardValue: cfg.rewardValue || 5000,
              expiryDays: 15
            });
          }
          sent += 1;
        }
      }
    }

    if (cfgRow.job_key === "points_expiring") {
      const expRes = pointsService.expireDuePoints();
      const warningDays = Number(cfg.warningDays || 7);
      const warnLimit = new Date(now.getTime() + warningDays * 86400000).toISOString();
      const soonLots = db.prepare(`
        SELECT l.customer_id, SUM(l.points_delta - l.expired_amount) AS pts_expiring, MIN(l.expires_at) AS next_exp
        FROM points_ledger l
        WHERE l.points_delta > 0 AND l.expires_at IS NOT NULL AND l.expires_at BETWEEN ? AND ? AND l.expired_amount < l.points_delta
        GROUP BY l.customer_id
      `).all(nowIso, warnLimit);
      for (const lot of soonLots) {
        const c = db.prepare("SELECT * FROM loyalty_customers WHERE id = ?").get(lot.customer_id);
        if (!c) continue;
        const ok = dispatchOnce({
          jobKey: cfgRow.job_key,
          idempotencyKey: `expwarn:${c.id}:${todayCol.slice(0, 7)}`,
          customer: c,
          title: "⏳ Tienes puntos próximos a vencer",
          message: `${lot.pts_expiring} puntos vencerán pronto. ¡Canjéalos en el catálogo antes de perderlos!`,
          sendExternal: true
        });
        if (ok) sent += 1;
      }
      summary[cfgRow.job_key] = { sent, expiredPoints: expRes.totalExpired };
      db.prepare("UPDATE automation_configs SET last_run_at = ? WHERE job_key = ?").run(nowIso, cfgRow.job_key);
      continue;
    }

    if (cfgRow.job_key === "post_visit_nps") {
      const minAgo = new Date(now.getTime() - Number(cfg.hoursMax || 48) * 3600000).toISOString();
      const maxAgo = new Date(now.getTime() - Number(cfg.hoursMin || 2) * 3600000).toISOString();
      const orders = db.prepare(`
        SELECT o.id AS order_id, o.customer_id
        FROM loyalty_orders o
        LEFT JOIN customer_surveys s ON s.order_id = o.id
        WHERE o.customer_id IS NOT NULL AND s.id IS NULL AND o.paid_at BETWEEN ? AND ?
      `).all(minAgo, maxAgo);
      for (const ord of orders) {
        const c = db.prepare("SELECT * FROM loyalty_customers WHERE id = ?").get(ord.customer_id);
        if (!c) continue;
        const ok = dispatchOnce({
          jobKey: cfgRow.job_key,
          idempotencyKey: `nps:${ord.order_id}`,
          customer: c,
          title: "⭐ ¿Cómo estuvo tu visita?",
          message: "Cuéntanos cómo te fue en JM Bolirana Mix en 10 segundos.",
          payload: { orderId: ord.order_id }
        });
        if (ok) sent += 1;
      }
    }

    const customTriggers = ["inactivity", "birthday", "spend_threshold", "rfm_segment", "day_of_week"];
    const isCustom = cfg.trigger_type && customTriggers.includes(cfg.trigger_type);
    if (isCustom) {
      const result = runCustomJob(cfgRow, cfg, db, now, nowIso, todayCol);
      summary[cfgRow.job_key] = { sent: result.sent };
      continue;
    }

    db.prepare("UPDATE automation_configs SET last_run_at = ? WHERE job_key = ?").run(nowIso, cfgRow.job_key);
    summary[cfgRow.job_key] = { sent };
  }

  return summary;
}

function startScheduler() {
  if (intervalRef) return;
  intervalRef = setInterval(() => {
    try {
      runAllJobs();
    } catch (err) {
      console.error("❌ Error en scheduler de automatizaciones:", err);
    }
  }, 15 * 60 * 1000);
}

function stopScheduler() {
  if (intervalRef) {
    clearInterval(intervalRef);
    intervalRef = null;
  }
}

module.exports = {
  runAllJobs,
  startScheduler,
  stopScheduler,
  previewJob
};
