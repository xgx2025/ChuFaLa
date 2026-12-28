export interface ChatPhoto { name: string, url: string }
export const previewSize = 3
const maxPhotos = 8

const origin = 'https://chufala.oss-cn-shenzhen.aliyuncs.com/'
const objectKey = /^[\da-f]{8}(?:-[\da-f]{4}){3}-[\da-f]{12}\.(?:jpe?g|png|webp)$/i
const validId = (id: unknown) => typeof id === 'string' && /^\d{1,19}$/.test(id)

/** 仅接收完成事件或本人历史的独立字段。正文、用户上传和进度都没有授权加载图片的能力。 */
export function parsePhotos(rows: unknown): ChatPhoto[] | undefined {
  if (!Array.isArray(rows) || rows.length > maxPhotos) return
  const photos: ChatPhoto[] = []
  for (const row of rows) {
    if (typeof row?.name !== 'string' || !row.name.trim() || row.name.length > 100 ||
      /[\u0000-\u001f\u007f-\u009f]/.test(row.name) ||
      typeof row.url !== 'string' || !row.url.startsWith(origin) || !objectKey.test(row.url.slice(origin.length)) ||
      photos.some(p => p.name === row.name || p.url === row.url)) continue
    photos.push({ name: row.name, url: row.url })
  }
  return photos.length ? photos : undefined
}

export function historyPhotos(row: {
  id: string, role: string, generationStatus?: string, conversationId?: string, photos?: unknown
}, conversationId: string) {
  if (row.role !== 'assistant' || row.generationStatus !== 'COMPLETED' || !validId(row.id) ||
    !validId(conversationId) || row.conversationId !== conversationId) return
  return parsePhotos(row.photos)
}

export function completedPhotos(raw: string, conversationId: string | undefined, messageId: string) {
  if (!validId(conversationId) || !validId(messageId) || !raw || raw.length > 4096) return
  try {
    const snapshot = JSON.parse(raw)
    if (snapshot?.conversationId === conversationId && snapshot.messageId === messageId) {
      return parsePhotos(snapshot.photos)
    }
  } catch { /* 旧终态为空，异常数据只展示文字 */ }
}
