// 指令实时风险分级 / 单值查询留存 / 508 多项查询留存分页与单条正文 / 采集观测正文展开单测。
// 在 fetch 边界打桩:真实走 endpoints.ts + client.ts 的 URL/query 拼接与 ApiError 解析。
import { fireEvent, render, screen, waitFor } from '@testing-library/react'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { ToastProvider } from '../ui/Toast'
import { MultiQueryItemsSection, QueryResultSection, SubmitPanel } from './Commands'
import { ObservationList } from './Capture'

function jsonRes(body: unknown, status = 200): Response {
  return new Response(JSON.stringify(body), {
    status,
    headers: { 'Content-Type': 'application/json' },
  })
}

function deferred<T>() {
  let resolve!: (v: T) => void
  let reject!: (e: unknown) => void
  const promise = new Promise<T>((res, rej) => {
    resolve = res
    reject = rej
  })
  return { promise, resolve, reject }
}

const CATALOG_PAYLOAD = {
  commands: [
    { type: 503, name: '查询会话信息', group: '查询', risk: 'L0', example: '{"type":503}' },
    { type: 206, name: '新建外部群', group: '群管理', risk: 'L1', example: '{"type":206}' },
    { type: 219, name: '解散群', group: '群管理', risk: 'L2', example: '{"type":219,"groupName":"g"}' },
  ],
  riskLegend: {
    L0: '低风险（只读查询与基础动作）',
    L1: '中风险（需白名单与频控）',
    L2: '高风险（群解散/删联系人等，需独立审批）',
  },
}

let fetchSpy: ReturnType<typeof vi.fn<typeof fetch>>

beforeEach(() => {
  fetchSpy = vi.fn<typeof fetch>()
  vi.stubGlobal('fetch', fetchSpy)
})

afterEach(() => {
  vi.unstubAllGlobals()
})

describe('SubmitPanel:GET /risk/{type} 实时风险级与 L2 审批提示', () => {
  it('切换指令类型实时查询 /risk/{type},L2 显示「需审批令牌决议」提示', async () => {
    const requestedUrls: string[] = []
    fetchSpy.mockImplementation(async (input: RequestInfo | URL) => {
      const url = String(input)
      requestedUrls.push(url)
      if (url.endsWith('/api/v1/admin/catalog')) return jsonRes(CATALOG_PAYLOAD)
      if (url.endsWith('/api/v1/admin/risk/503')) return jsonRes({ type: 503, riskClass: 'L0' })
      if (url.endsWith('/api/v1/admin/risk/206')) return jsonRes({ type: 206, riskClass: 'L1' })
      if (url.endsWith('/api/v1/admin/risk/219')) return jsonRes({ type: 219, riskClass: 'L2' })
      return jsonRes({ error: 'NOT_FOUND', message: url }, 404)
    })

    render(
      <ToastProvider>
        <SubmitPanel onDone={() => {}} />
      </ToastProvider>,
    )

    // 初始默认选中目录首项 503 → L0,无 L2 审批提示
    await waitFor(() => {
      expect(screen.getByTestId('submit-risk-badge').getAttribute('data-risk')).toBe('L0')
    })
    expect(screen.queryByTestId('submit-risk-l2-notice')).toBeNull()

    // 切换为 L1 (206)
    const select = screen.getByRole('combobox')
    fireEvent.change(select, { target: { value: '206' } })
    await waitFor(() => {
      expect(screen.getByTestId('submit-risk-badge').getAttribute('data-risk')).toBe('L1')
    })
    expect(screen.queryByTestId('submit-risk-l2-notice')).toBeNull()

    // 切换为 L2 (219) → 显示 L2 标签与「需审批令牌决议」提示
    fireEvent.change(select, { target: { value: '219' } })
    await waitFor(() => {
      expect(screen.getByTestId('submit-risk-badge').getAttribute('data-risk')).toBe('L2')
    })
    expect(screen.getByTestId('submit-risk-l2-notice').textContent).toContain('需审批令牌决议')
    expect(requestedUrls).toContain('/api/v1/admin/risk/503')
    expect(requestedUrls).toContain('/api/v1/admin/risk/206')
    expect(requestedUrls).toContain('/api/v1/admin/risk/219')
  })

  it('风险接口报错时如实展示错误,不伪造风险级;迟到响应不覆盖新选择', async () => {
    const slow503 = deferred<Response>()
    fetchSpy.mockImplementation((input: RequestInfo | URL) => {
      const url = String(input)
      if (url.endsWith('/api/v1/admin/catalog')) return Promise.resolve(jsonRes(CATALOG_PAYLOAD))
      if (url.endsWith('/api/v1/admin/risk/503')) return slow503.promise
      if (url.endsWith('/api/v1/admin/risk/219')) return Promise.resolve(jsonRes({ type: 219, riskClass: 'L2' }))
      if (url.endsWith('/api/v1/admin/risk/206')) {
        return Promise.resolve(jsonRes({ error: 'INVALID_TYPE', message: '类型不受支持' }, 400))
      }
      return Promise.resolve(jsonRes({}, 404))
    })

    render(
      <ToastProvider>
        <SubmitPanel onDone={() => {}} />
      </ToastProvider>,
    )

    const select = await screen.findByRole('combobox')
    await waitFor(() => expect((select as HTMLSelectElement).options.length).toBe(3))

    // 503 仍在途时切到 219 → 先落位 L2;随后 503 迟到到达,不得覆盖 L2
    fireEvent.change(select, { target: { value: '219' } })
    await waitFor(() => {
      expect(screen.getByTestId('submit-risk-badge').getAttribute('data-risk')).toBe('L2')
    })
    slow503.resolve(jsonRes({ type: 503, riskClass: 'L0' }))
    await new Promise((r) => setTimeout(r, 20))
    expect(screen.getByTestId('submit-risk-badge').getAttribute('data-risk')).toBe('L2')

    // 切到报错的 206 → 显示错误提示,不显示旧 L2
    fireEvent.change(select, { target: { value: '206' } })
    await waitFor(() => {
      expect(screen.getByTestId('submit-risk-error').textContent).toContain('类型不受支持')
    })
    expect(screen.queryByTestId('submit-risk-badge')).toBeNull()
  })
})

