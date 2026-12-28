import MarkdownIt from 'markdown-it'

const md = new MarkdownIt({ html: false, linkify: true, breaks: true })

// 旧回复可能把主图拼成两列表格。只收起图片列，保留名称和其他表格、资料引用。
function compactPhotoTables(source: string) {
  const lines = source.split(/\r?\n/)
  const result: string[] = []
  const columns = (line: string) => line.trim().replace(/^\||\|$/g, '').split('|').map(s => s.trim())
  for (let i = 0; i < lines.length; i++) {
    const line = lines[i]!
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
  let source = compactPhotoTables(content)
    // 兼容旧模型把工具字段抄进正文的写法，包括独立的括号行。
    .replace(/[（(]?[ \t]*[*\x60"]{0,2}hasPhoto[*\x60"]{0,2}[ \t]*[:：=][ \t]*[*\x60"]{0,2}(?:true|false|有配图|无配图|有图片|无图片|有图|无图|是|否)[*\x60"]{0,2}[ \t]*[）)]?/gi, '')
    .replace(/<\/?(?:img|picture|source|iframe|video|audio|embed|object|script|style|svg|link)\b[^<>]*(?:>|$)/gi, '')
    .replace(/^(#{2,6})([^\s#])/gm, '$1 $2')
    .replace(/^([ \t]*\d+\.)([^\s\d])/gm, '$1 $2')
    .replace(/^([ \t]*-)([^\s-])/gm, '$1 $2')
  // 最后一段未结束的地址可能还没有后缀，等下一段补齐后再决定是否显示普通链接。
  if (streaming) source = source.replace(/https?:\/\/[^\s|<>]*$/i, '')
    .replace(/[（(]?[ \t]*[*\x60"]{0,2}hasPhoto[^\n]{0,18}$/i, '')
  return md.render(source)
}
