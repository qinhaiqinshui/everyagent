/**
 * 混合内容限制判定测试(wsSecurity):
 *
 * - HTTPS 页面 + ws:// 非 loopback 地址 → 拦截,文案含修正方向(wss:// 同源反代 / http 访问);
 * - loopback 豁免:ws://localhost / 127.0.0.1 / [::1] 不拦(浏览器视为潜在可信来源);
 * - 放行:页面非 https、地址为 wss://、URL 解析失败(交给既有建连流程按网络错误报);
 * - 布尔便捷封装与文案判定一致。
 */
import { describe, expect, it } from 'vitest'
import {
  isWsBlockedByMixedContent,
  mixedContentBlockReasonForContext,
  suggestDefaultHubUrlForContext,
  type PageContext,
} from './wsSecurity'

const HTTPS_PAGE: PageContext = { protocol: 'https:', host: 'app.example.com' }
const HTTP_PAGE: PageContext = { protocol: 'http:', host: 'app.example.com' }

describe('mixedContentBlockReasonForContext', () => {
  it('HTTPS 页面 + ws:// 公网地址 → 拦截,文案给出 wss:// 修正方向', () => {
    const reason = mixedContentBlockReasonForContext('ws://120.25.206.241:6101/ws', HTTPS_PAGE)
    expect(reason).not.toBeNull()
    expect(reason).toContain('混合内容')
    expect(reason).toContain('wss://app.example.com/hub/ws')
    expect(reason).toContain('http://')
  })

  it('loopback 豁免:localhost / 127.0.0.1 / [::1] 不拦', () => {
    expect(mixedContentBlockReasonForContext('ws://localhost:6101/ws', HTTPS_PAGE)).toBeNull()
    expect(mixedContentBlockReasonForContext('ws://127.0.0.1:6101/ws', HTTPS_PAGE)).toBeNull()
    expect(mixedContentBlockReasonForContext('ws://[::1]:6101/ws', HTTPS_PAGE)).toBeNull()
  })

  it('页面非 https 不拦(http 页面连 ws:// 本就合法)', () => {
    expect(mixedContentBlockReasonForContext('ws://120.25.206.241:6101/ws', HTTP_PAGE)).toBeNull()
  })

  it('无页面上下文(SSR/测试环境)不拦', () => {
    expect(
      mixedContentBlockReasonForContext('ws://120.25.206.241:6101/ws', { protocol: '', host: '' }),
    ).toBeNull()
  })

  it('wss:// 地址不拦', () => {
    expect(
      mixedContentBlockReasonForContext('wss://120.25.206.241:6101/ws', HTTPS_PAGE),
    ).toBeNull()
  })

  it('URL 解析失败不拦(交由既有建连流程按网络错误报)', () => {
    expect(mixedContentBlockReasonForContext('not-a-url', HTTPS_PAGE)).toBeNull()
    expect(mixedContentBlockReasonForContext('', HTTPS_PAGE)).toBeNull()
  })

  it('host 为空时文案用占位域名,不产生 wss:///hub/ws 畸形地址', () => {
    const reason = mixedContentBlockReasonForContext('ws://1.2.3.4:6101/ws', {
      protocol: 'https:',
      host: '',
    })
    expect(reason).toContain('wss://<当前域名>/hub/ws')
  })
})

describe('isWsBlockedByMixedContent', () => {
  it('与文案判定一致(拦截返回 true,放行返回 false)', () => {
    expect(isWsBlockedByMixedContent('ws://192.168.1.10:6101/ws')).toBe(
      mixedContentBlockReasonForContext('ws://192.168.1.10:6101/ws', {
        protocol: typeof location !== 'undefined' ? location.protocol : '',
        host: typeof location !== 'undefined' ? location.host : '',
      }) !== null,
    )
    expect(
      isWsBlockedByMixedContent('ws://localhost:6101/ws'),
    ).toBe(false)
  })
})

describe('suggestDefaultHubUrlForContext', () => {
  it('https 页面 → 同源 wss://<host>/hub/ws(标准 nginx 反代路径)', () => {
    expect(suggestDefaultHubUrlForContext(HTTPS_PAGE)).toBe('wss://app.example.com/hub/ws')
    expect(
      suggestDefaultHubUrlForContext({ protocol: 'https:', host: '120.25.206.241' }),
    ).toBe('wss://120.25.206.241/hub/ws')
    expect(
      suggestDefaultHubUrlForContext({ protocol: 'https:', host: 'ny.iiifun.fun:8443' }),
    ).toBe('wss://ny.iiifun.fun:8443/hub/ws')
  })

  it('远程 http 页面 → 同源 ws://<host>/hub/ws', () => {
    expect(suggestDefaultHubUrlForContext(HTTP_PAGE)).toBe('ws://app.example.com/hub/ws')
  })

  it('本机(loopback)页面保持旧默认 ws://localhost:6101/ws(直连本机 hub,不经 nginx)', () => {
    expect(
      suggestDefaultHubUrlForContext({ protocol: 'http:', host: 'localhost:5173' }),
    ).toBe('ws://localhost:6101/ws')
    expect(
      suggestDefaultHubUrlForContext({ protocol: 'http:', host: '127.0.0.1:5173' }),
    ).toBe('ws://localhost:6101/ws')
    expect(
      suggestDefaultHubUrlForContext({ protocol: 'http:', host: '[::1]:5173' }),
    ).toBe('ws://localhost:6101/ws')
  })

  it('无页面上下文(SSR/测试环境)回退旧默认', () => {
    expect(suggestDefaultHubUrlForContext({ protocol: '', host: '' })).toBe(
      'ws://localhost:6101/ws',
    )
  })
})