describe('QueryResultSection:单值查询留存元数据与按需正文加载', () => {
  it('挂载仅拉元数据(?target=),点击「加载正文」才请求 /body 并渲染 JSON,支持收起', async () => {
    const urls: string[] = []
    fetchSpy.mockImplementation(async (input: RequestInfo | URL) => {
      const url = String(input)
      urls.push(url)
      if (url === '/api/v1/admin/commands/cmd-503/query-result?target=dev-a') {
        return jsonRes({
          commandId: 'cmd-503',
          target: 'dev-a',
          type: 503,
          mode: 'B',
          policyVersion: 2,
          firstAdmit: 1730000000000,
          bodyExpires: 1730086400000,
          dataState: 'confirmed',
          deliveryState: 'delivered',
          httpStatus: 200,
        })
      }
      if (url === '/api/v1/admin/commands/cmd-503/query-result/body?target=dev-a') {
        return jsonRes({
          commandId: 'cmd-503',
          target: 'dev-a',
          dataState: 'confirmed',
          deliveryState: 'delivered',
          body: { nickname: '研发助手', corpName: '示例企业' },
        })
      }
      return jsonRes({ error: 'UNEXPECTED', message: url }, 404)
    })

    render(<QueryResultSection commandId="cmd-503" target="dev-a" />)

    await waitFor(() => {
      expect(screen.getByTestId('query-result-data-state').textContent).toBe('confirmed')
    })
    expect(screen.getByTestId('query-result-delivery-state').textContent).toBe('delivered')
    // 按需加载:点击前不得请求 /body
    expect(urls).toEqual(['/api/v1/admin/commands/cmd-503/query-result?target=dev-a'])

    fireEvent.click(screen.getByTestId('query-result-load-body'))
    await waitFor(() => {
      expect(screen.getByTestId('query-result-body').textContent).toContain('研发助手')
    })
    expect(urls).toEqual([
      '/api/v1/admin/commands/cmd-503/query-result?target=dev-a',
      '/api/v1/admin/commands/cmd-503/query-result/body?target=dev-a',
    ])

    // 收起正文
    fireEvent.click(screen.getByTestId('query-result-hide-body'))
    expect(screen.queryByTestId('query-result-body')).toBeNull()
  })

  it('无留存(dataState=not_retained)如实展示并禁用「加载正文」', async () => {
    fetchSpy.mockResolvedValueOnce(
      jsonRes({ commandId: 'cmd-none', target: 'dev-a', dataState: 'not_retained', deliveryState: 'not_queued' }),
    )

    render(<QueryResultSection commandId="cmd-none" target="dev-a" />)

    await waitFor(() => {
      expect(screen.getByTestId('query-result-not-retained')).toBeTruthy()
    })
    expect(screen.getByTestId('query-result-data-state').textContent).toBe('not_retained')
    expect((screen.getByTestId('query-result-load-body') as HTMLButtonElement).disabled).toBe(true)
  })

  it('服务端未开启留存(503 QUERY_RETENTION_DISABLED)如实展示服务端消息', async () => {
    fetchSpy.mockResolvedValueOnce(
      jsonRes({ error: 'QUERY_RETENTION_DISABLED', message: 'Synthetic query retention candidate is not enabled' }, 503),
    )

    render(<QueryResultSection commandId="cmd-off" target="dev-a" />)

    await waitFor(() => {
      expect(screen.getByTestId('query-result-disabled').textContent).toContain('QUERY_RETENTION_DISABLED')
    })
    expect(screen.getByTestId('query-result-disabled').textContent).toContain('not enabled')
    expect(screen.queryByTestId('query-result-load-body')).toBeNull()
  })

  it('正文已过期(200 但不含 body)与正文请求失败均如实提示', async () => {
    fetchSpy
      .mockResolvedValueOnce(jsonRes({ commandId: 'cmd-exp', target: 'dev-a', dataState: 'expired', deliveryState: 'delivered' }))
      .mockResolvedValueOnce(jsonRes({ commandId: 'cmd-exp', target: 'dev-a', dataState: 'expired', deliveryState: 'delivered' }))
      .mockResolvedValueOnce(jsonRes({ error: 'STORE_ERROR', message: '读取正文失败' }, 500))

    render(<QueryResultSection commandId="cmd-exp" target="dev-a" />)

    await waitFor(() => {
      expect(screen.getByTestId('query-result-data-state').textContent).toBe('expired')
    })
    fireEvent.click(screen.getByTestId('query-result-load-body'))
    await waitFor(() => {
      expect(screen.getByTestId('query-result-body-empty').textContent).toContain('服务端未返回正文')
    })

    // 再次点击重新加载 → 500 错误如实显示
    fireEvent.click(screen.getByTestId('query-result-load-body'))
    await waitFor(() => {
      expect(screen.getByTestId('query-result-body-error').textContent).toContain('读取正文失败')
    })
  })
})

