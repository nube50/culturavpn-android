# 🤖 Agente Aislado — Migración de Fidelización jmbar → tenampa

> **Entorno:** GitHub Codespace aislado (sin conexión a producción)
> **Agente:** OpenCode (gratuito, modo autónomo)
> **Resultado:** Código migrado subido a GitHub, notificación por Telegram, apagado automático

---

## 1. OBJETIVO

Migrar la implementación de **fidelización (Club → Métricas & RFM)** del sistema **jmbar** (JM BOLIRANA MIX) al sistema **tenampa** (BOLIBAR EL TENAMPA / bar50), en un entorno **completamente aislado** sin afectar ninguna aplicación en producción.

El agente trabajará en un Codespace separado, leerá la implementación de referencia de jmbar, la adaptará a la estructura de tenampa, y subirá todo el resultado a GitHub. Al finalizar, notificará por Telegram y apagará el Codespace.

---

## 2. CONTEXTO TÉCNICO

### 2.1 Qué se implementó en jmbar (referencia)

La sección de fidelización de jmbar fue intervenida por Qwen Code (Mato) en 2026-12-18/19. Los componentes son:

| Componente | Archivo | Qué hace |
|------------|---------|----------|
| Frontend lealtad | `jmbar/frontend/src/loyaltyPos.js` | Lógica de fidelización: `apiWithRetry()`, `loadAdminData()`, `renderOverviewTab()`, debug logging, botón 🐛 Debug UI |
| PWA updates | `jmbar/frontend/src/pwa.js` | Detección de actualizaciones SW: `controllerchange`, `updatefound`, toast, auto-recarga 30s |
| Service Worker | `jmbar/public/sw.js` (v7) | NO cachea `index.html`, assets estáticos cache-first, `CACHE_NAME = 'jmbar-pwa-v7'` |
| Backend scheduler | `jmbar/backend/src/modules/automationService.js` | Scheduler 15-min, import `getDb`/`withTransaction`, fix `ReferenceError: getDb` |
| API loyalty | `jmbar/backend/src/routes/loyalty.js` (o similar) | Endpoint `GET /api/loyalty/admin/overview` → HTTP 200 con JSON (clientes, RFM, cohortes, pasivo, campañas) |

**Archivos de parche referencia (en local):** `/root/patch_final.py`, `/root/patch_loyalty.py`, `/root/patch2_loyalty.py`, `/root/patch3_loyalty.py`

**Memories relevantes:**
- `jmbar-fidelizacion-qwen-intervencion` — registro completo de la intervención
- `jmbar-estado-actual` — estado consolidado de jmbar

### 2.2 Estructura de tenampa (destino)

En el Codespace actual (`agy-cultura-replica`), tenampa está en:
- `/home/codespace/agy-cultura-replica/files/bar50/backend/src/app.js`
- `/home/codespace/agy-cultura-replica/files/bar50/frontend/src/app.js`
- `/home/codespace/agy-cultura-replica/files/bar50/frontend/pwa.js`
- `/home/codespace/agy-cultura-replica/files/bar50/frontend/sw.js`

(Nota: en el Codespace actual son placeholders. El agente deberá clonar el repositorio real de tenampa/bar50 desde GitHub o descargarlo del VPS cultura.)

**Ruta en VPS cultura (origen de producción, SOLO LECTURA):**
- `/root/jmbar/` — implementación actual de jmbar
- `/root/cultura-respaldo/apps/bar50/` — respaldo de tenampa/bar50

**Regla de aislamiento:** El agente NUNCA debe escribir en `/root/jmbar/` ni en `/root/cultura-respaldo/apps/bar50/` del VPS. Solo lectura para referencia. Todo el trabajo se hace en el Codespace.

---

## 3. TAREAS DEL AGENTE (en orden)

### Fase 1 — Obtener referencia de jmbar (solo lectura)
1. Conectar por SSH al VPS cultura (`ssh cultura`) y copiar los archivos de fidelización de jmbar a una carpeta de trabajo en el Codespace:
   - `jmbar/frontend/src/loyaltyPos.js`
   - `jmbar/frontend/src/pwa.js`
   - `jmbar/public/sw.js`
   - `jmbar/backend/src/modules/automationService.js`
   - `jmbar/backend/src/routes/loyalty.js` (o el archivo con rutas de loyalty)
   - `jmbar/backend/package.json` (para ver dependencias)
2. Alternativamente, descargar los parches desde `/root/patch_*.py` si están accesibles.

### Fase 2 — Clonar/preparar tenampa en el Codespace
3. Clonar el repositorio de tenampa/bar50 desde GitHub en una carpeta aislada del Codespace (ej. `/workspaces/tenampa-fidelizacion/`).
4. No modificar nada en producción. Todo en el Codespace.

### Fase 3 — Migrar componentes de fidelización
5. **Frontend `loyaltyPos.js`:** Adaptar la implementación de jmbar a tenampa:
   - `apiWithRetry()` con 3 reintentos y backoff exponencial
   - `loadAdminData()` para `/api/loyalty/admin/overview`
   - `renderOverviewTab()` con botón "Reintentar" visible
   - Debug logging: `debugLog("api_call", ...)`, `debugLog("api_response", ...)`, `debugLog("loadAdminData_error", ...)`
   - Botón 🐛 Debug en el header de Fidelización + `showDebugModal()` (modal con logs de localStorage)
   - `localStorage` key para debug logs (ajustar nombre a `tenampa_loyalty_debug`)

