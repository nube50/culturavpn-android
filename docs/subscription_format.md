# Yggdrasil Subscription Format

SimbaBox поддерживает автоматическое обновление конфигурации Yggdrasil и глобальных настроек приложения через JSON-подписку по overlay-сети.

## URL подписки

Указывается в настройках Yggdrasil профиля → "Подписка" → "URL подписки".

Примеры:
- `http://[201:aaaa::1]:8080/config.json`
- `http://[200:aaaa::1234]:8080/user42.json`

## Расписание обновлений

- При запуске VPN (через 30 секунд после подключения пиров)
- Каждые 3 часа при работающем VPN

## Формат ответа

HTTP GET, ответ — JSON. Все поля опциональные. Обновляются только присутствующие поля. `privateKey` никогда не перезаписывается.

---

## Мета-поля

| Поле | Тип | Описание |
|---|---|---|
| `version` | int | Версия конфигурации. Обновление применяется только если больше сохранённой на устройстве. |
| `minAppVersion` | string | Минимальная версия приложения. Если текущая ниже — сигнализирует о необходимости обновления. |

## Поля профиля (Yggdrasil)

| Поле | Тип | Описание |
|---|---|---|
| `name` | string | Имя профиля |
| `peers` | string[] | Список пиров (URI). Строки с `#` — комментарии. |
| `dns` | string[] | DNS серверы Yggdrasil (IPv6) |
| `serverAddress` | string | Адрес Global SOCKS5 прокси |
| `serverPort` | int | Порт Global прокси |
| `serverAddress2` | string | Адрес RU SOCKS5 прокси |
| `serverPort2` | int | Порт RU прокси |
| `runetRules` | string[] | Правила маршрутизации RU трафика (принимает и строку с запятыми) |
| `enableMulticast` | bool | Включить Yggdrasil multicast |
| `subscriptionUrl` | string | URL подписки (для экспорта/переноса) |

## Глобальные настройки (секция `global`)

Секция `global` — опциональная. Позволяет управлять настройками приложения.

### Режим прокси

| Поле | Тип | Описание |
|---|---|---|
| `proxyMode` | string | `"all"` — весь трафик через VPN, `"on"` — whitelist (только выбранные), `"bypass"` — blacklist (все кроме выбранных), `"off"` — отключить per-app |

### Списки приложений

Для каждого списка есть три операции: **set** (заменить), **add** (дополнить), **remove** (убрать).

> **Внимание:** `proxyApps` и `bypassApps` **полностью заменяют** существующий список пользователя. Для сохранения пользовательских настроек используйте `addProxyApps`/`removeProxyApps` и `addBypassApps`/`removeBypassApps`.

| Поле | Тип | Описание |
|---|---|---|
| `proxyApps` | string[] | Заменить список per-app proxy приложений |
| `addProxyApps` | string[] | Добавить приложения в per-app proxy |
| `removeProxyApps` | string[] | Убрать приложения из per-app proxy |
| `bypassApps` | string[] | Заменить чёрный список (always direct) |
| `addBypassApps` | string[] | Добавить в чёрный список |
| `removeBypassApps` | string[] | Убрать из чёрного списка |

### DNS

| Поле | Тип | Описание |
|---|---|---|
| `remoteDns` | string[] | Remote DNS серверы |
| `directDns` | string[] | Direct DNS серверы |
| `enableFakeDns` | bool | Включить FakeDNS |
| `enableDnsRouting` | bool | Включить DNS routing |
| `enableDnsCache` | bool | Включить DNS кэш |

### Сеть

| Поле | Тип | Описание |
|---|---|---|
| `trafficSniffing` | int | Sniffing: 0=off, 1=on |
| `ipv6Mode` | int | IPv6: 0=disable, 1=enable, 2=prefer, 3=only |
| `bypassLan` | bool | Обходить LAN |

---

## Пример полной подписки

```json
{
  "version": 2,
  "minAppVersion": "1.6.4",

  "name": "Yggdrasil 06",
  "peers": [
    "tls://192.0.2.1:49450?priority=20",
    "tls://203.0.113.1:2087?sni=example.com&priority=10"
  ],
  "dns": ["201:aaaa::53", "201:bbbb::53"],
  "serverAddress": "201:aaaa::1",
  "serverPort": 40000,

  "global": {
    "proxyMode": "all",
    "bypassApps": ["com.bank.app"],
    "remoteDns": ["1.1.1.1", "8.8.8.8"],
    "directDns": ["77.88.8.88"],
    "enableFakeDns": false,
    "enableDnsRouting": true,
    "enableDnsCache": true,
    "trafficSniffing": 1,
    "ipv6Mode": 1,
    "bypassLan": true
  }
}
```

## Пример минимальной подписки (только пиры)

```json
{
  "version": 3,
  "peers": [
    "tls://1.2.3.4:5678?priority=10",
    "tls://5.6.7.8:1234?priority=20"
  ]
}
```

## Персонализация

Сервер может отдавать разные конфигурации по URL:
- `http://[300:...]:8080/free.json` — базовый набор
- `http://[300:...]:8080/premium.json` — расширенный
- `http://[300:...]:8080/user42.json` — персональный

## Добавление профилей других протоколов

Секция `addProfiles` позволяет добавлять профили любых поддерживаемых протоколов через URI.

```json
{
  "addProfiles": [
    "vless://uuid@server:443?security=reality&sni=example.com#my-vless",
    "ss://method:password@server:8388#my-ss",
    "trojan://password@server:443#my-trojan",
    "hysteria2://password@server:443#my-hysteria",
    "tuic://uuid:password@server:443#my-tuic"
  ]
}
```

| Поле | Тип | Описание |
|---|---|---|
| `addProfiles` | string[] | Массив URI профилей. Поддерживает vless://, ss://, trojan://, hysteria2://, tuic://, wg:// и др. |

- Дубликаты пропускаются (проверка по `serverAddress:serverPort`)
- Профили добавляются в ту же группу, что и Yggdrasil-профиль подписки
- Существующие профили не удаляются и не изменяются

## Неизвестные поля

Неизвестные поля в JSON игнорируются. Это позволяет добавлять новые поля на сервере без обновления клиента. Поле `minAppVersion` подскажет когда пора обновиться.

## Безопасность

- `privateKey` никогда не перезаписывается подпиской
- Пользователь сам указывает URL подписки и доверяет серверу
- Все изменения применяются без подтверждения
