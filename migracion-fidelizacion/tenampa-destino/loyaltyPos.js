const fmtDate = (iso) => iso ? new Date(iso).toLocaleDateString('es-CO', { day: '2-digit', month: 'short', year: 'numeric' }) : '—'
const fmtMoney = (n) => '$' + Math.round(Number(n || 0)).toLocaleString('es-CO')
const esc = (s) => String(s ?? '').replace(/[&<>"']/g, (c) => ({ '&': '&amp;', '<': '&lt;', '>': '&gt;', '"': '&quot;', "'": '&#39;' }[c]))

export class LoyaltyPosManager {
  constructor(app) {
    this.app = app
    this.adminTab = 'overview'
    this.overview = null
    this.glassCampaigns = []
    this.pointRules = null
    this.rewards = []
    this.tiers = []
    this.qrCampaigns = []
    this.customers = []
    this.selectedCustomerDetail = null
    this.automations = { jobs: [], dispatches: [] }
    this.otpConfig = null
    this.couponsList = []
    this.editingGlassId = null
    this.tablesSummary = {}
    this.currentTableCustomers = []
  }

  async api(path, options = {}) {
    const fullUrl = `${this.app.backendUrl}/api/loyalty${path}`;
    const res = await fetch(fullUrl, {
      ...options,
      headers: {
        'Content-Type': 'application/json',
        'x-pos-pin': '4520',
        ...(options.headers || {})
      }
    })
    const data = await res.json().catch(() => ({}))
    if (!res.ok) throw new Error(data.error || `HTTP ${res.status}`)
    return data
  }

  async apiWithRetry(path, options = {}, retries = 3) {
    let lastErr
    for (let i = 0; i < retries; i++) {
      try {
        return await this.api(path, options)
      } catch (err) {
        lastErr = err
        console.warn(`[Loyalty] Intento ${i + 1}/${retries} falló para ${path}:`, err.message)
        if (i < retries - 1) await new Promise(r => setTimeout(r, 500 * (i + 1)))
      }
    }
    throw lastErr
  }

  bindSocket() {
    if (!this.app.socket) return
    this.app.socket.on('loyalty:table_updated', (data) => {
      this.loadTablesSummary()
      if (this.app.mesaActual && Number(this.app.mesaActual.id) === Number(data?.mesaId)) {
        this.loadMesaBar(this.app.mesaActual.id)
        this.app.renderizarMesaModal()
      }
    })
  }

  async loadTablesSummary() {
    try {
      const data = await this.api('/pos/tables-summary')
      this.tablesSummary = data.tables || {}
      this.app.renderizarMesas()
    } catch (_) {}
  }

  renderMesaCardBadge(mesaId) {
    const info = this.tablesSummary?.[String(mesaId)]
    const badge = info
      ? `<span class="loy-mesa-pill" title="${esc(info.primaryName)} (${esc(info.tierName)})">🏆 ${esc(info.primaryName)}${info.count > 1 ? ' +' + (info.count - 1) : ''}${info.activeCouponsCount > 0 ? ' · 🎟️' + info.activeCouponsCount : ''}</span>`
      : '<span style="color:#94a3b8">Sin cliente Club</span>'
    return `
      <div class="loy-mesa-card-row" onclick="event.stopPropagation()">
        ${badge}
        <button type="button" class="loy-mesa-qr-mini" onclick="event.stopPropagation(); app.loyaltyPos.openMesaQrModal(${mesaId})" title="QR de Mesa para Club">📲 QR</button>
      </div>
    `
  }

  renderCuentaClubBadge(mesaId, cuenta) {
    const info = this.tablesSummary?.[String(mesaId)]
    const assigned = info?.customers?.find((c) => Number(c.cuentaId) === Number(cuenta.id))
    if (assigned) {
      return `<button type="button" class="loy-cuenta-btn" onclick="event.stopPropagation(); app.loyaltyPos.openLinkCustomerModal(${mesaId}, ${cuenta.id})" title="Cambiar cliente de subcuenta">🏆 ${esc(assigned.name)}</button>`
    }
    if (cuenta.estado === 'ACTIVA') {
      return `<button type="button" class="loy-cuenta-btn is-empty" onclick="event.stopPropagation(); app.loyaltyPos.openLinkCustomerModal(${mesaId}, ${cuenta.id})" title="Vincular cliente a esta subcuenta">🔗 Club</button>`
    }
    return ''
  }

  // ==================== BARRA DE MESA (MESERO) ====================

  async loadMesaBar(mesaId) {
    const container = document.getElementById('mesa-loyalty-strip')
    if (!container || !mesaId) return
    try {
      const data = await this.api(`/pos/table/${mesaId}`)
      const list = data.customers || []
      const unclaimed = data.unclaimedOrders || []
      this.currentTableCustomers = list
      const cuentasMap = new Map((this.app.mesaActual?.cuentas || []).map((c) => [Number(c.id), c.nombre]))
      container.innerHTML = `
        <div class="loy-strip">
          <div class="loy-strip-header">
            <div class="loy-strip-title">🏆 Club JM — Fidelización Mesa</div>
            <div class="loy-strip-actions">
              <button class="btn btn-sm btn-secondary" id="loy-btn-mesa-qr">📲 QR Mesa</button>
              <button class="btn btn-sm btn-secondary" id="loy-btn-mesa-link">🔗 Vincular cliente</button>
              <button class="btn btn-sm btn-primary" id="loy-btn-mesa-coupon">🎟️ Validar cupón</button>
            </div>
          </div>
          ${list.length === 0
            ? '<div style="font-size:12px;color:#94a3b8">Ningún cliente identificado en esta mesa todavía.</div>'
            : list.map((c) => `
              <div class="loy-cust-chip">
                <div>
                  <strong>${esc(c.name)}</strong> <span style="color:#94a3b8">(${esc(c.phoneMasked)})</span>
                  <span class="loy-tier-tag" style="border-color:${esc(c.tierColor)}">${esc(c.tierName)}</span>
                  <span class="loy-tier-tag" style="border-color:rgba(56,189,248,0.45);color:#bae6fd">${c.cuentaId ? 'Subcuenta: ' + esc(cuentasMap.get(Number(c.cuentaId)) || ('#' + c.cuentaId)) : 'Toda la mesa'}</span>
                  <div style="margin-top:3px;color:#cbd5e1">
                    ✨ <strong>${c.pointsBalance.toLocaleString('es-CO')} pts</strong>
                    ${c.glasses?.[0] ? ` · 🍺 Vaso: <strong>${c.glasses[0].currentSegments}/${c.glasses[0].totalSegments}</strong>` : ''}
                  </div>
                  ${c.activeCoupons?.length ? `
                    <div style="display:flex;gap:6px;flex-wrap:wrap;margin-top:5px">
                      ${c.activeCoupons.map((cp) => `
                        <span class="loy-coupon-pill">
                          🎟️ ${esc(cp.title)} (${esc(cp.code)})
                          <button class="btn btn-sm btn-success" style="padding:2px 6px;font-size:10px" data-redeem-mesa-coupon="${esc(cp.code)}" data-mesa-id="${mesaId}">Redimir</button>
                        </span>
                      `).join('')}
                    </div>
                  ` : ''}
                </div>
                <button class="btn btn-sm btn-secondary" data-unlink-cust="${c.customerId}" data-mesa-id="${mesaId}" title="Desvincular de mesa">✖</button>
              </div>
            `).join('')
          }
          ${unclaimed.length > 0 ? `
            <div class="loy-unclaimed-box">
              <strong>🧾 Consumo pagado reciente sin cliente (${unclaimed.length})</strong>
              ${unclaimed.map((u) => `
                <div style="display:flex;justify-content:space-between;align-items:center;margin-top:5px;gap:8px">
                  <span>Ticket #${esc(u.pos_sale_id)} · <strong>${fmtMoney(u.total_amount)}</strong>${u.cuenta_id ? ' (' + esc(cuentasMap.get(Number(u.cuenta_id)) || 'Subcuenta') + ')' : ''}</span>
                  <button class="btn btn-sm btn-primary" style="padding:2px 8px;font-size:11px" data-assign-sale="${esc(u.pos_sale_id)}" data-assign-mesa="${mesaId}">⚡ Asignar</button>
                </div>
              `).join('')}
            </div>
          ` : ''}
        </div>
      `

      document.getElementById('loy-btn-mesa-qr').onclick = () => this.openMesaQrModal(mesaId)
      document.getElementById('loy-btn-mesa-link').onclick = () => this.openLinkCustomerModal(mesaId)
      document.getElementById('loy-btn-mesa-coupon').onclick = () => this.openCouponTerminalModal(mesaId)

      container.querySelectorAll('[data-unlink-cust]').forEach((b) => {
        b.onclick = async () => {
          await this.api(`/pos/table/${b.dataset.mesaId}/link/${b.dataset.unlinkCust}`, { method: 'DELETE' })
          this.loadTablesSummary()
          this.loadMesaBar(mesaId)
          this.app.renderizarMesaModal()
        }
      })

      container.querySelectorAll('[data-assign-sale]').forEach((b) => {
        b.onclick = async () => {
          const saleId = b.dataset.assignSale
          if (list.length === 1) {
            try {
              const res = await this.api(`/pos/orders/${saleId}/assign`, {
                method: 'POST',
                body: JSON.stringify({ customerId: list[0].customerId })
              })
              this.app.mostrarToast(`✅ Consumo asignado a ${list[0].name} (+${res.order?.points_awarded || 0} pts)`, 'success')
              this.loadMesaBar(mesaId)
            } catch (err) {
              this.app.mostrarToast(err.message, 'error')
            }
          } else {
            this.openAssignSaleModal(saleId, mesaId)
          }
        }
      })

      container.querySelectorAll('[data-redeem-mesa-coupon]').forEach((b) => {
        b.onclick = async () => {
          try {
            const res = await this.api('/pos/coupons/redeem', {
              method: 'POST',
              body: JSON.stringify({ code: b.dataset.redeemMesaCoupon, mesaId: Number(b.dataset.mesaId), idempotencyKey: `pos_mesa_${mesaId}_${b.dataset.redeemMesaCoupon}` })
            })
            this.app.mostrarToast(`🎟️ Cupón ${res.coupon.code} redimido`, 'success')
            this.loadMesaBar(mesaId)
          } catch (err) {
            this.app.mostrarToast(err.message, 'error')
          }
        }
      })
    } catch (err) {
      container.innerHTML = ''
    }
  }

  openOverlay(html) {
    this.closeOverlay()
    const ov = document.createElement('div')
    ov.id = 'loy-overlay'
    ov.className = 'loy-modal-overlay'
    ov.innerHTML = `<div class="loy-modal-box">${html}</div>`
    ov.onclick = (e) => { if (e.target === ov) this.closeOverlay() }
    document.body.appendChild(ov)
    return ov
  }

  closeOverlay() {
    document.getElementById('loy-overlay')?.remove()
  }

  async openMesaQrModal(mesaId) {
    try {
      const data = await this.api(`/pos/qr/mesa/${mesaId}`)
      const ov = this.openOverlay(`
        <div style="display:flex;justify-content:space-between;align-items:center;margin-bottom:10px">
          <h3 style="margin:0">📲 QR Mesa ${mesaId}</h3>
          <button class="btn btn-sm btn-secondary" id="loy-ov-close">Cerrar</button>
        </div>
        <div style="text-align:center">
          <p style="font-size:13px;color:#94a3b8">El cliente escanea este QR para registrarse y vincularse automáticamente a la Mesa ${mesaId}.</p>
          <div class="loy-qr-box">${data.qrSvg}</div>
          <div style="font-size:11px;word-break:break-all;color:#cbd5e1;margin:8px 0">${esc(data.url)}</div>
          <div style="display:flex;gap:8px;justify-content:center;margin-top:10px">
            <button class="btn btn-sm btn-primary" id="loy-copy-qr-url">📋 Copiar enlace</button>
            <button class="btn btn-sm btn-secondary" id="loy-print-qr">🖨️ Imprimir</button>
          </div>
        </div>
      `)
      ov.querySelector('#loy-ov-close').onclick = () => this.closeOverlay()
      ov.querySelector('#loy-copy-qr-url').onclick = async () => {
        await navigator.clipboard?.writeText(data.url).catch(() => {})
        this.app.mostrarToast('Enlace QR copiado', 'success')
      }
      ov.querySelector('#loy-print-qr').onclick = () => {
        const w = window.open('', '_blank', 'width=420,height=520')
        w.document.write(`<html><body style="font-family:sans-serif;text-align:center;padding:24px"><h2>JM BOLIRANA MIX</h2><h3>Mesa ${mesaId} — Club & Vaso Polero</h3>${data.qrSvg}<p style="font-size:12px">Escanea para ganar cervezas y puntos</p></body></html>`)
        w.document.close()
        w.print()
      }
    } catch (err) {
      this.app.mostrarToast(err.message, 'error')
    }
  }

  async openTicketQrModal(ventaId, mesaId = null) {
    try {
      const qs = mesaId ? `?mesaId=${mesaId}` : ''
      const data = await this.api(`/pos/qr/ticket/${ventaId}${qs}`)
      const ov = this.openOverlay(`
        <div style="display:flex;justify-content:space-between;align-items:center;margin-bottom:10px">
          <h3 style="margin:0">🧾 QR Ticket #${esc(ventaId)}</h3>
          <button class="btn btn-sm btn-secondary" id="loy-ov-close">Cerrar</button>
        </div>
        <div style="text-align:center">
          <p style="font-size:13px;color:#94a3b8">QR firmado válido 24h para reclamar puntos y vaso de esta orden.</p>
          <div class="loy-qr-box">${data.qrSvg}</div>
          <div style="font-size:11px;word-break:break-all;color:#cbd5e1;margin:8px 0">${esc(data.url)}</div>
          <button class="btn btn-sm btn-primary" id="loy-copy-ticket-url">📋 Copiar enlace</button>
        </div>
      `)
      ov.querySelector('#loy-ov-close').onclick = () => this.closeOverlay()
      ov.querySelector('#loy-copy-ticket-url').onclick = async () => {
        await navigator.clipboard?.writeText(data.url).catch(() => {})
        this.app.mostrarToast('Enlace del ticket copiado', 'success')
      }
    } catch (err) {
      this.app.mostrarToast(err.message, 'error')
    }
  }

  async openAssignSaleModal(posSaleId, mesaId) {
    const ov = this.openOverlay(`
      <div style="display:flex;justify-content:space-between;align-items:center;margin-bottom:10px">
        <h3 style="margin:0">⚡ Asignar Ticket #${esc(posSaleId)}</h3>
        <button class="btn btn-sm btn-secondary" id="loy-ov-close">Cerrar</button>
      </div>
      <input class="input" id="loy-assign-q" placeholder="Buscar cliente por nombre o teléfono..." />
      <div id="loy-assign-res" style="margin-top:10px;max-height:280px;overflow-y:auto"></div>
    `)
    ov.querySelector('#loy-ov-close').onclick = () => this.closeOverlay()
    const input = ov.querySelector('#loy-assign-q')
    const resEl = ov.querySelector('#loy-assign-res')
    const runSearch = async () => {
      const res = await this.api(`/pos/customers/search?q=${encodeURIComponent(input.value.trim())}`)
      resEl.innerHTML = (res.customers || []).map((c) => `
        <div class="loy-cust-chip">
          <div><strong>${esc(c.name)}</strong> (${esc(c.phoneMasked)})</div>
          <button class="btn btn-sm btn-primary" data-pick-assign="${c.id}">Asignar</button>
        </div>
      `).join('') || '<p style="font-size:12px;color:#94a3b8">Sin resultados.</p>'
      resEl.querySelectorAll('[data-pick-assign]').forEach((btn) => {
        btn.onclick = async () => {
          try {
            const out = await this.api(`/pos/orders/${posSaleId}/assign`, {
              method: 'POST',
              body: JSON.stringify({ customerId: Number(btn.dataset.pickAssign) })
            })
            this.app.mostrarToast(`✅ Ticket asignado (+${out.order?.points_awarded || 0} pts)`, 'success')
            this.closeOverlay()
            if (mesaId) this.loadMesaBar(mesaId)
          } catch (err) {
            this.app.mostrarToast(err.message, 'error')
          }
        }
      })
    }
    input.oninput = () => runSearch()
    runSearch()
  }

  async openLinkCustomerModal(mesaId, cuentaId = null) {
    const cuentas = (this.app.mesaActual?.cuentas || []).filter((c) => c.estado === 'ACTIVA')
    const ov = this.openOverlay(`
      <div style="display:flex;justify-content:space-between;align-items:center;margin-bottom:10px">
        <h3 style="margin:0">🔗 Vincular Cliente a Mesa ${mesaId}</h3>
        <button class="btn btn-sm btn-secondary" id="loy-ov-close">Cerrar</button>
      </div>
      ${cuentas.length > 0 ? `
        <div style="margin-bottom:8px">
          <label style="font-size:12px;color:#94a3b8;display:block;margin-bottom:4px">Subcuenta a vincular (atribuye consumo existente y futuro):</label>
          <select class="input" id="loy-link-cuenta">
            <option value="">Toda la mesa</option>
            ${cuentas.map((c) => `<option value="${c.id}" ${Number(cuentaId) === Number(c.id) ? 'selected' : ''}>${esc(c.nombre)} (${Number(c.total || 0).toLocaleString('es-CO')})</option>`).join('')}
          </select>
        </div>
      ` : ''}
      <input class="input" id="loy-link-q" placeholder="Buscar por nombre, teléfono o código REF..." />
      <div id="loy-link-results" style="margin-top:10px;max-height:280px;overflow-y:auto"></div>
    `)
    ov.querySelector('#loy-ov-close').onclick = () => this.closeOverlay()
    const input = ov.querySelector('#loy-link-q')
    const resultsEl = ov.querySelector('#loy-link-results')

    const runSearch = async () => {
      const res = await this.api(`/pos/customers/search?q=${encodeURIComponent(input.value.trim())}`)
      resultsEl.innerHTML = (res.customers || []).map((c) => `
        <div class="loy-cust-chip">
          <div>
            <strong>${esc(c.name)}</strong> (${esc(c.phoneMasked)})
            <div style="color:#94a3b8;font-size:11px">${esc(c.tierName)} · ${c.pointsBalance} pts</div>
          </div>
          <button class="btn btn-sm btn-primary" data-pick-cust="${c.id}">Vincular</button>
        </div>
      `).join('') || '<p style="font-size:12px;color:#94a3b8">Sin resultados.</p>'

      resultsEl.querySelectorAll('[data-pick-cust]').forEach((b) => {
        b.onclick = async () => {
          const selCuenta = ov.querySelector('#loy-link-cuenta')?.value || ''
          const out = await this.api(`/pos/table/${mesaId}/link`, {
            method: 'POST',
            body: JSON.stringify({ customerId: Number(b.dataset.pickCust), cuentaId: selCuenta ? Number(selCuenta) : null })
          })
          const extra = out.attributedOrders?.length ? ` · ${out.attributedOrders.length} orden(es) atribuida(s)` : ''
          this.app.mostrarToast('Cliente vinculado' + extra, 'success')
          this.closeOverlay()
          this.loadTablesSummary()
          this.loadMesaBar(mesaId)
          this.app.renderizarMesaModal()
        }
      })
    }
    input.oninput = () => runSearch()
    runSearch()
  }

  openCouponTerminalModal(mesaId = null) {
    const ov = this.openOverlay(`
      <div style="display:flex;justify-content:space-between;align-items:center;margin-bottom:10px">
        <h3 style="margin:0">🎟️ Validar / Redimir Cupón</h3>
        <button class="btn btn-sm btn-secondary" id="loy-ov-close">Cerrar</button>
      </div>
      <div style="display:flex;gap:8px;margin-bottom:10px">
        <input class="input" id="loy-term-code" placeholder="Ej: JM-ABCD-1234" style="text-transform:uppercase" />
        <button class="btn btn-primary" id="loy-term-check">Validar</button>
      </div>
      <div id="loy-term-res"></div>
    `)
    ov.querySelector('#loy-ov-close').onclick = () => this.closeOverlay()
    ov.querySelector('#loy-term-check').onclick = async () => {
      const code = ov.querySelector('#loy-term-code').value.trim().toUpperCase()
      const resEl = ov.querySelector('#loy-term-res')
      try {
        const res = await this.api('/pos/coupons/validate', { method: 'POST', body: JSON.stringify({ code }) })
        if (!res.valid) {
          resEl.innerHTML = `<div class="loy-cust-chip" style="border-color:#ef4444;color:#fca5a5">${esc(res.reason)}</div>`
          return
        }
        const cp = res.coupon
        resEl.innerHTML = `
          <div class="loy-cust-chip" style="border-color:#22c55e">
            <div>
              <strong>${esc(cp.title)}</strong> (${esc(cp.code)})<br>
              <small style="color:#94a3b8">Cliente: ${esc(cp.customer_name)} · Vence: ${fmtDate(cp.expires_at)}</small>
            </div>
            <button class="btn btn-sm btn-success" id="loy-term-redeem">Redimir ahora</button>
          </div>
        `
        resEl.querySelector('#loy-term-redeem').onclick = async () => {
          try {
            await this.api('/pos/coupons/redeem', {
              method: 'POST',
              body: JSON.stringify({ code: cp.code, mesaId, idempotencyKey: `pos_term_${cp.code}_${Date.now()}` })
            })
            this.app.mostrarToast(`Cupón ${cp.code} redimido`, 'success')
            this.closeOverlay()
            if (mesaId) this.loadMesaBar(mesaId)
          } catch (err) {
            this.app.mostrarToast(err.message, 'error')
          }
        }
      } catch (err) {
        resEl.innerHTML = `<div style="color:#fca5a5">${esc(err.message)}</div>`
      }
    }
  }

  // ==================== PANEL ADMIN FIDELIZACIÓN ====================

  async onPageActivated() {
    await this.loadAdminData()
    this.renderAdminPage()
  }

  async loadAdminData() {
    try {
      if (this.adminTab === 'overview') {
        this.overview = await this.apiWithRetry('/admin/overview')
      } else if (this.adminTab === 'glass') {
        const res = await this.api('/admin/glass-campaigns')
        this.glassCampaigns = res.campaigns || []
      } else if (this.adminTab === 'points') {
        const [r, rw, tr] = await Promise.all([
          this.api('/admin/point-rules'),
          this.api('/admin/rewards'),
          this.api('/admin/tiers')
        ])
        this.pointRules = r.rules
        this.rewards = rw.rewards || []
        this.tiers = tr.tiers || []
      } else if (this.adminTab === 'qrs') {
        const res = await this.api('/admin/qr-campaigns')
        this.qrCampaigns = res.campaigns || []
      } else if (this.adminTab === 'customers') {
        const [c, cp] = await Promise.all([
          this.api('/admin/customers'),
          this.api('/admin/coupons')
        ])
        this.customers = c.customers || []
        this.couponsList = cp.coupons || []
      } else if (this.adminTab === 'automations') {
        const [au, otp] = await Promise.all([
          this.api('/admin/automations'),
          this.api('/admin/otp-config')
        ])
        this.automations = au
        this.otpConfig = otp.config
      }
    } catch (err) {
      this.app.mostrarToast(`Fidelización: ${err.message}`, 'error')
    }
  }

  async reloadOverview() {
    this.adminTab = 'overview'
    await this.loadAdminData()
    this.renderAdminPage()
  }

  renderAdminPage() {
    try {
      this.renderAdminPageContent()
    } catch (err) {
      console.error('[Loyalty] Error al renderizar panel:', err)
      const root = document.getElementById('fidelizacion-page')
      if (root) {
        root.innerHTML = `<div style="color:#fca5a5;font-weight:bold;padding:16px;text-align:center">⚠️ Error al renderizar Fidelización: ${esc(err.message)}. <button onclick="app.loyaltyPos.renderAdminPage()" style="margin-left:8px;background:#dc2626;color:#fff;border:none;padding:6px 12px;border-radius:4px;cursor:pointer">Reintentar</button></div>`
      }
    }
  }

  renderAdminPageContent() {
    const root = document.getElementById('fidelizacion-page')
    if (!root) return

    const tabs = [
      { id: 'overview', label: '📊 Métricas & RFM' },
      { id: 'glass', label: '🍺 Campañas de Vaso' },
      { id: 'points', label: '✨ Puntos, Catálogo y Tiers' },
      { id: 'qrs', label: '📲 QRs y Enlaces' },
      { id: 'customers', label: '👥 Clientes y Cupones' },
      { id: 'automations', label: '🤖 Automatizaciones y OTP' }
    ]

    let content = ''
    if (this.adminTab === 'overview') content = this.renderOverviewTab()
    else if (this.adminTab === 'glass') content = this.renderGlassAdminTab()
    else if (this.adminTab === 'points') content = this.renderPointsAdminTab()
    else if (this.adminTab === 'qrs') content = this.renderQrsAdminTab()
    else if (this.adminTab === 'customers') content = this.renderCustomersAdminTab()
    else if (this.adminTab === 'automations') content = this.renderAutomationsAdminTab()

    root.innerHTML = `
      <div class="page-header">
        <h2>🏆 Fidelización e Incentivos — Club Tenampa</h2>
        <button class="btn btn-sm btn-secondary" id="loy-admin-refresh">🔄 Actualizar</button>
      </div>
      <div class="loy-tabs">
        ${tabs.map((t) => `<button class="loy-tab-btn ${this.adminTab === t.id ? 'active' : ''}" data-loy-tab="${t.id}">${t.label}</button>`).join('')}
      </div>
      <div id="loy-admin-body">${content}</div>
    `

    root.querySelector('#loy-admin-refresh').onclick = async () => {
      await this.loadAdminData()
      this.renderAdminPage()
    }
    root.querySelectorAll('[data-loy-tab]').forEach((b) => {
      b.onclick = async () => {
        this.adminTab = b.dataset.loyTab
        await this.loadAdminData()
        this.renderAdminPage()
      }
    })

    this.bindAdminTabEvents(root)
  }

  renderOverviewTab() {
    const o = this.overview
    if (!o) return `<div style="color:red;font-weight:bold;padding:16px;text-align:center">⚠️ Datos de fidelización no disponibles. <button onclick="app.loyaltyPos.reloadOverview()" style="margin-left:8px;background:#dc2626;color:#fff;border:none;padding:6px 12px;border-radius:4px;cursor:pointer">Reintentar</button></div>`
    const k = o.kpis
    const liab = o.liability
    return `
      <div class="loy-kpi-grid">
        <div class="loy-kpi"><small>Clientes Registrados</small><strong>${k.totalCustomers}</strong><small style="margin-top:4px">Nuevos 30d: ${k.newCustomers30d} · Opt-in: ${k.marketingOptIn}</small></div>
        <div class="loy-kpi"><small>Conversión Escaneo → Registro</small><strong>${k.conversionRate}%</strong><small style="margin-top:4px">${k.convertedSessions} de ${k.totalSessions} sesiones</small></div>
        <div class="loy-kpi"><small>Pasivo de Puntos Vivo</small><strong>${Number(liab.points.outstanding || 0).toLocaleString('es-CO')} pts</strong><small style="margin-top:4px">Emitidos: ${liab.points.issued} · Canjeados: ${liab.points.redeemed} · Exp: ${liab.points.expired}</small></div>
        <div class="loy-kpi"><small>Cupones</small><strong>${liab.coupons.active} activos</strong><small style="margin-top:4px">Usados: ${liab.coupons.used} · Expirados: ${liab.coupons.expired} · NPS: ${k.npsAvg}/10</small></div>
      </div>

      <div class="loy-grid-2">
        <div class="loy-card">
          <h4>📍 Clientes por Origen</h4>
          <table class="loy-table"><thead><tr><th>Origen</th><th>Clientes</th></tr></thead><tbody>
            ${o.byOrigin.map((r) => `<tr><td>${esc(r.source_type)}</td><td><strong>${r.count}</strong></td></tr>`).join('') || '<tr><td colspan="2">Sin datos</td></tr>'}
          </tbody></table>
        </div>
        <div class="loy-card">
          <h4>🎯 Segmentación RFM</h4>
          <table class="loy-table"><thead><tr><th>Segmento</th><th>Clientes</th></tr></thead><tbody>
            ${o.rfmSegments.map((r) => `<tr><td>${esc(r.segment)}</td><td><strong>${r.count}</strong></td></tr>`).join('') || '<tr><td colspan="2">Sin datos</td></tr>'}
          </tbody></table>
        </div>
      </div>

      <div class="loy-grid-2">
        <div class="loy-card">
          <h4>🍺 Performance Campañas de Vaso</h4>
          <table class="loy-table"><thead><tr><th>Campaña</th><th>Participantes</th><th>Segs</th><th>Vasos</th><th>Canjes</th></tr></thead><tbody>
            ${o.glassPerformance.map((g) => `<tr><td>${esc(g.name)}</td><td>${g.participants}</td><td>${g.total_segments_awarded}</td><td><strong>${g.glasses_completed}</strong></td><td>${g.coupons_redeemed}</td></tr>`).join('') || '<tr><td colspan="5">Sin campañas</td></tr>'}
          </tbody></table>
        </div>
        <div class="loy-card">
          <h4>📅 Cohortes de Retención</h4>
          <table class="loy-table"><thead><tr><th>Cohorte</th><th>Tamaño</th><th>M0</th><th>M1</th><th>M2</th></tr></thead><tbody>
            ${o.cohorts.map((c) => `<tr><td>${esc(c.cohortMonth)}</td><td>${c.size}</td><td>${c.m0Pct}%</td><td>${c.m1Pct}%</td><td>${c.m2Pct}%</td></tr>`).join('') || '<tr><td colspan="5">Sin cohortes aún</td></tr>'}
          </tbody></table>
        </div>
      </div>

      <div class="loy-grid-2">
        <div class="loy-card">
          <h4>⚠️ Clientes en Riesgo (D+30 / D+60)</h4>
          <table class="loy-table"><thead><tr><th>Cliente</th><th>Inactivo</th><th>Visitas</th><th>Gasto</th></tr></thead><tbody>
            ${o.atRiskCustomers.map((c) => `<tr><td>${esc(c.name)} (${esc(c.phoneMasked)})</td><td>${c.recencyDays}d (${c.riskLevel})</td><td>${c.visitsCount}</td><td>${fmtMoney(c.totalSpent)}</td></tr>`).join('') || '<tr><td colspan="4">Sin clientes en riesgo</td></tr>'}
          </tbody></table>
        </div>
        <div class="loy-card">
          <h4>🍽️ Mesas / QRs con más escaneos</h4>
          <table class="loy-table"><thead><tr><th>Mesa / Campaña</th><th>Escaneos</th><th>Registros</th></tr></thead><tbody>
            ${o.topMesas.map((m) => `<tr><td>Mesa ${m.mesa_id}</td><td>${m.scans}</td><td>${m.registrations}</td></tr>`).join('')}
            ${o.topCampaigns.map((c) => `<tr><td>QR ${esc(c.name)}</td><td>${c.uses_count}</td><td>${c.registrations}</td></tr>`).join('')}
            ${(!o.topMesas.length && !o.topCampaigns.length) ? '<tr><td colspan="3">Sin escaneos registrados</td></tr>' : ''}
          </tbody></table>
        </div>
      </div>
    `
  }

  renderGlassAdminTab() {
    return `
      <div class="loy-card" style="margin-bottom:14px">
        <h4>➕ Crear / Editar Campaña de Vaso de Cerveza</h4>
        <form id="loy-form-glass">
          <div class="loy-form-grid">
            <div><label>Nombre</label><input class="input" id="gc-name" placeholder="Ej: Vaso Polero Findes" required /></div>
            <div><label>Trigger</label>
              <select class="input" id="gc-trigger">
                <option value="category">Categoría / Palabras clave</option>
                <option value="product">IDs / Nombres específicos</option>
                <option value="amount">Monto gastado ($)</option>
                <option value="visit">Por visita</option>
              </select>
            </div>
            <div><label>Keywords / IDs / Monto paso</label><input class="input" id="gc-cfg" value="poker, aguila, club, coronita, cerveza" /></div>
            <div><label>Segmentos por unidad</label><input class="input" id="gc-seg-unit" type="number" value="1" min="1" /></div>
            <div><label>Máx segmentos / día (anti-fraude)</label><input class="input" id="gc-max-day" type="number" value="6" min="1" /></div>
            <div><label>Total segmentos del vaso</label><input class="input" id="gc-total" type="number" value="10" min="1" /></div>
            <div><label>Premio al completar</label><input class="input" id="gc-reward" placeholder="1 Cerveza Nacional Gratis" required /></div>
            <div><label>Expiración cupón (días)</label><input class="input" id="gc-exp-days" type="number" value="30" min="1" /></div>
            <div><label>Ventana atribución (horas)</label><input class="input" id="gc-attr-hrs" type="number" value="24" min="1" /></div>
            <div><label>Vigencia hasta (opcional)</label><input class="input" id="gc-until" type="datetime-local" /></div>
          </div>
          <label style="display:flex;align-items:center;gap:8px;margin:10px 0;font-size:13px">
            <input type="checkbox" id="gc-reset" checked /> Resetear vaso automáticamente al completar
          </label>
          <button class="btn btn-primary" type="submit">Guardar campaña de vaso</button>
        </form>
      </div>
      <div class="loy-card">
        <h4>Campañas configuradas</h4>
        <table class="loy-table"><thead><tr><th>Nombre</th><th>Trigger</th><th>Cap día</th><th>Meta</th><th>Premio</th><th>Estado</th><th>Acción</th></tr></thead><tbody>
          ${this.glassCampaigns.map((g) => `
            <tr>
              <td><strong>${esc(g.name)}</strong></td>
              <td>${esc(g.trigger_type)}</td>
              <td>${g.max_segments_per_day}/día</td>
              <td>${g.total_segments} segs</td>
              <td>${esc(g.reward_title)}</td>
              <td>${g.active ? '✅ Activa' : '⏸️ Pausada'}</td>
              <td><button class="btn btn-sm btn-secondary" data-toggle-glass="${g.id}" data-active="${g.active ? 0 : 1}">${g.active ? 'Pausar' : 'Activar'}</button></td>
            </tr>
          `).join('')}
        </tbody></table>
      </div>
    `
  }

  renderPointsAdminTab() {
    const r = this.pointRules || {}
    return `
      <div class="loy-grid-2">
        <div class="loy-card">
          <h4>⚙️ Reglas de Acumulación y Expiración</h4>
          <form id="loy-form-rules">
            <div class="loy-form-grid">
              <div><label>Puntos por paso</label><input class="input" id="pr-pts" type="number" value="${r.pointsPerAmount || 1}" /></div>
              <div><label>Paso en pesos ($)</label><input class="input" id="pr-step" type="number" value="${r.amountStep || 1000}" /></div>
              <div><label>Bono por visita/día</label><input class="input" id="pr-visit" type="number" value="${r.visitBonus || 15}" /></div>
              <div><label>Bono Referidor</label><input class="input" id="pr-ref1" type="number" value="${r.referralReferrerBonus || 100}" /></div>
              <div><label>Bono Referido</label><input class="input" id="pr-ref2" type="number" value="${r.referralRefereeBonus || 50}" /></div>
              <div><label>Multiplicador Días Valle</label><input class="input" id="pr-val-mult" type="number" step="0.1" value="${r.valleyMultiplier || 1.5}" /></div>
              <div><label>Días Valle (0=Dom..6=Sáb)</label><input class="input" id="pr-val-days" value="${(r.valleyDays || [1,2,3]).join(',')}" /></div>
              <div><label>Expiración puntos (días)</label><input class="input" id="pr-exp" type="number" value="${r.pointsExpiryDays || 180}" /></div>
            </div>
            <button class="btn btn-primary" style="margin-top:10px" type="submit">Guardar reglas</button>
          </form>
        </div>

        <div class="loy-card">
          <h4>➕ Nueva Recompensa en Catálogo</h4>
          <form id="loy-form-reward">
            <div class="loy-form-grid">
              <div><label>Nombre</label><input class="input" id="rw-name" placeholder="Cerveza Club Colombia" required /></div>
              <div><label>Costo (pts)</label><input class="input" id="rw-cost" type="number" value="150" required /></div>
              <div><label>Categoría</label><input class="input" id="rw-cat" value="bebidas" /></div>
              <div><label>Emoji</label><input class="input" id="rw-emoji" value="🍺" /></div>
              <div><label>Descripción</label><input class="input" id="rw-desc" placeholder="Canjeable en barra o mesa" /></div>
              <div><label>Nivel mínimo (1-4)</label><input class="input" id="rw-tier" type="number" value="0" /></div>
            </div>
            <button class="btn btn-primary" style="margin-top:10px" type="submit">Agregar recompensa</button>
          </form>
        </div>
      </div>

      <div class="loy-grid-2">
        <div class="loy-card">
          <h4>🎁 Catálogo Actual</h4>
          <table class="loy-table"><thead><tr><th>Premio</th><th>Costo</th><th>Estado</th><th>Acción</th></tr></thead><tbody>
            ${this.rewards.map((rw) => `
              <tr>
                <td>${esc(rw.image_emoji)} ${esc(rw.name)}</td>
                <td>${rw.points_cost} pts</td>
                <td>${rw.active ? 'Activo' : 'Inactivo'}</td>
                <td><button class="btn btn-sm btn-secondary" data-toggle-reward="${rw.id}" data-active="${rw.active ? 0 : 1}">${rw.active ? 'Ocultar' : 'Activar'}</button></td>
              </tr>
            `).join('')}
          </tbody></table>
        </div>
        <div class="loy-card">
          <h4>👑 Tiers / Niveles</h4>
          <table class="loy-table"><thead><tr><th>Nivel</th><th>Pts Hist.</th><th>Multiplicador</th><th>Acción</th></tr></thead><tbody>
            ${this.tiers.map((t) => `
              <tr>
                <td><strong>${esc(t.name)}</strong></td>
                <td>${t.min_lifetime_points}</td>
                <td>${t.points_multiplier}x</td>
                <td><button class="btn btn-sm btn-secondary" data-edit-tier="${t.id}">Editar</button></td>
              </tr>
            `).join('')}
          </tbody></table>
        </div>
      </div>
    `
  }

  renderQrsAdminTab() {
    const mesas = this.app.mesas || []
    return `
      <div class="loy-grid-2">
        <div class="loy-card">
          <h4>🍽️ QR por Mesa y Enlaces Personalizados</h4>
          <div style="display:flex;gap:8px;margin-bottom:10px">
            <select class="input" id="loy-qr-mesa-select">
              ${mesas.map((m) => `<option value="${m.id}">Mesa ${m.numero} — ${esc(m.nombre || '')}</option>`).join('') || '<option value="1">Mesa 1</option>'}
            </select>
            <button class="btn btn-primary" id="loy-gen-mesa-qr">Generar QR</button>
          </div>
          <hr style="border-color:rgba(148,163,184,0.15);margin:12px 0" />
          <form id="loy-form-custom-link">
            <div class="loy-form-grid">
              <div><label>Etiqueta origen</label><input class="input" id="cl-label" placeholder="Ej: instagram_bio" required /></div>
              <div><label>Vigencia (horas)</label><input class="input" id="cl-ttl" type="number" value="168" /></div>
            </div>
            <button class="btn btn-secondary" style="margin-top:8px" type="submit">Generar enlace personalizado + QR</button>
          </form>
          <div id="loy-custom-link-out" style="margin-top:10px"></div>
        </div>

        <div class="loy-card">
          <h4>🎉 Crear Campaña / Evento QR</h4>
          <form id="loy-form-qr-camp">
            <div class="loy-form-grid">
              <div><label>Nombre campaña</label><input class="input" id="qc-name" placeholder="Torneo Bolirana Viernes" required /></div>
              <div><label>Puntos bienvenida</label><input class="input" id="qc-bonus" type="number" value="50" /></div>
              <div><label>Expira el (opcional)</label><input class="input" id="qc-exp" type="datetime-local" /></div>
              <div><label>Límite usos (opcional)</label><input class="input" id="qc-max" type="number" /></div>
            </div>
            <button class="btn btn-primary" style="margin-top:10px" type="submit">Crear QR de Campaña</button>
          </form>
        </div>
      </div>

      <div class="loy-card">
        <h4>Campañas QR activas</h4>
        <div class="loy-grid-2">
          ${this.qrCampaigns.map((c) => `
            <div class="loy-cust-chip" style="align-items:flex-start">
              <div>
                <strong>${esc(c.name)}</strong> (${esc(c.code)})<br>
                <small style="color:#94a3b8">Usos: ${c.uses_count}${c.max_uses ? '/' + c.max_uses : ''} · Bono: +${c.bonus_points} pts · Exp: ${fmtDate(c.expires_at)}</small>
                <div style="font-size:11px;word-break:break-all;margin-top:4px;color:#cbd5e1">${esc(c.url)}</div>
              </div>
              <div class="loy-qr-box" style="padding:6px;max-width:110px">${c.qrSvg}</div>
            </div>
          `).join('')}
        </div>
      </div>
    `
  }

  renderCustomersAdminTab() {
    return `
      <div class="loy-grid-2">
        <div class="loy-card">
          <h4>👥 Buscar Clientes</h4>
          <div style="display:flex;gap:8px;margin-bottom:10px">
            <input class="input" id="loy-cust-search" placeholder="Nombre, teléfono o código REF..." />
            <button class="btn btn-primary" id="loy-cust-search-btn">Buscar</button>
          </div>
          <div style="max-height:360px;overflow-y:auto">
            <table class="loy-table"><thead><tr><th>Cliente</th><th>Nivel</th><th>Puntos</th><th>Visitas</th><th></th></tr></thead><tbody id="loy-cust-tbody">
              ${this.customers.map((c) => `
                <tr>
                  <td><strong>${esc(c.name)}</strong><br><small style="color:#94a3b8">${esc(c.phoneMasked)} · ${esc(c.sourceType)}</small></td>
                  <td>${esc(c.tierName)}</td>
                  <td><strong>${c.pointsBalance}</strong></td>
                  <td>${c.visitsCount} (${fmtMoney(c.totalSpent)})</td>
                  <td><button class="btn btn-sm btn-secondary" data-inspect-cust="${c.id}">Ledger</button></td>
                </tr>
              `).join('')}
            </tbody></table>
          </div>
        </div>

        <div class="loy-card">
          <h4>🎟️ Terminal de Cupones</h4>
          <button class="btn btn-primary" id="loy-open-term-btn" style="margin-bottom:12px">Validar / Redimir Cupón por Código</button>
          <div style="max-height:320px;overflow-y:auto">
            <table class="loy-table"><thead><tr><th>Código</th><th>Cliente</th><th>Premio</th><th>Estado</th></tr></thead><tbody>
              ${this.couponsList.slice(0, 30).map((cp) => `
                <tr>
                  <td><code>${esc(cp.code)}</code></td>
                  <td>${esc(cp.customer_name)}</td>
                  <td>${esc(cp.title)}</td>
                  <td>${esc(cp.status)}</td>
                </tr>
              `).join('')}
            </tbody></table>
          </div>
        </div>
      </div>
      ${this.selectedCustomerDetail ? this.renderCustomerDetailPanel() : ''}
    `
  }

  renderCustomerDetailPanel() {
    const d = this.selectedCustomerDetail
    const c = d.customer
    return `
      <div class="loy-card">
        <div style="display:flex;justify-content:space-between;align-items:center;margin-bottom:10px">
          <h4>📒 Ledger Auditable: ${esc(c.name)} (${esc(c.phoneMasked)}) — ${d.points.balance} pts</h4>
          <div style="display:flex;gap:8px">
            <button class="btn btn-sm btn-primary" id="loy-adj-pts-btn">± Ajustar Puntos</button>
          </div>
        </div>
        <div class="loy-grid-2">
          <div>
            <strong>Movimientos de Puntos</strong>
            <table class="loy-table"><thead><tr><th>Tipo</th><th>Delta</th><th>Descripción</th><th></th></tr></thead><tbody>
              ${d.points.history.map((h) => `
                <tr>
                  <td>${esc(h.entry_type)}</td>
                  <td><strong>${h.points_delta > 0 ? '+' : ''}${h.points_delta}</strong></td>
                  <td>${esc(h.description)}</td>
                  <td>${h.entry_type !== 'REVERSAL' ? `<button class="btn btn-sm btn-secondary" data-rev-pts="${h.id}">Revertir</button>` : ''}</td>
                </tr>
              `).join('')}
            </tbody></table>
          </div>
          <div>
            <strong>Movimientos del Vaso</strong>
            <table class="loy-table"><thead><tr><th>Campaña</th><th>Delta</th><th>Descripción</th><th></th></tr></thead><tbody>
              ${d.glassHistory.map((h) => `
                <tr>
                  <td>${esc(h.campaign_name)}</td>
                  <td><strong>${h.segments_delta > 0 ? '+' : ''}${h.segments_delta}</strong></td>
                  <td>${esc(h.description)}</td>
                  <td>${h.entry_type !== 'REVERSAL' ? `<button class="btn btn-sm btn-secondary" data-rev-glass="${h.id}">Revertir</button>` : ''}</td>
                </tr>
              `).join('')}
            </tbody></table>
          </div>
        </div>
      </div>
    `
  }

  renderAutomationsAdminTab() {
    const jobs = this.automations.jobs || []
    const otp = this.otpConfig || {}
    return `
      <div class="loy-grid-2">
        <div class="loy-card">
          <div style="display:flex;justify-content:space-between;align-items:center;margin-bottom:10px">
            <h4 style="margin:0">🤖 Jobs Programados (cada 15 min)</h4>
            <div style="display:flex;gap:6px">
              <button class="btn btn-sm btn-primary" id="loy-run-jobs-btn">▶️ Ejecutar ahora</button>
              <button class="btn btn-sm btn-secondary" id="loy-create-job-btn">➕ Crear job</button>
            </div>
          </div>
          <table class="loy-table"><thead><tr><th>Job</th><th>Última ejecución</th><th>Estado</th><th>Acción</th><th>Configuración</th></tr></thead><tbody>
            ${jobs.map((j) => `
              <tr>
                <td><strong>${esc(j.name)}</strong><br><small style="color:#94a3b8">${esc(j.job_key)}</small></td>
                <td>${j.last_run_at ? fmtDate(j.last_run_at) : 'Nunca'}</td>
                <td>${j.enabled ? '✅ Activo' : '⏸️ Pausado'}</td>
                <td><button class="btn btn-sm btn-secondary" data-toggle-job="${esc(j.job_key)}" data-enabled="${j.enabled ? 0 : 1}">${j.enabled ? 'Pausar' : 'Activar'}</button></td>
                <td><button class="btn btn-sm btn-secondary" data-config-job="${esc(j.job_key)}">⚙️</button></td>
              </tr>
            `).join('')}
          </tbody></table>
        </div>

        <div class="loy-card">
          <h4>📱 Configuración Proveedor OTP / Mensajería</h4>
          <form id="loy-form-otp">
            <div class="loy-form-grid">
              <div><label>Proveedor</label>
                <select class="input" id="otp-prov">
                  <option value="console_demo" ${otp.provider === 'console_demo' ? 'selected' : ''}>Demo Local (muestra código en pantalla)</option>
                  <option value="whatsapp_cloud" ${otp.provider === 'whatsapp_cloud' ? 'selected' : ''}>WhatsApp Cloud API (Meta)</option>
                  <option value="twilio" ${otp.provider === 'twilio' ? 'selected' : ''}>Twilio SMS / WhatsApp</option>
                  <option value="webhook" ${otp.provider === 'webhook' ? 'selected' : ''}>Webhook HTTP personalizado</option>
                </select>
              </div>
              <div><label>Prefijo País</label><input class="input" id="otp-country" value="${esc(otp.defaultCountry || '+57')}" /></div>
              <div><label>WhatsApp Phone ID</label><input class="input" id="otp-wa-id" value="${esc(otp.whatsappPhoneNumberId || '')}" /></div>
              <div><label>WhatsApp Token</label><input class="input" id="otp-wa-tok" type="password" value="${esc(otp.whatsappToken || '')}" /></div>
              <div><label>Twilio Account SID</label><input class="input" id="otp-tw-sid" value="${esc(otp.twilioAccountSid || '')}" /></div>
              <div><label>Twilio Auth Token</label><input class="input" id="otp-tw-tok" type="password" value="${esc(otp.twilioAuthToken || '')}" /></div>
              <div><label>Twilio From</label><input class="input" id="otp-tw-from" value="${esc(otp.twilioFrom || '')}" /></div>
              <div><label>Webhook URL</label><input class="input" id="otp-wh-url" value="${esc(otp.webhookUrl || '')}" /></div>
            </div>
            <button class="btn btn-primary" style="margin-top:10px" type="submit">Guardar configuración OTP</button>
          </form>
        </div>
      </div>
    `
  }

  // ==================== EDITOR DE PARÁMETROS POR JOB ====================

  jobConfigFields(jobKey) {
    const fields = {
      d1_no_return: [
        { key: 'hoursMin', label: 'Horas mínimas sin compra', type: 'number', placeholder: '24' },
        { key: 'hoursMax', label: 'Horas máximas sin compra', type: 'number', placeholder: '72' },
        { key: 'bonusCouponTitle', label: 'Título del cupón de bienvenida', type: 'text', placeholder: '10% DTO primera ronda' },
        { key: 'bonusValue', label: 'Valor del cupón', type: 'number', placeholder: '10' }
      ],
      inactive_30d: [
        { key: 'inactiveDays', label: 'Días de inactividad', type: 'number', placeholder: '30' },
        { key: 'message', label: 'Mensaje al cliente', type: 'text', placeholder: '¡Te extrañamos! Vuelve esta semana.' },
        { key: 'couponTitle', label: 'Título del cupón', type: 'text', placeholder: 'Cerveza de bienvenida' },
        { key: 'rewardValue', label: 'Valor del cupón', type: 'number', placeholder: '5000' }
      ],
      inactive_60d: [
        { key: 'inactiveDays', label: 'Días de inactividad', type: 'number', placeholder: '60' },
        { key: 'message', label: 'Mensaje al cliente', type: 'text', placeholder: '¡Regalo especial por tu regreso!' },
        { key: 'couponTitle', label: 'Título del cupón', type: 'text', placeholder: 'Cerveza de bienvenida por tu regreso' },
        { key: 'rewardValue', label: 'Valor del cupón', type: 'number', placeholder: '5000' }
      ],
      birthday_promo: [
        { key: 'bonusPoints', label: 'Puntos de cumpleaños', type: 'number', placeholder: '150' },
        { key: 'couponTitle', label: 'Título del cupón', type: 'text', placeholder: '1 Cerveza Cumpleañera Gratis' },
        { key: 'rewardValue', label: 'Valor del cupón', type: 'number', placeholder: '5000' }
      ],
      points_expiring: [
        { key: 'warningDays', label: 'Días de aviso antes de expirar', type: 'number', placeholder: '7' }
      ],
      post_visit_nps: [
        { key: 'hoursMin', label: 'Horas mínimas después de visita', type: 'number', placeholder: '2' },
        { key: 'hoursMax', label: 'Horas máximas después de visita', type: 'number', placeholder: '48' }
      ]
    }
    return fields[jobKey] || []
  }

  async openJobConfigModal(jobKey, currentConfig = {}) {
    const fields = this.jobConfigFields(jobKey)
    if (fields.length === 0) {
      this.app.mostrarToast(`No hay parámetros configurables para ${jobKey}`, 'error')
      return
    }

    const inputsHtml = fields.map((f) => {
      const val = currentConfig[f.key] ?? ''
      return `
        <div style="margin-bottom:8px">
          <label style="font-size:12px;color:#94a3b8;display:block;margin-bottom:3px">${esc(f.label)}</label>
          <input class="input" data-cfg-key="${esc(f.key)}" type="${f.type}" value="${esc(val)}" placeholder="${esc(f.placeholder || '')}" />
        </div>
      `
    }).join('')

    const ov = this.openOverlay(`
      <div style="display:flex;justify-content:space-between;align-items:center;margin-bottom:10px">
        <h4 style="margin:0">⚙️ Configurar: ${esc(jobKey)}</h4>
        <button class="btn btn-sm btn-secondary" id="loy-cfg-close">Cerrar</button>
      </div>
      <form id="loy-form-job-config">
        ${inputsHtml}
        <div style="display:flex;gap:8px;justify-content:flex-end;margin-top:12px">
          <button class="btn btn-sm btn-secondary" id="loy-cfg-cancel" type="button">Cancelar</button>
          <button class="btn btn-sm btn-primary" type="submit" id="loy-cfg-save">Guardar</button>
        </div>
      </form>
    `)

    ov.querySelector('#loy-cfg-close').onclick = () => this.closeOverlay()
    ov.querySelector('#loy-cfg-cancel').onclick = () => this.closeOverlay()

    ov.querySelector('#loy-form-job-config').onsubmit = async (e) => {
      e.preventDefault()
      const config = {}
      ov.querySelectorAll('[data-cfg-key]').forEach((input) => {
        const key = input.dataset.cfgKey
        const val = input.type === 'number' ? Number(input.value) : input.value
        config[key] = val
      })
      try {
        await this.api(`/admin/automations/${jobKey}`, {
          method: 'PUT',
          body: JSON.stringify({ enabled: true, config })
        })
        this.app.mostrarToast(`Configuración guardada para ${jobKey}`, 'success')
        this.closeOverlay()
        await this.loadAdminData()
        this.renderAdminPage()
      } catch (err) {
        this.app.mostrarToast(`Error guardando ${jobKey}: ${err.message}`, 'error')
      }
    }
  }

  // ==================== CONSTRUCTOR DE JOBS PERSONALIZADOS ====================

  async openCreateJobModal() {
    const triggerTypes = [
      { key: 'inactivity', label: 'Inactividad (cliente sin visita en X días)' },
      { key: 'birthday', label: 'Cumpleaños del cliente' },
      { key: 'spend_threshold', label: 'Gasto acumulado (más de X pesos)' },
      { key: 'rfm_segment', label: 'Segmento RFM específico' },
      { key: 'day_of_week', label: 'Día de la semana específico' }
    ]

    const actionTypes = [
      { key: 'send_message', label: 'Enviar mensaje (WhatsApp / in-app)' },
      { key: 'award_points', label: 'Regalar puntos' },
      { key: 'issue_coupon', label: 'Emitir cupón' },
      { key: 'in_app_notification', label: 'Solo notificación in-app' }
    ]

    const ov = this.openOverlay(`
      <div style="display:flex;justify-content:space-between;align-items:center;margin-bottom:14px">
        <div>
          <h4 style="margin:0 0 2px">➕ Crear Job Personalizado</h4>
          <small style="color:#94a3b8">Configura un disparo automático para tus clientes del Club</small>
        </div>
        <button class="btn-modal-secondary" id="loy-create-cfg-close" style="padding:6px 12px;font-size:13px">Cerrar</button>
      </div>
      <form id="loy-form-create-job">
        <div class="cj-section">
          <div class="cj-section-title">📋 Datos del job<span style="font-weight:400;font-size:10px">Información básica</span></div>
          <div style="margin-bottom:8px">
            <label style="font-size:12px;color:#94a3b8;display:block;margin-bottom:3px">Nombre del job</label>
            <input class="input" id="cj-name" type="text" placeholder="Ej: Reactivación clientes VIP" required />
          </div>
          <div style="margin-bottom:8px">
            <label style="font-size:12px;color:#94a3b8;display:block;margin-bottom:3px">Clave (job_key)</label>
            <input class="input" id="cj-key" type="text" placeholder="Ej: mi_job_personalizado" required />
            <small style="color:#64748b;font-size:10px">Solo letras, números y guión bajo. Sin espacios.</small>
          </div>
        </div>

        <div class="cj-section">
          <div class="cj-section-title">🎯 Disparador<span style="font-weight:400;font-size:10px">¿Cuándo se ejecuta?</span></div>
          <div style="margin-bottom:8px">
            <label style="font-size:12px;color:#94a3b8;display:block;margin-bottom:3px">Tipo de disparador</label>
            <select class="input" id="cj-trigger">
              ${triggerTypes.map(t => `<option value="${t.key}">${t.label}</option>`).join('')}
            </select>
          </div>
          <div id="cj-trigger-config"></div>
        </div>

        <div class="cj-section">
          <div class="cj-section-title">⚡ Acción<span style="font-weight:400;font-size:10px">¿Qué hace al disparar?</span></div>
          <div style="margin-bottom:8px">
            <label style="font-size:12px;color:#94a3b8;display:block;margin-bottom:3px">Tipo de acción</label>
            <select class="input" id="cj-action">
              ${actionTypes.map(a => `<option value="${a.key}">${a.label}</option>`).join('')}
            </select>
          </div>
          <div id="cj-action-config"></div>
        </div>

        <div style="display:flex;gap:10px;justify-content:flex-end;margin-top:16px;padding-top:14px;border-top:1px solid rgba(148,163,184,0.15)">
          <button class="btn-modal-secondary" id="loy-create-cfg-cancel" type="button">Cancelar</button>
          <button class="btn-modal-secondary" id="loy-create-cfg-preview" type="button">🔍 Vista previa</button>
          <button class="btn-modal-primary" type="submit" id="loy-create-cfg-save">Crear job</button>
        </div>
      </form>
    `)

    ov.querySelector('#loy-create-cfg-close').onclick = () => this.closeOverlay()
    ov.querySelector('#loy-create-cfg-cancel').onclick = () => this.closeOverlay()
    ov.querySelector('#loy-create-cfg-preview').onclick = async () => {
      const triggerType = ov.querySelector('#cj-trigger').value
      const triggerConfig = {}
      if (triggerType === 'inactivity') {
        triggerConfig.inactiveDays = Number(ov.querySelector('#cj-inactive-days').value)
      } else if (triggerType === 'spend_threshold') {
        triggerConfig.minSpent = Number(ov.querySelector('#cj-min-spent').value)
      } else if (triggerType === 'rfm_segment') {
        triggerConfig.rfmSegment = ov.querySelector('#cj-rfm-segment').value
      } else if (triggerType === 'day_of_week') {
        triggerConfig.dayOfWeek = Number(ov.querySelector('#cj-day-of-week').value)
      }

      try {
        const res = await this.api('/admin/automations/preview', {
          method: 'POST',
          body: JSON.stringify({ trigger_type: triggerType, trigger_config: triggerConfig })
        })
        this.app.mostrarToast(`🔍 Impacto estimado: ${res.estimated_customers} clientes`, 'success')
      } catch (err) {
        this.app.mostrarToast(`Error en vista previa: ${err.message}`, 'error')
      }
    }

    // Mostrar campos según trigger seleccionado
    const triggerSelect = ov.querySelector('#cj-trigger')
    const triggerConfigEl = ov.querySelector('#cj-trigger-config')
    const actionSelect = ov.querySelector('#cj-action')
    const actionConfigEl = ov.querySelector('#cj-action-config')

    function renderTriggerConfig() {
      const t = triggerSelect.value
      let html = ''
      if (t === 'inactivity') {
        html = `
          <div style="margin-bottom:8px">
            <label style="font-size:12px;color:#94a3b8;display:block;margin-bottom:3px">Días de inactividad</label>
            <input class="input" id="cj-inactive-days" type="number" value="30" required />
          </div>
        `
      } else if (t === 'spend_threshold') {
        html = `
          <div style="margin-bottom:8px">
            <label style="font-size:12px;color:#94a3b8;display:block;margin-bottom:3px">Gasto mínimo acumulado (COP)</label>
            <input class="input" id="cj-min-spent" type="number" value="100000" required />
          </div>
        `
      } else if (t === 'rfm_segment') {
        html = `
          <div style="margin-bottom:8px">
            <label style="font-size:12px;color:#94a3b8;display:block;margin-bottom:3px">Segmento RFM</label>
            <select class="input" id="cj-rfm-segment">
              <option value="champions">Champions</option>
              <option value="leales">Leales</option>
              <option value="potenciales">Potenciales</option>
              <option value="en_riesgo">En Riesgo</option>
              <option value="dormidos">Dormidos</option>
              <option value="nuevos_sin_compra">Nuevos sin compra</option>
            </select>
          </div>
        `
      } else if (t === 'day_of_week') {
        html = `
          <div style="margin-bottom:8px">
            <label style="font-size:12px;color:#94a3b8;display:block;margin-bottom:3px">Día de la semana (0=Dom, 1=Lun, ... 6=Sáb)</label>
            <input class="input" id="cj-day-of-week" type="number" value="${new Date().getDay()}" min="0" max="6" required />
          </div>
        `
      }
      triggerConfigEl.innerHTML = html
    }

    function renderActionConfig() {
      const a = actionSelect.value
      let html = ''
      if (a === 'send_message' || a === 'in_app_notification') {
        html = `
          <div style="margin-bottom:8px">
            <label style="font-size:12px;color:#94a3b8;display:block;margin-bottom:3px">Título</label>
            <input class="input" id="cj-action-title" type="text" placeholder="¡Hola!" required />
          </div>
          <div style="margin-bottom:8px">
            <label style="font-size:12px;color:#94a3b8;display:block;margin-bottom:3px">Mensaje</label>
            <div style="display:flex;gap:6px;flex-wrap:wrap;margin-bottom:6px">
              <button type="button" class="btn-modal-secondary" style="padding:4px 8px;font-size:11px" data-insert-var="nombre">👤 {{nombre}}</button>
              <button type="button" class="btn-modal-secondary" style="padding:4px 8px;font-size:11px" data-insert-var="puntos">✨ {{puntos}}</button>
              <button type="button" class="btn-modal-secondary" style="padding:4px 8px;font-size:11px" data-insert-var="cupón">🎟️ {{cupón}}</button>
              <button type="button" class="btn-modal-secondary" style="padding:4px 8px;font-size:11px" data-insert-var="mesa">🪑 {{mesa}}</button>
              <button type="button" class="btn-modal-secondary" style="padding:4px 8px;font-size:11px" data-insert-var="puntos_balance">💰 {{puntos_balance}}</button>
              <button type="button" class="btn-modal-secondary" style="padding:4px 8px;font-size:11px" data-insert-var="tier">🏆 {{tier}}</button>
              <button type="button" class="btn-modal-secondary" style="padding:4px 8px;font-size:11px" data-insert-var="telefono">📱 {{telefono}}</button>
            </div>
            <input class="input" id="cj-action-message" type="text" placeholder="Hola {{nombre}}, tienes un mensaje de JM Bolirana Mix" required />
            <div id="cj-message-preview" style="margin-top:6px;padding:8px;background:rgba(15,23,42,0.6);border:1px solid rgba(148,163,184,0.2);border-radius:6px;font-size:12px;color:#cbd5e1;min-height:36px"></div>
          </div>
          ${a === 'send_message' ? `
          <div style="margin-bottom:8px">
            <label style="font-size:12px;color:#94a3b8;display:block;margin-bottom:3px">Enviar por WhatsApp/SMS externo</label>
            <select class="input" id="cj-action-send-external">
              <option value="false">No (solo in-app)</option>
              <option value="true">Sí (requiere proveedor OTP configurado)</option>
            </select>
          </div>
          ` : ''}
        `
      } else if (a === 'award_points') {
        html = `
          <div style="margin-bottom:8px">
            <label style="font-size:12px;color:#94a3b8;display:block;margin-bottom:3px">Puntos a regalar</label>
            <input class="input" id="cj-action-points" type="number" value="50" required />
          </div>
          <div style="margin-bottom:8px">
            <label style="font-size:12px;color:#94a3b8;display:block;margin-bottom:3px">Descripción</label>
            <input class="input" id="cj-action-desc" type="text" placeholder="Puntos por fidelidad" required />
          </div>
        `
      } else if (a === 'issue_coupon') {
        html = `
          <div style="margin-bottom:8px">
            <label style="font-size:12px;color:#94a3b8;display:block;margin-bottom:3px">Título del cupón</label>
            <input class="input" id="cj-action-coupon-title" type="text" placeholder="Cerveza de bienvenida" required />
          </div>
          <div style="margin-bottom:8px">
            <label style="font-size:12px;color:#94a3b8;display:block;margin-bottom:3px">Valor (COP)</label>
            <input class="input" id="cj-action-coupon-value" type="number" value="5000" required />
          </div>
          <div style="margin-bottom:8px">
            <label style="font-size:12px;color:#94a3b8;display:block;margin-bottom:3px">Días de expiración</label>
            <input class="input" id="cj-action-coupon-days" type="number" value="15" required />
          </div>
        `
      }
      actionConfigEl.innerHTML = html
    }

    triggerSelect.onchange = renderTriggerConfig
    actionSelect.onchange = renderActionConfig
    renderTriggerConfig()
    renderActionConfig()

    // Configurar botones de inserción de variables y previsualización
    function updateMessagePreview() {
      const msgInput = ov.querySelector('#cj-action-message')
      const previewEl = ov.querySelector('#cj-message-preview')
      if (!msgInput || !previewEl) return
      const raw = msgInput.value || ''
      const preview = raw
        .replace(/\{\{nombre\}\}/g, '<strong>Juan Pérez</strong>')
        .replace(/\{\{puntos\}\}/g, '<strong>150</strong>')
        .replace(/\{\{cup[oó]n\}\}/g, '<strong>JM-ABCD-1234</strong>')
        .replace(/\{\{mesa\}\}/g, '<strong>Mesa 5</strong>')
        .replace(/\{\{puntos_balance\}\}/g, '<strong>1.250</strong>')
        .replace(/\{\{tier\}\}/g, '<strong>Plata</strong>')
        .replace(/\{\{telefono\}\}/g, '<strong>300***1234</strong>')
      previewEl.innerHTML = preview || '<em style="color:#94a3b8">Escribe un mensaje con variables...</em>'
    }

    // Botones de inserción de variables
    ov.querySelectorAll('[data-insert-var]').forEach((btn) => {
      btn.onclick = function() {
        const msgInput = ov.querySelector('#cj-action-message')
        if (!msgInput) return
        const varName = btn.dataset.insertVar
        const start = msgInput.selectionStart
        const end = msgInput.selectionEnd
        const before = msgInput.value.slice(0, start)
        const after = msgInput.value.slice(end)
        msgInput.value = before + '{{' + varName + '}}' + after
        msgInput.focus()
        msgInput.selectionStart = msgInput.selectionEnd = start + varName.length + 4
        updateMessagePreview()
      }
    })
  
    // Actualizar previsualización en tiempo real
    const msgInput = ov.querySelector('#cj-action-message')
    if (msgInput) {
      msgInput.addEventListener('input', updateMessagePreview)
      msgInput.addEventListener('keyup', updateMessagePreview)
      updateMessagePreview()
    }

    ov.querySelector('#loy-form-create-job').onsubmit = async (e) => {
      e.preventDefault()
      const triggerType = triggerSelect.value
      const actionType = actionSelect.value
      const triggerConfig = {}
      const actionConfig = {}

      if (triggerType === 'inactivity') {
        triggerConfig.inactiveDays = Number(ov.querySelector('#cj-inactive-days').value)
      } else if (triggerType === 'spend_threshold') {
        triggerConfig.minSpent = Number(ov.querySelector('#cj-min-spent').value)
      } else if (triggerType === 'rfm_segment') {
        triggerConfig.rfmSegment = ov.querySelector('#cj-rfm-segment').value
      } else if (triggerType === 'day_of_week') {
        triggerConfig.dayOfWeek = Number(ov.querySelector('#cj-day-of-week').value)
      }

      if (actionType === 'send_message' || actionType === 'in_app_notification') {
        actionConfig.title = ov.querySelector('#cj-action-title').value.trim()
        actionConfig.message = ov.querySelector('#cj-action-message').value.trim()
        if (actionType === 'send_message') {
          actionConfig.sendExternal = ov.querySelector('#cj-action-send-external').value === 'true'
        }
      } else if (actionType === 'award_points') {
        actionConfig.points = Number(ov.querySelector('#cj-action-points').value)
        actionConfig.description = ov.querySelector('#cj-action-desc').value.trim()
      } else if (actionType === 'issue_coupon') {
        actionConfig.title = ov.querySelector('#cj-action-coupon-title').value.trim()
        actionConfig.rewardValue = Number(ov.querySelector('#cj-action-coupon-value').value)
        actionConfig.expiryDays = Number(ov.querySelector('#cj-action-coupon-days').value)
      }

      const jobKey = ov.querySelector('#cj-key').value.trim()
      const name = ov.querySelector('#cj-name').value.trim()

      if (!jobKey || !name) {
        this.app.mostrarToast('Nombre y clave son obligatorios', 'error')
        return
      }
      if (!/^[a-z0-9_]+$/.test(jobKey)) {
        this.app.mostrarToast('Clave inválida: solo letras, números y guión bajo', 'error')
        return
      }

      try {
        const res = await this.api('/admin/automations', {
          method: 'POST',
          body: JSON.stringify({
            job_key: jobKey,
            name,
            enabled: true,
            config: {
              trigger_type: triggerType,
              trigger_config: triggerConfig,
              action_type: actionType,
              action_config: actionConfig
            }
          })
        })
        this.app.mostrarToast(`Job "${name}" creado`, 'success')
        this.closeOverlay()
        await this.loadAdminData()
        this.renderAdminPage()
      } catch (err) {
        this.app.mostrarToast(`Error creando job: ${err.message}`, 'error')
      }
    }
  }

  bindAdminTabEvents(root) {
    const fGlass = root.querySelector('#loy-form-glass')
    if (fGlass) {
      fGlass.onsubmit = async (e) => {
        e.preventDefault()
        const trig = root.querySelector('#gc-trigger').value
        const rawCfg = root.querySelector('#gc-cfg').value
        let triggerConfig = {}
        if (trig === 'category') triggerConfig = { keywords: rawCfg.split(',').map((s) => s.trim()).filter(Boolean) }
        else if (trig === 'product') triggerConfig = { productNames: rawCfg.split(',').map((s) => s.trim()).filter(Boolean) }
        else if (trig === 'amount') triggerConfig = { amountStep: Number(rawCfg) || 10000 }

        try {
          await this.api('/admin/glass-campaigns', {
            method: 'POST',
            body: JSON.stringify({
              name: root.querySelector('#gc-name').value.trim(),
              triggerType: trig,
              triggerConfig,
              segmentsPerUnit: Number(root.querySelector('#gc-seg-unit').value || 1),
              maxSegmentsPerDay: Number(root.querySelector('#gc-max-day').value || 6),
              totalSegments: Number(root.querySelector('#gc-total').value || 10),
              rewardTitle: root.querySelector('#gc-reward').value.trim(),
              couponExpiryDays: Number(root.querySelector('#gc-exp-days').value || 30),
              attributionWindowHours: Number(root.querySelector('#gc-attr-hrs').value || 24),
              validUntil: root.querySelector('#gc-until').value ? new Date(root.querySelector('#gc-until').value).toISOString() : null,
              resetOnComplete: root.querySelector('#gc-reset').checked
            })
          })
          this.app.mostrarToast('Campaña de vaso creada', 'success')
          await this.loadAdminData()
          this.renderAdminPage()
        } catch (err) {
          this.app.mostrarToast(err.message, 'error')
        }
      }
    }

    root.querySelectorAll('[data-toggle-glass]').forEach((b) => {
      b.onclick = async () => {
        await this.api(`/admin/glass-campaigns/${b.dataset.toggleGlass}`, {
          method: 'PUT',
          body: JSON.stringify({ active: b.dataset.active === '1' })
        })
        await this.loadAdminData()
        this.renderAdminPage()
      }
    })

    const fRules = root.querySelector('#loy-form-rules')
    if (fRules) {
      fRules.onsubmit = async (e) => {
        e.preventDefault()
        await this.api('/admin/point-rules', {
          method: 'PUT',
          body: JSON.stringify({
            pointsPerAmount: Number(root.querySelector('#pr-pts').value),
            amountStep: Number(root.querySelector('#pr-step').value),
            visitBonus: Number(root.querySelector('#pr-visit').value),
            referralReferrerBonus: Number(root.querySelector('#pr-ref1').value),
            referralRefereeBonus: Number(root.querySelector('#pr-ref2').value),
            valleyMultiplier: Number(root.querySelector('#pr-val-mult').value),
            valleyDays: root.querySelector('#pr-val-days').value.split(',').map((n) => Number(n.trim())).filter((n) => !Number.isNaN(n)),
            pointsExpiryDays: Number(root.querySelector('#pr-exp').value)
          })
        })
        this.app.mostrarToast('Reglas de puntos actualizadas', 'success')
      }
    }

    const fReward = root.querySelector('#loy-form-reward')
    if (fReward) {
      fReward.onsubmit = async (e) => {
        e.preventDefault()
        await this.api('/admin/rewards', {
          method: 'POST',
          body: JSON.stringify({
            name: root.querySelector('#rw-name').value.trim(),
            pointsCost: Number(root.querySelector('#rw-cost').value),
            category: root.querySelector('#rw-cat').value.trim() || 'bebidas',
            imageEmoji: root.querySelector('#rw-emoji').value.trim() || '🍺',
            description: root.querySelector('#rw-desc').value.trim(),
            minTierOrder: Number(root.querySelector('#rw-tier').value || 0)
          })
        })
        this.app.mostrarToast('Recompensa agregada', 'success')
        await this.loadAdminData()
        this.renderAdminPage()
      }
    }

    root.querySelectorAll('[data-toggle-reward]').forEach((b) => {
      b.onclick = async () => {
        await this.api(`/admin/rewards/${b.dataset.toggleReward}`, {
          method: 'PUT',
          body: JSON.stringify({ active: b.dataset.active === '1' })
        })
        await this.loadAdminData()
        this.renderAdminPage()
      }
    })

    root.querySelectorAll('[data-edit-tier]').forEach((b) => {
      b.onclick = async () => {
        const tier = this.tiers.find((t) => String(t.id) === String(b.dataset.editTier))
        if (!tier) return
        const mult = await window.CustomPrompt.show(`Multiplicador para ${tier.name}:`, String(tier.points_multiplier))
        if (!mult) return
        await this.api(`/admin/tiers/${tier.id}`, {
          method: 'PUT',
          body: JSON.stringify({ pointsMultiplier: Number(mult) })
        })
        await this.loadAdminData()
        this.renderAdminPage()
      }
    })

    const btnMesaQr = root.querySelector('#loy-gen-mesa-qr')
    if (btnMesaQr) {
      btnMesaQr.onclick = () => {
        const mesaId = root.querySelector('#loy-qr-mesa-select').value
        this.openMesaQrModal(mesaId)
      }
    }

    const fCustomLink = root.querySelector('#loy-form-custom-link')
    if (fCustomLink) {
      fCustomLink.onsubmit = async (e) => {
        e.preventDefault()
        const res = await this.api('/pos/links/generate', {
          method: 'POST',
          body: JSON.stringify({
            label: root.querySelector('#cl-label').value.trim(),
            ttlHours: Number(root.querySelector('#cl-ttl').value || 168)
          })
        })
        root.querySelector('#loy-custom-link-out').innerHTML = `
          <div style="text-align:center">
            <div class="loy-qr-box">${res.qrSvg}</div>
            <div style="font-size:11px;word-break:break-all">${esc(res.url)}</div>
          </div>
        `
      }
    }

    const fQrCamp = root.querySelector('#loy-form-qr-camp')
    if (fQrCamp) {
      fQrCamp.onsubmit = async (e) => {
        e.preventDefault()
        await this.api('/admin/qr-campaigns', {
          method: 'POST',
          body: JSON.stringify({
            name: root.querySelector('#qc-name').value.trim(),
            bonusPoints: Number(root.querySelector('#qc-bonus').value || 0),
            expiresAt: root.querySelector('#qc-exp').value ? new Date(root.querySelector('#qc-exp').value).toISOString() : null,
            maxUses: root.querySelector('#qc-max').value ? Number(root.querySelector('#qc-max').value) : null
          })
        })
        this.app.mostrarToast('Campaña QR creada', 'success')
        await this.loadAdminData()
        this.renderAdminPage()
      }
    }

    const btnSearchCust = root.querySelector('#loy-cust-search-btn')
    if (btnSearchCust) {
      btnSearchCust.onclick = async () => {
        const q = root.querySelector('#loy-cust-search').value.trim()
        const res = await this.api(`/admin/customers?q=${encodeURIComponent(q)}`)
        this.customers = res.customers || []
        this.renderAdminPage()
      }
    }

    const btnOpenTerm = root.querySelector('#loy-open-term-btn')
    if (btnOpenTerm) btnOpenTerm.onclick = () => this.openCouponTerminalModal(null)

    root.querySelectorAll('[data-inspect-cust]').forEach((b) => {
      b.onclick = async () => {
        this.selectedCustomerDetail = await this.api(`/admin/customers/${b.dataset.inspectCust}/ledger`)
        this.renderAdminPage()
      }
    })

    const btnAdjPts = root.querySelector('#loy-adj-pts-btn')
    if (btnAdjPts && this.selectedCustomerDetail) {
      btnAdjPts.onclick = async () => {
        const pts = await window.CustomPrompt.show('Cantidad de puntos (+ o -):', '50')
        if (!pts) return
        const reason = (await window.CustomPrompt.show('Motivo del ajuste:', 'Ajuste manual admin')) || 'Ajuste manual'
        await this.api('/admin/points/adjust', {
          method: 'POST',
          body: JSON.stringify({ customerId: this.selectedCustomerDetail.customer.id, pointsDelta: Number(pts), reason })
        })
        this.selectedCustomerDetail = await this.api(`/admin/customers/${this.selectedCustomerDetail.customer.id}/ledger`)
        this.renderAdminPage()
      }
    }

    root.querySelectorAll('[data-rev-pts]').forEach((b) => {
      b.onclick = async () => {
        await this.api(`/admin/points/${b.dataset.revPts}/reverse`, {
          method: 'POST',
          body: JSON.stringify({ reason: 'Reversión desde Admin POS' })
        })
        this.selectedCustomerDetail = await this.api(`/admin/customers/${this.selectedCustomerDetail.customer.id}/ledger`)
        this.renderAdminPage()
      }
    })

    root.querySelectorAll('[data-rev-glass]').forEach((b) => {
      b.onclick = async () => {
        await this.api(`/admin/glass-ledger/${b.dataset.revGlass}/reverse`, {
          method: 'POST',
          body: JSON.stringify({ reason: 'Reversión desde Admin POS' })
        })
        this.selectedCustomerDetail = await this.api(`/admin/customers/${this.selectedCustomerDetail.customer.id}/ledger`)
        this.renderAdminPage()
      }
    })

    const btnRunJobs = root.querySelector('#loy-run-jobs-btn')
    if (btnRunJobs) {
      btnRunJobs.onclick = async () => {
        const res = await this.api('/admin/automations/run', { method: 'POST', body: '{}' })
        this.app.mostrarToast('Jobs ejecutados correctamente', 'success')
        console.log('Automatizaciones:', res.summary)
        await this.loadAdminData()
        this.renderAdminPage()
      }
    }

    const btnCreateJob = root.querySelector('#loy-create-job-btn')
    if (btnCreateJob) {
      btnCreateJob.onclick = async () => {
        this.openCreateJobModal()
      }
    }

    root.querySelectorAll('[data-toggle-job]').forEach((b) => {
      b.onclick = async () => {
        await this.api(`/admin/automations/${b.dataset.toggleJob}`, {
          method: 'PUT',
          body: JSON.stringify({ enabled: b.dataset.enabled === '1' })
        })
        await this.loadAdminData()
        this.renderAdminPage()
      }
    })

    root.querySelectorAll('[data-config-job]').forEach((b) => {
      b.onclick = async () => {
        const jobKey = b.dataset.configJob
        const job = (this.automations.jobs || []).find((j) => j.job_key === jobKey)
        const currentConfig = job ? JSON.parse(job.config_json || '{}') : {}
        this.openJobConfigModal(jobKey, currentConfig)
      }
    })

    const fOtp = root.querySelector('#loy-form-otp')
    if (fOtp) {
      fOtp.onsubmit = async (e) => {
        e.preventDefault()
        await this.api('/admin/otp-config', {
          method: 'PUT',
          body: JSON.stringify({
            provider: root.querySelector('#otp-prov').value,
            defaultCountry: root.querySelector('#otp-country').value.trim(),
            whatsappPhoneNumberId: root.querySelector('#otp-wa-id').value.trim(),
            whatsappToken: root.querySelector('#otp-wa-tok').value.trim(),
            twilioAccountSid: root.querySelector('#otp-tw-sid').value.trim(),
            twilioAuthToken: root.querySelector('#otp-tw-tok').value.trim(),
            twilioFrom: root.querySelector('#otp-tw-from').value.trim(),
            webhookUrl: root.querySelector('#otp-wh-url').value.trim()
          })
        })
        this.app.mostrarToast('Configuración OTP guardada', 'success')
      }
    }
  }
}
