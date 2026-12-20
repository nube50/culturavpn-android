const { DatabaseSync } = require("node:sqlite");
const path = require("path");
const fs = require("fs");

const DEFAULT_DB_PATH = process.env.LOYALTY_DB_PATH || path.join(__dirname, "../../../data/loyalty.sqlite");

let dbInstance = null;
let currentDbPath = DEFAULT_DB_PATH;

function getDb() {
  if (!dbInstance) {
    initDb(currentDbPath);
  }
  return dbInstance;
}

function initDb(customPath) {
  const targetPath = customPath || process.env.LOYALTY_DB_PATH || DEFAULT_DB_PATH;
  if (dbInstance && currentDbPath === targetPath) {
    return dbInstance;
  }
  if (dbInstance) {
    try { dbInstance.close(); } catch (_) {}
    dbInstance = null;
  }

  currentDbPath = targetPath;
  if (targetPath !== ":memory:") {
    const dir = path.dirname(targetPath);
    if (!fs.existsSync(dir)) {
      fs.mkdirSync(dir, { recursive: true });
    }
  }

  dbInstance = new DatabaseSync(targetPath);
  dbInstance.exec(`
    PRAGMA journal_mode = WAL;
    PRAGMA foreign_keys = ON;
    PRAGMA busy_timeout = 5000;
  `);

  runMigrations(dbInstance);
  seedDefaults(dbInstance);
  return dbInstance;
}

function closeDb() {
  if (dbInstance) {
    try { dbInstance.close(); } catch (_) {}
    dbInstance = null;
  }
}

function withTransaction(fn) {
  const db = getDb();
  db.exec("BEGIN IMMEDIATE");
  try {
    const res = fn(db);
    db.exec("COMMIT");
    return res;
  } catch (err) {
    try { db.exec("ROLLBACK"); } catch (_) {}
    throw err;
  }
}