6. **Frontend `pwa.js`:** Adaptar detección de actualizaciones SW:
   - Listener `controllerchange` → auto-recarga
   - Listener `updatefound` → toast "🔄 Nueva versión disponible [Recargar]"
   - Auto-recarga a los 30s si el usuario no hace click

7. **Service Worker `sw.js`:** Adaptar SW v7 para tenampa:
   - NO cachear `index.html` en navigate requests (fetch fresco, fallback a caché si falla red)
   - Assets estáticos (JS, CSS, imágenes): cache-first
   - `CACHE_NAME = 'tenampa-pwa-v1'` (o similar)

8. **Backend `automationService.js`:** Adaptar scheduler:
   - Import `getDb` y `withTransaction` de `../db/database`
   - Ciclo 15-min limpio
   - Corregir `ReferenceError: getDb is not defined` si aplica

9. **Backend rutas loyalty:** Crear/adaptar endpoint `GET /api/loyalty/admin/overview` que retorne HTTP 200 con JSON válido.

### Fase 4 — Verificación (en el Codespace, aislado)
10. Verificar que todos los archivos estén en su lugar y tengan sintaxis correcta (node -c, python3 -m py_compile si aplica).
11. Verificar que el código haga referencia a `tenampa` y no a `jmbar` (salvo comentarios de referencia).
12. No ejecutar en producción. Solo validación estática en el Codespace.

### Fase 5 — Subir a GitHub
13. Crear una rama en el repositorio de tenampa/bar50 (ej. `feature/fidelizacion-migrada-desde-jmbar`).
14. Commit y push de todos los cambios.
15. No hacer merge a main sin revisión humana.

### Fase 6 — Notificar por Telegram y apagarse
16. Enviar mensaje a Telegram (usando `tg send` o el bot `@culturavpnbkbot`) con:
    - Resumen de lo migrado
    - URL de la rama/PR en GitHub
    - Estado: ÉXITO / FALLO
    - Próximos pasos recomendados
17. Apagar el Codespace: `gh codespace stop <nombre>` o `gh codespace delete <nombre>`.

---

## 4. CREDENCIALES Y ACCESOS

| Recurso | Ubicación | Uso |
|---------|-----------|-----|
| VPS cultura (SSH) | `ssh cultura` (alias) | Lectura SOLO de referencia jmbar |
| GitHub token | `/root/.agy-secrets/github.env` | Push a GitHub |
| Telegram token | `/root/.agy-secrets/telegram.env` | Notificaciones via `tg send` |
| Cloudflare token | `/root/.agy-secrets/cloudflare.env` | No necesario para esta tarea |

**Regla de seguridad:** NUNCA commitear tokens, claves, `.env`, ni secretos a GitHub. Usar variables de entorno o archivos fuera del repo.

---

## 5. NOTIFICACIÓN TELEGRAM

Al finalizar, el agente debe enviar un mensaje a Telegram con este formato:

```
🤖 Migración fidelización jmbar → tenampa completada

✅ Componentes migrados:
  - loyaltyPos.js (apiWithRetry, debug logging, botón Debug)
  - pwa.js (detección actualizaciones SW)
  - sw.js (Service Worker sin cache index.html)
  - automationService.js (scheduler 15-min, getDb fix)
  - Rutas API loyalty (GET /api/loyalty/admin/overview)

📁 Rama GitHub: feature/fidelizacion-migrada-desde-jmbar
🔗 PR: <url-del-pr>

⚠️ Entorno aislado: producción NO afectada
🔴 Apagando Codespace...
```

Usar: `tg send "<mensaje>"` o `curl` al bot `@culturavpnbkbot`.

---

## 6. APAGADO DEL CODESPACE

Al finalizar todo (incluso si falla), el agente debe ejecutar:

```bash
gh codespace stop <nombre-del-codespace>
# o
gh codespace delete <nombre-del-codespace>
```

Esto asegura que no queden recursos corriendo innecesariamente.

---

## 7. CRITERIOS DE ÉXITO

- [ ] Todos los 5 componentes de fidelización migrados y adaptados a tenampa
- [ ] Código en rama de GitHub (no en main)
- [ ] Notificación de Telegram enviada
- [ ] Codespace apagado/eliminado
- [ ] Producción de jmbar y tenampa NO modificada

---

## 8. ARCHIVOS DE REFERENCIA (para el agente)

- `/root/patch_final.py` — parche definitivo de loyaltyPos.js
- `/root/patch_loyalty.py` — parche inicial de fidelización
- `/root/patch2_loyalty.py` — parche intermedio
- `/root/patch3_loyalty.py` — parche de debug logging
- `jmbar-fidelizacion-qwen-intervencion.md` — memory con contexto completo
- `jmbar-estado-actual.md` — memory con estado actual de jmbar

---

**Fin del plan.** El agente debe leer este documento completo antes de ejecutar cualquier cambio.