describe('MultiQueryItemsSection:508 多项留存分页与单条正文查看', () => {
  it('真点下一页/上一页翻页 + 真点单条「查看正文」按需加载并展示 JSON', async () => {
    const urls: string[] = []
    fetchSpy.mockImplementation(async (input: RequestInfo | URL) => {
      const url = String(input)
      urls.push(url)
      if (url === '/api/v1/admin/commands/cmd-508/query-items?target=dev-b&limit=2&offset=0') {
        return jsonRes({
          commandId: 'cmd-508',
          target: 'dev-b',
          type: 508,
          queryResultVersion: 1,
          expectedItems: 4,
          receivedItems: 3,
          transportComplete: false,
          coverage: 'unverified',
          missingIndexes: [2],
          items: [
            { resultItemIndex: 0, dataState: 'confirmed', deliveryState: 'delivered', itemOutcome: 'observed', bodyAvailable: true, bodyBytes: 120 },
            { resultItemIndex: 1, dataState: 'confirmed', deliveryState: 'delivered', itemOutcome: 'observed', bodyAvailable: true, bodyBytes: 145 },
          ],
          nextOffset: 2,
        })
      }
      if (url === '/api/v1/admin/commands/cmd-508/query-items?target=dev-b&limit=2&offset=2') {
        return jsonRes({
          commandId: 'cmd-508',
          target: 'dev-b',
          type: 508,
          queryResultVersion: 1,
          expectedItems: 4,
          receivedItems: 3,
          transportComplete: false,
          coverage: 'unverified',
          missingIndexes: [2],
          items: [
            { resultItemIndex: 3, dataState: 'confirmed', deliveryState: 'pending', itemOutcome: 'failed', bodyAvailable: true, bodyBytes: 64 },
          ],
          nextOffset: null,
        })
      }
      if (url === '/api/v1/admin/commands/cmd-508/query-items/1?target=dev-b') {
        return jsonRes({
          commandId: 'cmd-508',
          target: 'dev-b',
          type: 508,
          resultItemIndex: 1,
          dataState: 'confirmed',
          deliveryState: 'delivered',
          itemOutcome: 'observed',
          bodyAvailable: true,
          bodyBytes: 145,
          body: { groupName: '产品交付群', groupOwner: '张三', nameList: ['张三', '李四'] },
        })
      }
      return jsonRes({ error: 'UNEXPECTED', message: url }, 404)
    })

    render(<MultiQueryItemsSection commandId="cmd-508" target="dev-b" pageSize={2} />)

    await waitFor(() => {
      expect(screen.getByTestId('multi-item-row-0')).toBeTruthy()
      expect(screen.getByTestId('multi-item-row-1')).toBeTruthy()
    })
    expect(screen.getByTestId('multi-query-counts').textContent).toBe('3 / 4')
    expect(screen.getByTestId('multi-query-missing').textContent).toBe('2')
    expect((screen.getByTestId('multi-query-prev') as HTMLButtonElement).disabled).toBe(true)
    expect((screen.getByTestId('multi-query-next') as HTMLButtonElement).disabled).toBe(false)

    // 点击分项 #1 「查看正文」
    fireEvent.click(screen.getByTestId('multi-item-body-btn-1'))
    await waitFor(() => {
      expect(screen.getByTestId('multi-item-body-row-1').textContent).toContain('产品交付群')
    })

    // 收起后再展开,复用缓存不再发请求
    const countAfterFirstLoad = urls.length
    fireEvent.click(screen.getByTestId('multi-item-body-btn-1'))
    expect(screen.queryByTestId('multi-item-body-row-1')).toBeNull()
    fireEvent.click(screen.getByTestId('multi-item-body-btn-1'))
    expect(screen.getByTestId('multi-item-body-row-1').textContent).toContain('产品交付群')
    expect(urls.length).toBe(countAfterFirstLoad)

    // 点击「下一页」→ offset=2,显示 #3,下一页变禁用、上一页可用
    fireEvent.click(screen.getByTestId('multi-query-next'))
    await waitFor(() => {
      expect(screen.getByTestId('multi-item-row-3')).toBeTruthy()
    })
    expect((screen.getByTestId('multi-query-prev') as HTMLButtonElement).disabled).toBe(false)
    expect((screen.getByTestId('multi-query-next') as HTMLButtonElement).disabled).toBe(true)

    // 点击「上一页」→ 回到 offset=0
    fireEvent.click(screen.getByTestId('multi-query-prev'))
    await waitFor(() => {
      expect(screen.getByTestId('multi-item-row-0')).toBeTruthy()
    })
    expect(urls).toEqual([
      '/api/v1/admin/commands/cmd-508/query-items?target=dev-b&limit=2&offset=0',
      '/api/v1/admin/commands/cmd-508/query-items/1?target=dev-b',
      '/api/v1/admin/commands/cmd-508/query-items?target=dev-b&limit=2&offset=2',
      '/api/v1/admin/commands/cmd-508/query-items?target=dev-b&limit=2&offset=0',
    ])
  })

  it('503 未开启与 404 无多项留存元数据均如实展示', async () => {
    fetchSpy.mockResolvedValueOnce(
      jsonRes({ error: 'QUERY_RETENTION_DISABLED', message: 'Synthetic query retention candidate is not enabled' }, 503),
    )
    const { rerender } = render(<MultiQueryItemsSection commandId="cmd-508-a" target="dev-b" />)
    await waitFor(() => {
      expect(screen.getByTestId('multi-query-disabled').textContent).toContain('QUERY_RETENTION_DISABLED')
    })

    fetchSpy.mockResolvedValueOnce(jsonRes({ error: 'NOT_FOUND', message: 'No retained multi-result metadata' }, 404))
    rerender(<MultiQueryItemsSection commandId="cmd-508-b" target="dev-b" />)
    await waitFor(() => {
      expect(screen.getByTestId('multi-query-not-found').textContent).toContain('No retained multi-result metadata')
    })
  })
})