function runMigrations(db) {
  db.exec(`
    CREATE TABLE IF NOT EXISTS schema_migrations (
      version INTEGER PRIMARY KEY,
      name TEXT NOT NULL,
      applied_at TEXT NOT NULL
    );
  `);

  const applied = new Set(
    db.prepare("SELECT version FROM schema_migrations").all().map((r) => r.version)
  );

  if (!applied.has(1)) {
    db.exec(`
      CREATE TABLE IF NOT EXISTS loyalty_settings (
        key TEXT PRIMARY KEY,
        value_json TEXT NOT NULL,
        updated_at TEXT NOT NULL
      );

      CREATE TABLE IF NOT EXISTS loyalty_tiers (
        id INTEGER PRIMARY KEY AUTOINCREMENT,
        code TEXT UNIQUE NOT NULL,
        name TEXT NOT NULL,
        min_lifetime_points INTEGER NOT NULL DEFAULT 0,
        min_lifetime_spent REAL NOT NULL DEFAULT 0,
        points_multiplier REAL NOT NULL DEFAULT 1.0,
        benefits_json TEXT NOT NULL DEFAULT '[]',
        badge_color TEXT NOT NULL DEFAULT '#cd7f32',
        sort_order INTEGER NOT NULL DEFAULT 0,
        active INTEGER NOT NULL DEFAULT 1
      );

      CREATE TABLE IF NOT EXISTS loyalty_customers (
        id INTEGER PRIMARY KEY AUTOINCREMENT,
        phone_hash TEXT UNIQUE NOT NULL,
        phone_enc TEXT NOT NULL,
        phone_last4 TEXT NOT NULL,
        name TEXT NOT NULL,
        email TEXT,
        birthday TEXT,
        referral_code TEXT UNIQUE NOT NULL,
        referred_by_customer_id INTEGER REFERENCES loyalty_customers(id),
        source_type TEXT NOT NULL DEFAULT 'manual',
        source_ref TEXT,
        source_mesa_id INTEGER,
        marketing_consent INTEGER NOT NULL DEFAULT 0,
        consent_timestamp TEXT,
        consent_ip TEXT,
        consent_version TEXT DEFAULT 'v1',
        privacy_accepted INTEGER NOT NULL DEFAULT 1,
        tier_id INTEGER REFERENCES loyalty_tiers(id),
        visits_count INTEGER NOT NULL DEFAULT 0,
        total_spent REAL NOT NULL DEFAULT 0,
        beers_count INTEGER NOT NULL DEFAULT 0,
        streak_weeks INTEGER NOT NULL DEFAULT 0,
        last_streak_week TEXT,
        last_visit_at TEXT,
        first_visit_at TEXT,
        status TEXT NOT NULL DEFAULT 'active',
        created_at TEXT NOT NULL,
        updated_at TEXT NOT NULL
      );
      CREATE INDEX IF NOT EXISTS idx_lc_phone_hash ON loyalty_customers(phone_hash);
      CREATE INDEX IF NOT EXISTS idx_lc_ref_code ON loyalty_customers(referral_code);
      CREATE INDEX IF NOT EXISTS idx_lc_last_visit ON loyalty_customers(last_visit_at);
      CREATE INDEX IF NOT EXISTS idx_lc_source ON loyalty_customers(source_type, created_at);

      CREATE TABLE IF NOT EXISTS loyalty_consent_logs (
        id INTEGER PRIMARY KEY AUTOINCREMENT,
        customer_id INTEGER NOT NULL REFERENCES loyalty_customers(id),
        consent_type TEXT NOT NULL,
        granted INTEGER NOT NULL,
        consent_version TEXT NOT NULL,
        ip_address TEXT,
        user_agent TEXT,
        created_at TEXT NOT NULL
      );
      CREATE INDEX IF NOT EXISTS idx_lcl_customer ON loyalty_consent_logs(customer_id, created_at);

      CREATE TABLE IF NOT EXISTS loyalty_otp_codes (
        id INTEGER PRIMARY KEY AUTOINCREMENT,
        phone_hash TEXT NOT NULL,
        code_hash TEXT NOT NULL,
        salt TEXT NOT NULL,
        attempts INTEGER NOT NULL DEFAULT 0,
        max_attempts INTEGER NOT NULL DEFAULT 5,
        expires_at TEXT NOT NULL,
        consumed_at TEXT,
        ip_address TEXT,
        created_at TEXT NOT NULL
      );
      CREATE INDEX IF NOT EXISTS idx_loc_phone ON loyalty_otp_codes(phone_hash, created_at);

      CREATE TABLE IF NOT EXISTS loyalty_qr_campaigns (
        id INTEGER PRIMARY KEY AUTOINCREMENT,
        code TEXT UNIQUE NOT NULL,
        name TEXT NOT NULL,
        description TEXT,
        source_type TEXT NOT NULL DEFAULT 'qr_campaign',
        mesa_id INTEGER,
        target_url_params_json TEXT DEFAULT '{}',
        bonus_points INTEGER NOT NULL DEFAULT 0,
        expires_at TEXT,
        max_uses INTEGER,
        uses_count INTEGER NOT NULL DEFAULT 0,
        active INTEGER NOT NULL DEFAULT 1,
        created_at TEXT NOT NULL
      );

      CREATE TABLE IF NOT EXISTS loyalty_sessions (
        id INTEGER PRIMARY KEY AUTOINCREMENT,
        session_uid TEXT UNIQUE NOT NULL,
        device_fingerprint TEXT NOT NULL,
        customer_id INTEGER REFERENCES loyalty_customers(id),
        source_type TEXT NOT NULL,
        source_ref TEXT,
        qr_campaign_id INTEGER REFERENCES loyalty_qr_campaigns(id),
        mesa_id INTEGER,
        venta_id INTEGER,
        ip_address TEXT,
        user_agent TEXT,
        converted_to_registration INTEGER NOT NULL DEFAULT 0,
        created_at TEXT NOT NULL
      );
      CREATE INDEX IF NOT EXISTS idx_ls_dedupe ON loyalty_sessions(device_fingerprint, source_type, mesa_id, created_at);
      CREATE INDEX IF NOT EXISTS idx_ls_mesa ON loyalty_sessions(mesa_id, created_at);

      CREATE TABLE IF NOT EXISTS table_customer_links (
        id INTEGER PRIMARY KEY AUTOINCREMENT,
        mesa_id INTEGER NOT NULL,
        cuenta_id INTEGER,
        customer_id INTEGER NOT NULL REFERENCES loyalty_customers(id),
        linked_via TEXT NOT NULL DEFAULT 'qr_table',
        status TEXT NOT NULL DEFAULT 'active',
        linked_at TEXT NOT NULL,
        closed_at TEXT
      );
      CREATE INDEX IF NOT EXISTS idx_tcl_mesa_status ON table_customer_links(mesa_id, status);
      CREATE INDEX IF NOT EXISTS idx_tcl_cust_status ON table_customer_links(customer_id, status);

      CREATE TABLE IF NOT EXISTS loyalty_orders (
        id INTEGER PRIMARY KEY AUTOINCREMENT,
        pos_sale_id TEXT UNIQUE NOT NULL,
        idempotency_key TEXT UNIQUE NOT NULL,
        customer_id INTEGER REFERENCES loyalty_customers(id),
        mesa_id INTEGER,
        mesa_numero INTEGER,
        cuenta_id INTEGER,
        total_amount REAL NOT NULL,
        tipo_pago TEXT,
        tipo_venta TEXT,
        items_json TEXT NOT NULL,
        paid_at TEXT NOT NULL,
        claimed_at TEXT,
        claim_status TEXT NOT NULL DEFAULT 'processed',
        points_awarded INTEGER NOT NULL DEFAULT 0,
        glass_segments_awarded INTEGER NOT NULL DEFAULT 0,
        created_at TEXT NOT NULL
      );
      CREATE INDEX IF NOT EXISTS idx_lo_customer ON loyalty_orders(customer_id, paid_at);
      CREATE INDEX IF NOT EXISTS idx_lo_mesa ON loyalty_orders(mesa_id, paid_at);

      CREATE TABLE IF NOT EXISTS points_ledger (
        id INTEGER PRIMARY KEY AUTOINCREMENT,
        idempotency_key TEXT UNIQUE NOT NULL,
        customer_id INTEGER NOT NULL REFERENCES loyalty_customers(id),
        entry_type TEXT NOT NULL,
        points_delta INTEGER NOT NULL,
        balance_after INTEGER NOT NULL,
        order_id INTEGER REFERENCES loyalty_orders(id),
        reward_id INTEGER,
        coupon_id INTEGER,
        reversed_entry_id INTEGER REFERENCES points_ledger(id),
        expires_at TEXT,
        expired_amount INTEGER NOT NULL DEFAULT 0,
        description TEXT NOT NULL,
        metadata_json TEXT DEFAULT '{}',
        actor TEXT DEFAULT 'system',
        created_at TEXT NOT NULL
      );
      CREATE INDEX IF NOT EXISTS idx_pl_customer ON points_ledger(customer_id, created_at);
      CREATE INDEX IF NOT EXISTS idx_pl_expires ON points_ledger(expires_at, entry_type);

      CREATE TRIGGER IF NOT EXISTS trg_points_ledger_no_delete
      BEFORE DELETE ON points_ledger
      BEGIN
        SELECT RAISE(ABORT, 'points_ledger is append-only');
      END;

      CREATE TABLE IF NOT EXISTS rewards_catalog (
        id INTEGER PRIMARY KEY AUTOINCREMENT,
        name TEXT NOT NULL,
        description TEXT,
        category TEXT NOT NULL DEFAULT 'bebidas',
        points_cost INTEGER NOT NULL,
        reward_type TEXT NOT NULL DEFAULT 'free_product',
        reward_value REAL NOT NULL DEFAULT 0,
        product_id TEXT,
        coupon_expiry_days INTEGER NOT NULL DEFAULT 30,
        stock INTEGER,
        min_tier_order INTEGER NOT NULL DEFAULT 0,
        image_emoji TEXT DEFAULT '🍺',
        active INTEGER NOT NULL DEFAULT 1,
        created_at TEXT NOT NULL,
        updated_at TEXT NOT NULL
      );

      CREATE TABLE IF NOT EXISTS glass_campaigns (
        id INTEGER PRIMARY KEY AUTOINCREMENT,
        name TEXT NOT NULL,
        description TEXT,
        trigger_type TEXT NOT NULL DEFAULT 'category',
        trigger_config_json TEXT NOT NULL DEFAULT '{}',
        segments_per_unit INTEGER NOT NULL DEFAULT 1,
        max_segments_per_day INTEGER NOT NULL DEFAULT 6,
        total_segments INTEGER NOT NULL DEFAULT 10,
        reward_title TEXT NOT NULL,
        reward_description TEXT,
        reward_type TEXT NOT NULL DEFAULT 'free_product',
        reward_value REAL NOT NULL DEFAULT 0,
        coupon_expiry_days INTEGER NOT NULL DEFAULT 30,
        valid_from TEXT,
        valid_until TEXT,
        attribution_window_hours INTEGER NOT NULL DEFAULT 24,
        reset_on_complete INTEGER NOT NULL DEFAULT 1,
        active INTEGER NOT NULL DEFAULT 1,
        created_at TEXT NOT NULL,
        updated_at TEXT NOT NULL
      );

      CREATE TABLE IF NOT EXISTS glass_progress (
        id INTEGER PRIMARY KEY AUTOINCREMENT,
        customer_id INTEGER NOT NULL REFERENCES loyalty_customers(id),
        campaign_id INTEGER NOT NULL REFERENCES glass_campaigns(id),
        current_segments INTEGER NOT NULL DEFAULT 0,
        completed_glasses_count INTEGER NOT NULL DEFAULT 0,
        total_segments_earned INTEGER NOT NULL DEFAULT 0,
        last_segment_at TEXT,
        updated_at TEXT NOT NULL,
        UNIQUE(customer_id, campaign_id)
      );

      CREATE TABLE IF NOT EXISTS glass_segment_ledger (
        id INTEGER PRIMARY KEY AUTOINCREMENT,
        idempotency_key TEXT UNIQUE NOT NULL,
        customer_id INTEGER NOT NULL REFERENCES loyalty_customers(id),
        campaign_id INTEGER NOT NULL REFERENCES glass_campaigns(id),
        order_id INTEGER REFERENCES loyalty_orders(id),
        entry_type TEXT NOT NULL DEFAULT 'EARN',
        segments_delta INTEGER NOT NULL,
        segments_after INTEGER NOT NULL,
        local_date TEXT NOT NULL,
        reversed_entry_id INTEGER REFERENCES glass_segment_ledger(id),
        description TEXT NOT NULL,
        metadata_json TEXT DEFAULT '{}',
        actor TEXT DEFAULT 'system',
        created_at TEXT NOT NULL
      );
      CREATE INDEX IF NOT EXISTS idx_gsl_cust_camp_date ON glass_segment_ledger(customer_id, campaign_id, local_date);

      CREATE TRIGGER IF NOT EXISTS trg_glass_ledger_no_delete
      BEFORE DELETE ON glass_segment_ledger
      BEGIN
        SELECT RAISE(ABORT, 'glass_segment_ledger is append-only');
      END;

      CREATE TABLE IF NOT EXISTS coupons (
        id INTEGER PRIMARY KEY AUTOINCREMENT,
        code TEXT UNIQUE NOT NULL,
        idempotency_key TEXT UNIQUE NOT NULL,
        customer_id INTEGER NOT NULL REFERENCES loyalty_customers(id),
        source_type TEXT NOT NULL,
        source_id INTEGER,
        title TEXT NOT NULL,
        description TEXT,
        reward_type TEXT NOT NULL DEFAULT 'free_product',
        reward_value REAL NOT NULL DEFAULT 0,
        status TEXT NOT NULL DEFAULT 'active',
        expires_at TEXT,
        redeemed_at TEXT,
        redeemed_mesa_id INTEGER,
        redeemed_venta_id TEXT,
        redeemed_by TEXT,
        revoked_reason TEXT,
        created_at TEXT NOT NULL
      );
      CREATE INDEX IF NOT EXISTS idx_coupons_code ON coupons(code);
      CREATE INDEX IF NOT EXISTS idx_coupons_cust ON coupons(customer_id, status);

      CREATE TABLE IF NOT EXISTS customer_notifications (
        id INTEGER PRIMARY KEY AUTOINCREMENT,
        customer_id INTEGER NOT NULL REFERENCES loyalty_customers(id),
        type TEXT NOT NULL,
        title TEXT NOT NULL,
        message TEXT NOT NULL,
        payload_json TEXT DEFAULT '{}',
        channel TEXT NOT NULL DEFAULT 'in_app',
        read_at TEXT,
        created_at TEXT NOT NULL
      );
      CREATE INDEX IF NOT EXISTS idx_cn_cust ON customer_notifications(customer_id, read_at, created_at);

      CREATE TABLE IF NOT EXISTS automation_configs (
        job_key TEXT PRIMARY KEY,
        name TEXT NOT NULL,
        enabled INTEGER NOT NULL DEFAULT 1,
        config_json TEXT NOT NULL DEFAULT '{}',
        last_run_at TEXT,
        updated_at TEXT NOT NULL
      );

      CREATE TABLE IF NOT EXISTS automation_dispatches (
        id INTEGER PRIMARY KEY AUTOINCREMENT,
        idempotency_key TEXT UNIQUE NOT NULL,
        job_key TEXT NOT NULL,
        customer_id INTEGER NOT NULL REFERENCES loyalty_customers(id),
        channel TEXT NOT NULL DEFAULT 'in_app',
        status TEXT NOT NULL DEFAULT 'sent',
        payload_json TEXT DEFAULT '{}',
        created_at TEXT NOT NULL
      );

      CREATE TABLE IF NOT EXISTS customer_surveys (
        id INTEGER PRIMARY KEY AUTOINCREMENT,
        customer_id INTEGER NOT NULL REFERENCES loyalty_customers(id),
        order_id INTEGER UNIQUE REFERENCES loyalty_orders(id),
        score INTEGER NOT NULL,
        comment TEXT,
        created_at TEXT NOT NULL
      );
    `);

    db.prepare("INSERT INTO schema_migrations (version, name, applied_at) VALUES (?, ?, ?)").run(
      1,
      "initial_loyalty_schema",
      new Date().toISOString()
    );
  }
}

