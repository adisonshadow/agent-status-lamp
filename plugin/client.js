/**
 * VibeLight lamp — browser half.
 *
 * Registers one page into the Settings surface (`settings.section`) showing the
 * phone connection, the pairing QR code, and the LAN address. Live facts come
 * from the loopback panel feed that the Host half serves on 127.0.0.1:8792.
 */

window.__ModuleLoader__.load({
  id: '@local/vibelight-lamp',
  factory(require) {
    const React = require('react')
    const h = React.createElement

    /** Locale namespace owned by this plugin. */
    const NS = 'vibelight-lamp'

    /** Loopback HTTP port of the Host half's panel feed. */
    const PANEL_PORT = 8792

    /** Refresh period of the live panel data. */
    const REFRESH_MS = 6000

    const zh = {
      title: '三色流光灯',
      intro: '把手机屏幕当作 Harness 的状态灯。手机 App 与本插件用 USB 或同一局域网连接。',
      statusLabel: '连接状态',
      statusOffline: '未连接',
      statusUsb: 'USB 已连接',
      statusLan: '局域网已连接',
      deviceLabel: '手机',
      deviceUnknown: '未知设备',
      lightLabel: '灯效',
      lightIdle: '空闲（绿色）',
      lightWorking: '工作（蓝色）',
      lightAttention: '等待确认（红色）',
      qrLabel: '配对二维码',
      qrHint: '用手机 App 的 设置 → 添加 PC → 扫码 扫描此二维码',
      urlLabel: '局域网地址',
      urlHelp: '手机与电脑需在同一局域网；也可以插上 USB 数据线，由插件自动执行 adb reverse。',
      offlineHint: '未读取到插件状态：请确认 DSH 正在运行，且 127.0.0.1:8792 未被防火墙拦截。',
      tokenLabel: '配对令牌',
      autoLabel: '随 Agent 状态自动变色',
      on: '开',
      off: '关',
      retry: '立即刷新',
    }

    const en = {
      title: 'Tri-color flowing lamp',
      intro: 'The phone screen becomes the status light for Harness. Pair it over USB or the same LAN.',
      statusLabel: 'Connection',
      statusOffline: 'Not connected',
      statusUsb: 'Connected over USB',
      statusLan: 'Connected over LAN',
      deviceLabel: 'Phone',
      deviceUnknown: 'Unknown device',
      lightLabel: 'Light',
      lightIdle: 'Idle (green)',
      lightWorking: 'Working (blue)',
      lightAttention: 'Needs confirmation (red)',
      qrLabel: 'Pairing QR code',
      qrHint: 'In the phone app, open 设置 → 添加 PC → 扫码 and scan this QR code',
      urlLabel: 'LAN address',
      urlHelp: 'Phone and PC must share one LAN, or connect the USB cable so the plugin can run adb reverse.',
      offlineHint: 'No plugin state: make sure DSH is running and 127.0.0.1:8792 is not blocked by a firewall.',
      tokenLabel: 'Pairing token',
      autoLabel: 'Follow agent activity',
      on: 'On',
      off: 'Off',
      retry: 'Refresh',
    }

    const styles = {
      card: {
        display: 'flex',
        flexDirection: 'column',
        gap: '12px',
        padding: '16px',
        borderRadius: '12px',
        background: 'var(--dsw-alias-settings-card-fill)',
        border: '1px solid var(--dsw-alias-settings-card-stroke)',
        color: 'var(--dsw-alias-label-primary)',
      },
      heading: { margin: 0, fontSize: '15px', fontWeight: 600 },
      intro: { margin: 0, fontSize: '13px', lineHeight: '20px', color: 'var(--dsw-alias-label-secondary)' },
      row: { display: 'flex', alignItems: 'center', gap: '8px', fontSize: '13px' },
      label: { color: 'var(--dsw-alias-label-tertiary)', minWidth: '64px' },
      dot: { width: '8px', height: '8px', borderRadius: '50%', flex: '0 0 auto' },
      qrFrame: {
        alignSelf: 'flex-start',
        padding: '8px',
        borderRadius: '10px',
        background: '#ffffff',
        border: '1px solid var(--dsw-alias-border-l1)',
      },
      url: {
        fontFamily: 'ui-monospace, SFMono-Regular, Menlo, Consolas, monospace',
        fontSize: '12px',
        userSelect: 'all',
        wordBreak: 'break-all',
        color: 'var(--dsw-alias-label-primary)',
      },
      hint: { margin: 0, fontSize: '12px', lineHeight: '18px', color: 'var(--dsw-alias-label-secondary)' },
      error: { margin: 0, fontSize: '12px', lineHeight: '18px', color: 'var(--dsw-alias-state-error-primary)' },
      button: {
        alignSelf: 'flex-start',
        padding: '4px 12px',
        borderRadius: '8px',
        border: '1px solid var(--dsw-alias-border-l2)',
        background: 'var(--dsw-alias-button-tool-bar-fill)',
        color: 'var(--dsw-alias-label-primary)',
        fontSize: '12px',
        cursor: 'pointer',
      },
    }

    /**
     * Read the Host half's panel feed on an interval.
     * @returns {{ snapshot: any, error: string }} latest data and read error.
     */
    function usePanel() {
      const [view, setView] = React.useState({ snapshot: null, error: '' })
      const [nonce, setNonce] = React.useState(0)
      React.useEffect(() => {
        let alive = true
        // The feed is loopback-only. Browsers resolve "localhost" to ::1 first, while a
        // 127.0.0.1-only listener refuses that, so try the IPv4 literal first and then
        // the alternatives.
        const pageHost = (window.location && window.location.hostname) || '127.0.0.1'
        const bases = []
        for (const host of ['127.0.0.1', pageHost, '[::1]']) {
          if (!host) continue
          const base = 'http://' + host + ':' + PANEL_PORT
          if (!bases.includes(base)) bases.push(base)
        }
        let current = 0
        const tick = async () => {
          try {
            const response = await fetch(bases[current] + '/v1/panel', { cache: 'no-store' })
            if (!response.ok) throw new Error('HTTP ' + response.status)
            const snapshot = await response.json()
            if (alive) setView({ snapshot, error: '' })
          } catch (error) {
            if (!alive) return
            // move on to the next candidate address for the following attempt
            current = (current + 1) % bases.length
            setView((previous) => ({
              snapshot: previous.snapshot,
              error: String((error && error.message) || error),
            }))
          }
        }
        void tick()
        const timer = window.setInterval(() => { void tick() }, REFRESH_MS)
        return () => {
          alive = false
          window.clearInterval(timer)
        }
      }, [nonce])
      return {
        snapshot: view.snapshot,
        error: view.error,
        refresh: () => { setNonce((value) => value + 1) },
      }
    }

    /**
     * Render the matrix as dark modules on a light card.
     * @param {{ size: number, rows: string[] }} matrix - QR matrix.
     * @returns {any} SVG element.
     */
    function renderQr(matrix) {
      const quiet = 4
      const extent = matrix.size + quiet * 2
      const cells = []
      for (let row = 0; row < matrix.size; row += 1) {
        const line = matrix.rows[row] || ''
        for (let col = 0; col < matrix.size; col += 1) {
          if (line.charAt(col) !== '1') continue
          cells.push(h('rect', {
            key: row + ':' + col,
            x: col + quiet,
            y: row + quiet,
            width: 1,
            height: 1,
            fill: '#111827',
          }))
        }
      }
      return h('svg', {
        viewBox: '0 0 ' + extent + ' ' + extent,
        width: 264,
        height: 264,
        role: 'img',
        shapeRendering: 'crispEdges',
        style: { display: 'block', width: '264px', height: '264px', minWidth: '200px' },
      }, cells)
    }

    /**
     * One settings page: connection, QR pairing, LAN address.
     * @param {{ t: (key: string) => string }} props - locale translator bound by the slot.
     * @returns {any} the panel.
     */
    function VibeLightPanel(props) {
      const t = (key) => {
        try {
          const value = props.t(key)
          return typeof value === 'string' && value ? value : key
        } catch {
          return key
        }
      }
      const { snapshot, error, refresh } = usePanel()
      const connected = snapshot ? snapshot.connected === true : false
      const transport = connected ? snapshot.transport : null
      const statusText = connected
        ? (transport === 'usb' ? t('statusUsb') : t('statusLan'))
        : t('statusOffline')
      const phone = snapshot && snapshot.phone ? snapshot.phone : null
      const deviceText = phone && phone.name ? phone.name : (phone && phone.model ? phone.model : t('deviceUnknown'))
      const lightState = snapshot ? snapshot.state : 'idle'
      const lightText = lightState === 'working'
        ? t('lightWorking')
        : (lightState === 'attention' ? t('lightAttention') : t('lightIdle'))
      const pairing = snapshot && snapshot.pairing ? snapshot.pairing : null
      const qr = pairing && pairing.qr && Array.isArray(pairing.qr.rows) ? pairing.qr : null

      return h('div', { style: styles.card },
        h('h3', { style: styles.heading }, t('title')),
        h('p', { style: styles.intro }, t('intro')),

        h('div', { style: styles.row },
          h('span', { style: styles.label }, t('statusLabel')),
          h('span', {
            style: {
              ...styles.dot,
              background: connected
                ? 'var(--dsw-alias-state-success-primary)'
                : 'var(--dsw-alias-label-tertiary)',
            },
          }),
          h('span', null, statusText),
          connected ? h('span', { style: { color: 'var(--dsw-alias-label-tertiary)' } }, '· ' + deviceText) : null,
        ),

        h('div', { style: styles.row },
          h('span', { style: styles.label }, t('lightLabel')),
          h('span', null, lightText),
        ),

        h('div', { style: styles.row },
          h('span', { style: styles.label }, t('autoLabel')),
          h('span', null, snapshot && snapshot.auto ? t('on') : t('off')),
        ),

        qr
          ? h('div', null,
            h('div', { style: styles.qrFrame }, renderQr(qr)),
            h('p', { style: styles.hint }, t('qrHint')),
          )
          : null,

        pairing
          ? h('div', null,
            h('div', { style: styles.row },
              h('span', { style: styles.label }, t('urlLabel')),
              h('code', { style: styles.url }, String(pairing.lanHost) + ':' + String(pairing.port)),
            ),
            h('p', { style: styles.hint }, t('urlHelp')),
          )
          : null,

        error ? h('p', { style: styles.error }, t('offlineHint') + ' (' + error + ')') : null,
        error ? h('button', { type: 'button', style: styles.button, onClick: refresh }, t('retry')) : null,
      )
    }

    return {
      inject: ['slots', 'locale'],
      apply(ctx) {
        const t = ctx.locale.bind(NS)
        ctx.effect(() => ctx.locale.register(NS, { zh, en }), 'vibelight-lamp: dictionaries')
        ctx.effect(() => ctx.slots.inject('settings.section', () => ctx.slots.register({
          name: 'settings.section',
          id: 'vibelight-lamp',
          order: 80,
          label: () => t('title'),
          locale: NS,
        }, VibeLightPanel)), 'vibelight-lamp: settings page')
      },
    }
  },
})
