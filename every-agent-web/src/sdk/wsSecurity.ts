/**
 * 浏览器混合内容限制(HTTPS 页面禁止发起 ws:// 连接)的统一判定与可行动文案。
 *
 * 现象:HTTPS 页面构造 `new WebSocket('ws://…')` 会在构造期同步抛
 * 「Failed to construct 'WebSocket': An insecure WebSocket connection may not be
 *   initiated from a page loaded over HTTPS.」
 * 这是浏览器安全策略,代码层无法绕过——唯一出路是给 hub 套 TLS(wss://;标准部署为
 * nginx 同源反代 /hub/ → hub :6101,地址填 wss://<域名>/hub/ws)或让页面走 http://。
 * 在构造 WebSocket 前先行拦截,替代浏览器抛出的原始英文异常(后者在设置页只显示为
 * 一条与解决方向无关的报错)。
 */

/** 浏览器把 loopback 视为潜在可信来源:HTTPS 页面允许连 ws://localhost / 127.0.0.1(豁免)。 */
const LOOPBACK_HOSTS = new Set(['localhost', '127.0.0.1', '[::1]'])

/** 页面上下文(集中读取真实 location,测试可注入等价结构,不依赖 jsdom 可写 location)。 */
export interface PageContext {
  protocol: string
  host: string
}

function realPageContext(): PageContext {
  if (typeof location === 'undefined') return { protocol: '', host: '' }
  return { protocol: location.protocol, host: location.host }
}

/**
 * 拦截判定的纯函数核心:页面为 https 且地址为 ws:// 非 loopback 主机 → 返回可行动文案;
 * 其余(页面非 https、地址非 ws://、loopback 豁免、URL 解析失败)→ null,放行建连。
 * URL 解析失败不在此拦截:让既有建连流程按网络错误正常报错,避免误伤。
 */
export function mixedContentBlockReasonForContext(
  hubUrl: string,
  page: PageContext,
): string | null {
  if (page.protocol !== 'https:') return null
  let url: URL
  try {
    url = new URL(hubUrl)
  } catch {
    return null
  }
  if (url.protocol !== 'ws:') return null
  if (LOOPBACK_HOSTS.has(url.hostname.toLowerCase())) return null
  const sameOrigin = page.host ? `wss://${page.host}/hub/ws` : 'wss://<当前域名>/hub/ws'
  return (
    '当前页面通过 HTTPS 加载,浏览器禁止向不加密的 ws:// 地址发起 WebSocket 连接(混合内容限制)。' +
    `请在 hub 前配置 TLS 并把 Hub 地址改为 wss://(标准部署:nginx 同源反代,填 ${sameOrigin}),` +
    '或改用 http:// 访问本页面。'
  )
}

/** 按真实页面上下文判定:返回拦截文案(可直接作为建连错误抛出),null = 放行。 */
export function mixedContentBlockReason(hubUrl: string): string | null {
  return mixedContentBlockReasonForContext(hubUrl, realPageContext())
}

/** 布尔便捷封装(设置页做输入框下方预警用)。 */
export function isWsBlockedByMixedContent(hubUrl: string): boolean {
  return mixedContentBlockReason(hubUrl) !== null
}

/** location.host → hostname(剥端口;IPv6 保留方括号,小写)。 */
function hostnameOf(host: string): string {
  try {
    return new URL('http://' + host).hostname.toLowerCase()
  } catch {
    return host.toLowerCase()
  }
}

/**
 * 设置页 Hub 地址默认值(仅未配置时作为占位,不覆盖已保存配置):
 * 标准部署里 nginx 与页面同源,并已配好 /hub/ws → hub 的 WebSocket 反反代——
 * 所以「页面主机」几乎总是「hub 主机」:https 页面默认 wss://<页面host>/hub/ws,
 * 远程 http 页面默认 ws://<页面host>/hub/ws;本机开发(localhost/127.0.0.1/[::1])
 * 保持旧默认 ws://localhost:6101/ws(直连本机 hub,不经 nginx)。
 * 避免 https 部署下占位值(ws://localhost:… 或 ws://裸IP:…)一保存就被混合内容拦死。
 */
export function suggestDefaultHubUrlForContext(page: PageContext): string {
  if (!page.host) return 'ws://localhost:6101/ws'
  if (page.protocol === 'https:') return `wss://${page.host}/hub/ws`
  if (page.protocol === 'http:' && !LOOPBACK_HOSTS.has(hostnameOf(page.host))) {
    return `ws://${page.host}/hub/ws`
  }
  return 'ws://localhost:6101/ws'
}

/** 按真实页面上下文取默认 Hub 地址。 */
export function suggestDefaultHubUrl(): string {
  return suggestDefaultHubUrlForContext(realPageContext())
}

