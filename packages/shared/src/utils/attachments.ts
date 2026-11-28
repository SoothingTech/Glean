import { fetchAttachmentBlob } from '../api/ingest'
import type { MessageFragment } from '../types/api'

const IMAGE_EXT_RE = /\.(png|jpe?g|webp|bmp|gif)(\?|$)/i

/** 获取片段关联的图片附件数量（兼容单图旧字段与多图 attachmentKeys） */
export function getFragmentAttachmentCount(fragment: MessageFragment): number {
  if (!fragment.attachmentKey) {
    return 0
  }
  const count = Number(fragment.metadata?.attachmentCount ?? 0)
  if (Number.isFinite(count) && count > 0) {
    return Math.min(5, Math.floor(count))
  }
  const keys = fragment.metadata?.attachmentKeys
  if (Array.isArray(keys) && keys.length > 0) {
    return Math.min(5, keys.length)
  }
  return 1
}

/** 判断片段附件是否为可内联展示的图片 */
export function isImageFragment(fragment: MessageFragment): boolean {
  if (!fragment.attachmentKey) {
    return false
  }
  const filename = typeof fragment.metadata?.attachmentFilename === 'string'
    ? fragment.metadata.attachmentFilename
    : ''
  if (IMAGE_EXT_RE.test(filename) || IMAGE_EXT_RE.test(fragment.attachmentKey)) {
    return true
  }
  return fragment.metadata?.channel === 'OCR'
}

export interface LoadedFragmentImage {
  index: number
  url: string | null
  loading: boolean
  error: boolean
}

/**
 * 通过带 Bearer JWT 的 apiBlob 拉取片段加密图片并转为 ObjectURL，
 * 返回状态数组并在传入回调/清理时统一释放 ObjectURL。
 */
export async function loadFragmentImageUrl(fragmentId: string, index: number): Promise<string> {
  const blob = await fetchAttachmentBlob(fragmentId, index)
  return URL.createObjectURL(blob)
}
