// Módulo PWA: registro de Service Worker e instalación multi-dispositivo
const APP_NAME = 'JM BOLIRANA MIX'

let deferredPrompt = null
const installButtons = []

function isStandalone() {
  return (
    window.matchMedia('(display-mode: standalone)').matches ||
    window.navigator.standalone === true ||
    document.referrer.startsWith('android-app://')
  )
}

function isIOS() {
  const ua = window.navigator.userAgent || ''
  return (
    /iPad|iPhone|iPod/.test(ua) ||
    (navigator.platform === 'MacIntel' && navigator.maxTouchPoints > 1)
  )
}

function isSafariIOS() {
  const ua = window.navigator.userAgent || ''
  return isIOS() && /Safari/i.test(ua) && !/CriOS|FxiOS|EdgiOS|OPiOS/i.test(ua)
}

function setInstallButtonsVisible(visible) {
  installButtons.forEach((btn) => {
    btn.hidden = !visible
    btn.style.display = visible ? '' : 'none'
  })
}

function showPwaToast(message) {
  if (window.app && typeof window.app.mostrarNotificacion === 'function') {
    window.app.mostrarNotificacion(message, 'success')
    return
  }
  const toast = document.createElement('div')
  toast.className = 'pwa-toast'
  toast.textContent = message
  document.body.appendChild(toast)
  setTimeout(() => toast.remove(), 3500)
}

function showUpdateAvailableToast() {
  const toast = document.createElement('div')
  toast.className = 'pwa-toast pwa-update-toast'
  toast.innerHTML = '🔄 Nueva versión disponible. <button type="button" class="pwa-update-btn" style="margin-left:8px;background:#fff;color:#0b1020;border:none;padding:4px 10px;border-radius:4px;font-weight:bold;cursor:pointer">Recargar</button>'
  document.body.appendChild(toast)
  toast.querySelector('.pwa-update-btn').addEventListener('click', () => {
    window.location.reload()
  })
  setTimeout(() => {
    if (document.body.contains(toast)) {
      window.location.reload()
    }
  }, 30000)
}

function openIOSInstallModal() {
  const existing = document.getElementById('pwa-ios-modal')
  if (existing) {
    existing.classList.add('show')
    return
  }

  const overlay = document.createElement('div')
  overlay.id = 'pwa-ios-modal'
  overlay.className = 'pwa-modal-overlay show'
  overlay.innerHTML = `
    <div class="pwa-modal-card" role="dialog" aria-modal="true" aria-labelledby="pwa-ios-title">
      <div class="pwa-modal-header">
        <div class="pwa-modal-brand">
          <img src="/icons/icon-192x192.png" alt="${APP_NAME}" class="pwa-modal-icon">
          <div>
            <h3 id="pwa-ios-title">Instalar ${APP_NAME}</h3>
            <p class="pwa-modal-sub">Acceso rápido en tu iPhone o iPad</p>
          </div>
        </div>
        <button type="button" class="pwa-modal-close" aria-label="Cerrar">&times;</button>
      </div>
      <div class="pwa-modal-body">
        ${isSafariIOS() ? '' : '<p class="pwa-ios-note">⚠️ En iPhone/iPad debes abrir esta página en <strong>Safari</strong> para instalarla como app.</p>'}
        <ol class="pwa-ios-steps">
          <li>
            <span class="pwa-step-num">1</span>
            <span>Toca el botón <strong>Compartir</strong> <span class="pwa-share-badge" aria-hidden="true">⬆️</span> en la barra de Safari.</span>
          </li>
          <li>
            <span class="pwa-step-num">2</span>
            <span>Desliza y selecciona <strong>"Agregar a pantalla de inicio"</strong> (o <em>"Añadir a pantalla de inicio"</em>).</span>
          </li>
          <li>
            <span class="pwa-step-num">3</span>
            <span>Toca <strong>"Agregar"</strong> arriba a la derecha. ¡Listo!</span>
          </li>
        </ol>
      </div>
      <div class="pwa-modal-footer">
        <button type="button" class="pwa-modal-ok">Entendido</button>
      </div>
    </div>
  `

  const close = () => overlay.classList.remove('show')
  overlay.querySelector('.pwa-modal-close').addEventListener('click', close)
  overlay.querySelector('.pwa-modal-ok').addEventListener('click', close)
  overlay.addEventListener('click', (e) => {
    if (e.target === overlay) close()
  })

  document.body.appendChild(overlay)
}