function seedDefaults(db) {
  const now = new Date().toISOString();

  const tierCount = db.prepare("SELECT COUNT(*) AS c FROM loyalty_tiers").get().c;
  if (tierCount === 0) {
    const insertTier = db.prepare(`
      INSERT INTO loyalty_tiers (code, name, min_lifetime_points, min_lifetime_spent, points_multiplier, benefits_json, badge_color, sort_order, active)
      VALUES (?, ?, ?, ?, ?, ?, ?, ?, 1)
    `);
    insertTier.run("bronce", "Bronce", 0, 0, 1.0, JSON.stringify(["Acumula 1 pt por cada $1.000", "Acceso al Vaso Polero", "Promos por WhatsApp/App"]), "#cd7f32", 1);
    insertTier.run("plata", "Plata", 300, 300000, 1.25, JSON.stringify(["Multiplicador 1.25x en puntos", "Bono de cumpleaños 150 pts", "Acceso anticipado a eventos"]), "#94a3b8", 2);
    insertTier.run("oro", "Oro", 1000, 1000000, 1.5, JSON.stringify(["Multiplicador 1.5x en puntos", "Canje prioritario de premios VIP", "1 cerveza extra en tu cumpleaños"]), "#f59e0b", 3);
    insertTier.run("vip", "VIP", 2500, 2500000, 2.0, JSON.stringify(["Multiplicador 2.0x en puntos", "Reserva preferencial de mesa bolirana", "Descuentos exclusivos en botellas"]), "#a855f7", 4);
  }

  const upsertSetting = db.prepare(`
    INSERT OR IGNORE INTO loyalty_settings (key, value_json, updated_at) VALUES (?, ?, ?)
  `);
  upsertSetting.run('point_rules', JSON.stringify({
    pointsPerAmount: 1,
    amountStep: 1000,
    visitBonus: 15,
    birthdayBonus: 150,
    referralReferrerBonus: 100,
    referralRefereeBonus: 50,
    valleyDays: [1, 2, 3],
    valleyMultiplier: 1.5,
    pointsExpiryDays: 180,
    expiryWarningDays: 7
  }), now);

  upsertSetting.run('otp_provider', JSON.stringify({
    provider: "console_demo",
    defaultCountry: "+57",
    whatsappPhoneNumberId: "",
    whatsappToken: "",
    whatsappTemplateName: "",
    twilioAccountSid: "",
    twilioAuthToken: "",
    twilioFrom: "",
    webhookUrl: "",
    webhookSecret: ""
  }), now);

  const glassCount = db.prepare("SELECT COUNT(*) AS c FROM glass_campaigns").get().c;
  if (glassCount === 0) {
    db.prepare(`
      INSERT INTO glass_campaigns (
        name, description, trigger_type, trigger_config_json,
        segments_per_unit, max_segments_per_day, total_segments,
        reward_title, reward_description, reward_type, reward_value,
        coupon_expiry_days, valid_from, valid_until, attribution_window_hours,
        reset_on_complete, active, created_at, updated_at
      ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
    `).run(
      "¡Llena tu Vaso Polero!",
      "Cada cerveza nacional o importada que pagues en mesa o barra llena 1 segmento de tu vaso.",
      'category',
      JSON.stringify({ keywords: ["poker", "aguila", "club", "coronita", "light", "redds", "stella", "michelub", "costenita", "costeñita", "cerveza", "cola y pola"] }),
      1,
      6,
      10,
      "1 Cerveza Nacional Gratis",
      "Válido por 1 Poker, Águila o Club Colombia en tu próxima ronda.",
      'free_product',
      5000,
      30,
      now,
      null,
      24,
      1,
      1,
      now,
      now
    );
  }

  const rewardsCount = db.prepare("SELECT COUNT(*) AS c FROM rewards_catalog").get().c;
  if (rewardsCount === 0) {
    const insertReward = db.prepare(`
      INSERT INTO rewards_catalog (name, description, category, points_cost, reward_type, reward_value, coupon_expiry_days, min_tier_order, image_emoji, active, created_at, updated_at)
      VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, 1, ?, ?)
    `);
    insertReward.run("Maní / Todo Rico", "Snack ideal para acompañar tu partida de bolirana.", "snacks", 80, 'free_product', 4000, 30, 0, "🥜", now, now);
    insertReward.run("Cerveza Nacional Fría", "Canjea por 1 Águila, Poker o Costeñita bien fría.", 'bebidas', 120, 'free_product', 5000, 30, 0, "🍺", now, now);
    insertReward.run("Bono $10.000 en Cuenta", "Descuento directo de $10.000 sobre tu cuenta actual.", "descuentos", 220, "discount_fixed", 10000, 30, 0, "💸", now, now);
    insertReward.run("Media de Aguardiente / Ron", "Beneficio exclusivo para niveles altos.", "licores", 900, 'free_product', 50000, 45, 2, "🥃", now, now);
  }

  const autoCount = db.prepare("SELECT COUNT(*) AS c FROM automation_configs").get().c;
  if (autoCount === 0) {
    const insertAuto = db.prepare(`
      INSERT INTO automation_configs (job_key, name, enabled, config_json, updated_at)
      VALUES (?, ?, 1, ?, ?)
    `);
    insertAuto.run("d1_no_return", "Bienvenida D+1 sin primera compra", JSON.stringify({ hoursMin: 24, hoursMax: 72, bonusCouponTitle: "10% DTO en tu primera ronda", bonusValue: 10, rewardType: "discount_percent" }), now);
    insertAuto.run("inactive_30d", "Reactivación Inactivos D+30", JSON.stringify({ inactiveDays: 30, cooldownDays: 30, message: "¡Te extrañamos en JM Bolirana Mix! Vuelve esta semana y suma puntos extra." }), now);
    insertAuto.run("inactive_60d", "Reactivación Inactivos D+60", JSON.stringify({ inactiveDays: 60, cooldownDays: 45, couponTitle: "Cerveza de bienvenida por tu regreso", rewardType: 'free_product', rewardValue: 5000 }), now);
    insertAuto.run("birthday_promo", "Promo Cumpleaños del Cliente", JSON.stringify({ bonusPoints: 150, couponTitle: "1 Cerveza Cumpleañera Gratis", rewardType: 'free_product', rewardValue: 5000 }), now);
    insertAuto.run("points_expiring", "Aviso Puntos por Expirar", JSON.stringify({ warningDays: 7 }), now);
    insertAuto.run("post_visit_nps", "Encuesta Post-Visita (NPS)", JSON.stringify({ hoursMin: 2, hoursMax: 48 }), now);
  }
}

module.exports = {
  getDb,
  initDb,
  closeDb,
  withTransaction
};
