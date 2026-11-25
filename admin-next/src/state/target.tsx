// 设备作用域（2026-11-26 无头浏览器 E2E 发现）：服务端对「清队记录对账 / 采集观测读回 / 授权面」
// 一律要求 ?target=（deviceId），缺省即 400 INVALID_QUERY——而队列页与采集页此前不带 target 轮询，
// 每次进入页面都打出失败请求、列表永远为空。这里统一提供作用域：优先地址栏 ?target= 深链，
// 否则取设备台账首台；尚未确定时调用方不得发请求。
import { useEffect, useState } from 'react'
import { useSearchParams } from 'react-router-dom'
import { getDevices } from '../api/endpoints'

export function useTarget(): string {
  const [params] = useSearchParams()
  const explicit = params.get('target') || ''
  const [first, setFirst] = useState('')
  useEffect(() => {
    if (explicit) return
    let stop = false
    getDevices()
      .then((d) => {
        if (stop) return
        setFirst(d?.devices?.[0]?.deviceId ?? '')
      })
      .catch(() => {})
    return () => {
      stop = true
    }
  }, [explicit])
  return explicit || first
}
