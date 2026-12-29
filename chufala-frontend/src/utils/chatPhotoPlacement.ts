import type { ChatPhoto } from './chatPhotos'

export interface PhotoGroup {
  target: HTMLElement
  items: ChatPhoto[]
  offset: number
}

// 名称只作文本比较，不参与 HTML 或选择器拼接。优先独立标题、段首和加粗的景点名，
// 避开开篇概览、结尾路线重复提及，以及代码、链接地址等非介绍内容。
function description(blocks: HTMLElement[], name: string, names: string[]) {
  let best: HTMLElement | undefined
  let score = 0
  for (const el of blocks) {
    const text = el.textContent?.trim() ?? ''
    if (!text.includes(name)) continue
    const lead = text.replace(/^[\d\s.、):：）-]+/, '').startsWith(name)
    const strong = [...el.querySelectorAll('strong')].some(node => node.textContent?.trim() === name)
    const heading = /^H[1-6]$/.test(el.tagName)
    const rank = (heading ? 6 : strong ? 4 : 0) + (lead ? 5 : 0) + 1
    if (rank <= score) continue
    best = el
    score = rank
    if (heading) {
      const next = el.nextElementSibling
      if (next instanceof HTMLParagraphElement &&
          !names.some(other => other !== name && next.textContent?.includes(other))) best = next
    }
  }
  return best
}

export function placePhotos(body: HTMLElement, photos: ChatPhoto[]): PhotoGroup[] {
  if (!photos.length) return []
  const names = photos.map(p => p.name)
  // 单换行会生成同一个段落内的 br。下行另起景点介绍时，分开两个段落再定位图片。
  for (const br of body.querySelectorAll('p > br')) {
    const p = br.parentElement!
    let next = br.nextSibling
    while (next && !next.textContent?.trim()) next = next.nextSibling
    if (!names.some(name => next?.textContent?.trim().startsWith(name))) continue
    const continuation = document.createElement('p')
    while (br.nextSibling) continuation.append(br.nextSibling)
    br.remove()
    p.after(continuation)
  }
  const blocks = [...body.querySelectorAll<HTMLElement>('p, li, h1, h2, h3, h4, h5, h6, [data-reply-table]')]
  const anchors = new Map<HTMLElement, ChatPhoto[]>()
  for (const photo of photos) {
    const anchor = description(blocks, photo.name, names) ?? body
    const items = anchors.get(anchor) ?? []
    items.push(photo)
    anchors.set(anchor, items)
  }

  // 先按正文顺序确定前三张。一个段落内列出多个景点时才共用一组图。
  let offset = 0
  const groups: PhotoGroup[] = []
  for (const anchor of [...blocks, body]) {
    const items = anchors.get(anchor)
    if (!items) continue
    const target = document.createElement('div')
    if (anchor === body || anchor.tagName === 'LI') anchor.append(target)
    else anchor.after(target)
    groups.push({ target, items, offset })
    offset += items.length
  }
  return groups
}