describe('ObservationList:采集观测行「查看正文」按需展开(?target=)', () => {
  it('初始不拉正文;点击「查看正文」携带 ?target= 加载并展开 JSON;支持收起与错误重试', async () => {
    const urls: string[] = []
    let failOnce = true
    fetchSpy.mockImplementation(async (input: RequestInfo | URL) => {
      const url = String(input)
      urls.push(url)
      if (url === '/api/v1/admin/message-observations/ev-001/body?target=dev-cap') {
        return jsonRes({
          eventId: 'ev-001',
          deviceId: 'dev-cap',
          dataState: 'confirmed',
          bodyAvailable: true,
          body: { titleList: ['值班群'], messageList: [{ itemMessageList: [{ text: '现场消息正文' }] }] },
        })
      }
      if (url === '/api/v1/admin/message-observations/ev-002/body?target=dev-cap') {
        if (failOnce) {
          failOnce = false
          return jsonRes({ error: 'NOT_FOUND', message: 'Observation unavailable' }, 404)
        }
        return jsonRes({
          eventId: 'ev-002',
          deviceId: 'dev-cap',
          dataState: 'expired',
          bodyAvailable: false,
        })
      }
      return jsonRes({}, 404)
    })

    render(
      <ObservationList
        target="dev-cap"
        items={[
          {
            eventId: 'ev-001',
            observedAt: 1730000000000,
            messageCount: 1,
            dataState: 'confirmed',
            deliveryState: 'delivered',
            bodyAvailable: true,
          },
          {
            eventId: 'ev-002',
            observedAt: 1730000005000,
            messageCount: 2,
            dataState: 'expired',
            deliveryState: 'delivered',
            bodyAvailable: false,
          },
        ]}
      />,
    )

    // 初始零正文请求
    expect(urls).toEqual([])

    // 点 ev-001 查看正文
    fireEvent.click(screen.getByTestId('obs-body-btn-ev-001'))
    await waitFor(() => {
      expect(screen.getByTestId('obs-body-pre-ev-001').textContent).toContain('现场消息正文')
    })
    expect(urls).toEqual(['/api/v1/admin/message-observations/ev-001/body?target=dev-cap'])

    // 收起正文
    fireEvent.click(screen.getByTestId('obs-body-btn-ev-001'))
    expect(screen.queryByTestId('obs-body-row-ev-001')).toBeNull()

    // 点 ev-002 → 先 404 如实提示,点重试后返回无正文(已过期)如实提示
    fireEvent.click(screen.getByTestId('obs-body-btn-ev-002'))
    await waitFor(() => {
      expect(screen.getByTestId('obs-body-row-ev-002').textContent).toContain('Observation unavailable')
    })
    fireEvent.click(screen.getByRole('button', { name: '重试' }))
    await waitFor(() => {
      expect(screen.getByTestId('obs-body-empty-ev-002').textContent).toContain('服务端未返回正文')
    })
  })

  it('无观测记录时显示空态且不发请求', () => {
    render(<ObservationList target="dev-cap" items={[]} />)
    expect(screen.getByTestId('capture-observations-empty').textContent).toContain('暂无采集观测记录')
    expect(fetchSpy).not.toHaveBeenCalled()
  })
})
