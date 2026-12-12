import type { ConsentLevel, SourceType } from '../types/api'

/**
 * 与 docs/contract/enums.json 对齐的前端枚举展示常量（5.7.3.1）。
 * 接口与状态只传 code，展示文案统一取 label。
 */
export const SOURCE_TYPE_META: Record<
  SourceType,
  { code: SourceType; label: string; desc: string; requiredLevel: ConsentLevel }
> = {
  MANUAL: {
    code: 'MANUAL',
    label: '手动',
    desc: '文本粘贴、截图 OCR 与语音转写',
    requiredLevel: 'L1',
  },
  QQ: {
    code: 'QQ',
    label: 'QQ',
    desc: 'OneBot 11 群聊与单聊回调 / 反向 WS',
    requiredLevel: 'L2',
  },
  QQ_OFFICIAL: {
    code: 'QQ_OFFICIAL',
    label: 'QQ 官方',
    desc: 'QQ 开放平台官方机器人（采集页登录后 Gateway 直连）',
    requiredLevel: 'L2',
  },
  WECHAT: {
    code: 'WECHAT',
    label: '微信',
    desc: 'ClawBot iLink 通道消息回调',
    requiredLevel: 'L2',
  },
  NOTIFY: {
    code: 'NOTIFY',
    label: '通知',
    desc: '通知栏批量上报',
    requiredLevel: 'L3',
  },
}

export const CONSENT_LEVEL_LABELS: Record<ConsentLevel, string> = {
  L0: '关闭',
  L1: '手动投递',
  L2: '机器人会话',
  L3: '通知感知',
}
