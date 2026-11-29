// 目录纯函数单测:编号→中文名、风险/状态图例中文、必填参数提示。全部接收 CatalogData | null,
// 「目录未就绪(null)」是每个函数都必须安全处理的边界。
import { describe, expect, it } from 'vitest'
import { cmdLabel, cmdName, requiredText, riskText, stateText } from './catalog'
import type { CatalogData } from './catalog'

function cat(overrides: Partial<CatalogData> = {}): CatalogData {
  return {
    commands: [
      { type: 203, name: '发送文本消息', required: ['titleList', 'receivedContent'] },
      { type: 201, name: '无必填项指令', required: [] },
    ],
    byType: new Map([
      [203, { type: 203, name: '发送文本消息', required: ['titleList', 'receivedContent'] }],
      [201, { type: 201, name: '无必填项指令', required: [] }],
    ]),
    statusLegend: { queued: '已入队(待会话投递)', succeeded: '成功' },
    riskLegend: { L2: '高风险(群解散/删联系人/清缓存等,需独立审批)', L0: '只读(不改变任何状态)' },
    ...overrides,
  }
}

describe('cmdName / cmdLabel', () => {
  it('已知编号返回中文名;未知编号返回 null(调用方降级为编号本身)', () => {
    expect(cmdName(cat(), 203)).toBe('发送文本消息')
    expect(cmdName(cat(), 999)).toBeNull()
  })

  it('目录未就绪(null)时返回 null;type 为 undefined/null 时返回 null', () => {
    expect(cmdName(null, 203)).toBeNull()
    expect(cmdName(cat(), undefined)).toBeNull()
    expect(cmdName(cat(), null)).toBeNull()
  })

  it('cmdLabel:有名 →「名 编号」;无名或目录空 → 编号字符串;type 空 →「—」', () => {
    expect(cmdLabel(cat(), 203)).toBe('发送文本消息 203')
    expect(cmdLabel(cat(), 999)).toBe('999')
    expect(cmdLabel(null, 203)).toBe('203')
    expect(cmdLabel(cat(), undefined)).toBe('—')
    expect(cmdLabel(cat(), null)).toBe('—')
  })

  it('byType 键按 Number() 归一(loadCatalog 建 Map 时也是 Number(c.type))', () => {
    expect(cmdName(cat(), 203)).toBe('发送文本消息')
    expect(cmdLabel(cat(), 201)).toBe('无必填项指令 201')
  })
})

describe('riskText:取图例括号前主干', () => {
  it('有图例:截到第一个「(」之前', () => {
    expect(riskText(cat(), 'L2')).toBe('高风险')
    expect(riskText(cat(), 'L0')).toBe('只读')
  })

  it('无图例或目录 null:原样回显风险码;空值 →「—」', () => {
    expect(riskText(cat(), 'L9')).toBe('L9')
    expect(riskText(null, 'L2')).toBe('L2')
    expect(riskText(cat(), undefined)).toBe('—')
    expect(riskText(cat(), '')).toBe('—')
  })

  it('图例不含括号时整句返回', () => {
    expect(riskText(cat({ riskLegend: { L1: '白名单' } }), 'L1')).toBe('白名单')
  })
})

describe('stateText:图例优先,目录外状态词走内置兜底表', () => {
  it('图例命中:返回官方完整句(不截括号)', () => {
    expect(stateText(cat(), 'queued')).toBe('已入队(待会话投递)')
  })

  it('图例未命中:内置兜底表(created/dispatching/running/approved/rejected/pending/dead/delivered/retrying/timeout)', () => {
    const c = cat({ statusLegend: {} })
    expect(stateText(c, 'created')).toBe('已创建')
    expect(stateText(c, 'dispatching')).toBe('下发中')
    expect(stateText(c, 'running')).toBe('执行中')
    expect(stateText(c, 'approved')).toBe('已批准')
    expect(stateText(c, 'rejected')).toBe('已驳回')
    expect(stateText(c, 'pending')).toBe('待审批')
    expect(stateText(c, 'dead')).toBe('死信')
    expect(stateText(c, 'delivered')).toBe('已投递')
    expect(stateText(c, 'retrying')).toBe('重试中')
    expect(stateText(c, 'timeout')).toBe('超时')
  })

  it('目录 null 时同样走兜底表;兜底表外的词(如 queued)原样回显英文;空值 →「—」', () => {
    // 如实钉一个盲点:兜底表没有 queued / succeeded / waiting 等词,目录未就绪时这些状态会裸露英文。
    // 目录就绪时由服务端 statusLegend 覆盖,所以这是「目录未到」的瞬态降级,还是算缺陷,由所有者定(本批不改实现)。
    expect(stateText(null, 'queued')).toBe('queued')
    expect(stateText(null, 'created')).toBe('已创建')
    expect(stateText(cat(), 'brand_new')).toBe('brand_new')
    expect(stateText(cat(), undefined)).toBe('—')
    expect(stateText(cat(), null)).toBe('—')
    expect(stateText(cat(), '')).toBe('—')
  })

  it('目录未就绪时裸露英文的服务端状态词(如实钉现状;是否算缺陷由所有者定)', () => {
    // 服务端 statusLegend(console.go handleCatalog)共 8 个词:queued / dispatched / succeeded / failed /
    // expired / rejected / execution_unknown / awaiting_approval;内置兜底表只与它重合 rejected。
    // 目录未到(首帧、目录请求失败——后者见 catalogLoad.test.ts 的「永不重试」)时,这些词以英文码直接
    // 出现在台账里;rejected 则在目录就绪前后措辞不同(兜底「已驳回」vs 图例「拒收」)。
    expect(stateText(null, 'succeeded')).toBe('succeeded')
    expect(stateText(null, 'failed')).toBe('failed')
    expect(stateText(null, 'dispatched')).toBe('dispatched')
    expect(stateText(null, 'expired')).toBe('expired')
    expect(stateText(null, 'awaiting_approval')).toBe('awaiting_approval')
    expect(stateText(null, 'execution_unknown')).toBe('execution_unknown')
    expect(stateText(null, 'rejected')).toBe('已驳回')
    expect(stateText(cat({ statusLegend: { rejected: '拒收' } }), 'rejected')).toBe('拒收')
    // 目录就绪但图例漏词时同样裸露
    expect(stateText(cat({ statusLegend: {} }), 'succeeded')).toBe('succeeded')
  })
})

describe('requiredText', () => {
  it('有必填 → 逗号连接;空数组 → 空串;未知编号 → 空串;type 空 → 空串', () => {
    expect(requiredText(cat(), 203)).toBe('titleList, receivedContent')
    expect(requiredText(cat(), 201)).toBe('')
    expect(requiredText(cat(), 999)).toBe('')
    expect(requiredText(null, 203)).toBe('')
    expect(requiredText(cat(), undefined)).toBe('')
    expect(requiredText(cat(), null)).toBe('')
  })

  it('required 不是数组(服务端给了字符串)→ 空串,不崩', () => {
    const c = cat()
    c.byType.set(7, { type: 7, name: 'x', required: 'titleList' as unknown as string[] })
    expect(requiredText(c, 7)).toBe('')
  })
})