async function handleInstallClick() {
  if (deferredPrompt) {
    try {
      deferredPrompt.prompt()
      const choice = await deferredPrompt.userChoice
      if (choice && choice.outcome === 'accepted') {
        setInstallButtonsVisible(false)
      }
    } catch (err) {
      console.warn('[PWA] Error al lanzar prompt de instalación:', err)
    } finally {
      deferredPrompt = null
    }
    return
  }

  if (isIOS()) {
    openIOSInstallModal()
  }
}

function mountInstallButtons() {
  if (isStandalone()) return

  const nav = document.getElementById('main-nav')
  if (nav && !document.getElementById('pwa-install-nav-btn')) {
    const navBtn = document.createElement('button')
    navBtn.type = 'button'
    navBtn.id = 'pwa-install-nav-btn'
    navBtn.className = 'nav-btn pwa-install-nav-btn'
    navBtn.hidden = true
    navBtn.style.display = 'none'
    navBtn.title = `Instalar ${APP_NAME} como aplicación`
    navBtn.innerHTML = '<span class="nav-icon">📲</span><span class="nav-label">Instalar App</span>'
    navBtn.addEventListener('click', handleInstallClick)
    nav.appendChild(navBtn)
    installButtons.push(navBtn)
  }

  const loginContainer = document.querySelector('.login-container')
  if (loginContainer && !document.getElementById('pwa-install-login-btn')) {
    const loginBtn = document.createElement('button')
    loginBtn.type = 'button'
    loginBtn.id = 'pwa-install-login-btn'
    loginBtn.className = 'pwa-install-login-btn'
    loginBtn.hidden = true
    loginBtn.style.display = 'none'
    loginBtn.innerHTML = '<span>📲</span><span>Instalar App en este dispositivo</span>'
    loginBtn.addEventListener('click', handleInstallClick)
    loginContainer.appendChild(loginBtn)
    installButtons.push(loginBtn)
  }

  if (isIOS()) {
    setInstallButtonsVisible(true)
  }
}

function registerServiceWorker() {
  if (!('serviceWorker' in navigator)) return
  if (!window.isSecureContext && location.hostname !== 'localhost') return

  window.addEventListener('load', async () => {
    try {
      const registration = await navigator.serviceWorker.register('/sw.js', { scope: '/' })
      console.log('[PWA] Service Worker registrado:', registration.scope)

      let refreshing = false
      navigator.serviceWorker.addEventListener('controllerchange', () => {
        if (refreshing) return
        refreshing = true
        console.log('[PWA] Nuevo SW activado, recargando...')
        window.location.reload()
      })

      registration.addEventListener('updatefound', () => {
        const newWorker = registration.installing
        if (!newWorker) return
        newWorker.addEventListener('statechange', () => {
          if (newWorker.state === 'installed' && navigator.serviceWorker.controller) {
            console.log('[PWA] Nueva versión del SW instalada, notificando...')
            showUpdateAvailableToast()
          }
        })
      })

      setInterval(() => {
        registration.update().catch(() => {})
      }, 60 * 60 * 1000)

      document.addEventListener('visibilitychange', () => {
        if (document.visibilityState === 'visible') {
          registration.update().catch(() => {})
        }
      })
    } catch (error) {
      console.warn('[PWA] No se pudo registrar el Service Worker:', error)
    }
  })
}

export function initPWA() {
  registerServiceWorker()

  if (document.readyState === 'loading') {
    document.addEventListener('DOMContentLoaded', mountInstallButtons)
  } else {
    mountInstallButtons()
  }

  window.addEventListener('beforeinstallprompt', (event) => {
    event.preventDefault()
    deferredPrompt = event
    if (!isStandalone()) {
      setInstallButtonsVisible(true)
    }
  })

  window.addEventListener('appinstalled', () => {
    deferredPrompt = null
    setInstallButtonsVisible(false)
    const modal = document.getElementById('pwa-ios-modal')
    if (modal) modal.classList.remove('show')
    showPwaToast(`✅ ${APP_NAME} instalada correctamente`)
  })
}

initPWA()