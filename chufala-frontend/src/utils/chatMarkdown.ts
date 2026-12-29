import MarkdownIt from 'markdown-it'

const md = new MarkdownIt({ html: false, linkify: true, breaks: true })

// 工具前后的两段回答可能直接相连。只在句末修复标题，保留代码示例和表格单元格。
function normalizeBlocks(source: string) {
  const lines = source.split(/\r?\n/)
  const result: string[] = []
  const columns = (line: string) => line.trim().replace(/^\||\|$/g, '').split('|').map(s => s.trim())
  let fence = ''
  for (let i = 0; i < lines.length; i++) {
    const line = lines[i]!
    const marker = /^ {0,3}(\x60{3,}|~{3,})/.exec(line)?.[1] ?? ''
    if (fence || marker) {
      if (!fence) fence = marker
      else if (marker.startsWith(fence) && line.trim() === marker) fence = ''
      result.push(line)
      continue
    }
    if (/^(?: {4}|\t)/.test(line)) {
      result.push(line)
      continue
    }
    if (!line.includes('|')) {
      result.push(line
        .replace(/^([^\x60\[\]<>]*[。！？!?])[ \t]*(#{2,6})[ \t]+(?=\S)/, '$1\n\n$2 ')
        .replace(/^(#{2,6})([^\s#])/, '$1 $2')
        .replace(/^([ \t]*\d+\.)([^\s\d])/, '$1 $2')
        .replace(/^([ \t]*-)([^\s\d-])/, '$1 $2'))
      continue
    }
    // 旧回复可能把主图拼成两列表格。只收起图片列，保留名称和其他表格、资料引用。
    const header = columns(line)
    if (header.length === 2 && /^\s*\|?\s*:?-+:?\s*\|\s*:?-+:?\s*\|?\s*$/.test(lines[i + 1] ?? '') &&
        (/图片|照片|配图|相片|主图|图示/.test(header[1]!) || imageLink(columns(lines[i + 2] ?? '')[1] ?? ''))) {
      const names: string[] = []
      let next = i + 2
      while (lines[next]?.includes('|')) {
        const [name, value = '', extra] = columns(lines[next]!)
        if (extra !== undefined || !name || (value && !imageLink(value) && !/^!\[/.test(value))) break
        names.push(name)
        next++
      }
      if (names.length && !lines[next]?.includes('|')) {
        result.push('', names.join('、'), '')
        i = next - 1
        continue
      }
    }
    result.push(line)
  }
  return result.join('\n')
}

function imageLink(href: string) {
  return /\.(?:jpe?g|png|gif|avif|webp|svg|bmp)(?![a-z0-9])/i.test(href)
}

function hideImageUrls(text: string) {
  return text.replace(/https?:\/\/[^\s<>|()，。！？、]+/gi, url => imageLink(url) ? '图片暂不可用' : url)
}

function ordinaryLink(href: string) {
  if (imageLink(href) || /[\s\\]/.test(href)) return false
  if (/^\/(?!\/)|^#/.test(href)) return true
  if (!/^https?:\/\//i.test(href)) return false
  try {
    const url = new URL(href)
    return !!url.hostname && !url.username && !url.password
  } catch { return false }
}

// 横向滚动由外层负责，保留 table 的原生列宽计算和表头语义。
md.renderer.rules.table_open = () => '<div data-reply-table role="region" aria-label="表格" tabindex="0"><table>\n'
md.renderer.rules.table_close = () => '</table></div>\n'
md.core.ruler.after('block', 'chat-tables', state => {
  const headings: string[] = []
  let column = 0
  for (const [index, token] of state.tokens.entries()) {
    if (token.type === 'table_open') headings.length = 0
    if (token.type === 'tr_open') column = 0
    if (token.type !== 'th_open' && token.type !== 'td_open') continue
    const text = state.tokens[index + 1]?.content ?? ''
    // 只保留 Markdown 声明的三种对齐方式，不向净化器开放 style。
    const align = /^text-align:(left|center|right)$/.exec(token.attrGet('style') ?? '')?.[1]
    token.attrs = null
    if (token.type === 'th_open') {
      headings[column] = text.replace(/\*/g, '').trim()
      token.attrSet('scope', 'col')
    }
    const heading = headings[column++] ?? ''
    const weather = heading === '天气' || heading === '天气状况'
    if (align) token.attrSet('data-align', align)
    else if (weather) token.attrSet('data-align', 'center')
    else if (/^(?:气温|温度|票价|价格|金额|费用|预算|合计)$/.test(heading)) token.attrSet('data-align', 'right')
    if (weather && token.type === 'td_open') token.attrSet('data-weather', '')
    if (column > 1 && text.length >= 14) token.attrSet('data-long', '')
  }
})

// 链接和图片由解析后的 token 判断，也覆盖引用式写法和自动链接。禁止把正文当作图片来源。
md.renderer.rules.image = (tokens, i) => md.utils.escapeHtml(hideImageUrls(tokens[i]!.content) || '图片暂不可用')
md.core.ruler.after('linkify', 'chat-links', state => {
  for (const block of state.tokens) {
    if (block.type === 'code_block' || block.type === 'fence') block.content = hideImageUrls(block.content)
    if (block.type !== 'inline' || !block.children) continue
    let blocked = false
    for (const token of block.children) {
      if (token.type === 'link_open') {
        const href = token.attrGet('href') ?? ''
        blocked = !ordinaryLink(href)
        if (blocked) token.hidden = true
        else {
          token.attrSet('rel', 'noopener noreferrer nofollow')
          token.attrSet('target', '_blank')
        }
      } else if (token.type === 'link_close') {
        if (blocked) token.hidden = true
        blocked = false
      } else if (token.type === 'text' || token.type === 'code_inline') {
        token.content = hideImageUrls(token.content)
      }
    }
  }
})

export function renderChatMarkdown(content: string, streaming: boolean) {
  let source = normalizeBlocks(content)
    // 兼容旧模型把工具字段抄进正文的写法，包括独立的括号行。
    .replace(/[（(]?[ \t]*[*\x60"]{0,2}hasPhoto[*\x60"]{0,2}[ \t]*[:：=][ \t]*[*\x60"]{0,2}(?:true|false|有配图|无配图|有图片|无图片|有图|无图|是|否)[*\x60"]{0,2}[ \t]*[）)]?/gi, '')
    .replace(/<\/?(?:img|picture|source|iframe|video|audio|embed|object|script|style|svg|link)\b[^<>]*(?:>|$)/gi, '')
  // 最后一段未结束的地址可能还没有后缀，等下一段补齐后再决定是否显示普通链接。
  if (streaming) source = source.replace(/https?:\/\/[^\s|<>]*$/i, '')
    .replace(/[（(]?[ \t]*[*\x60"]{0,2}hasPhoto[^\n]{0,18}$/i, '')
  return md.render(source)
}
