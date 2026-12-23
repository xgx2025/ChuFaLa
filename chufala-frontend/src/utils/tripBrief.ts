import dayjs from 'dayjs'

const digits = '零一二三四五六七八九'
function number(text: string) {
  if (/^\d+$/.test(text)) return Number(text)
  let sum = 0
  let digit = 0
  let unit = 100000
  for (const char of text.replace(/两/g, '二')) {
    if (digits.includes(char)) {
      if (digit) return NaN
      digit = digits.indexOf(char)
    } else {
      const next = ({ 十: 10, 百: 100, 千: 1000, 万: 10000 } as Record<string, number>)[char]
      if (!next || next >= unit || (!digit && (sum || char !== '十'))) return NaN
      unit = next
      sum += (digit || 1) * unit
      digit = 0
    }
  }
  // “五千五”等口语容易误解，留给用户核对。
  if (digit && unit > 10 && sum && !text.includes('零')) return NaN
  return sum + digit
}

export function parseBrief(source: string) {
  const text = source.trim().replace(/\s+/g, ' ')
  const amount = '([0-9零一二三四五六七八九十百千万两]+)'
  const field = (pattern: string, max: number, min = 1) => {
    const found = [...text.matchAll(new RegExp(pattern, 'g'))]
    const value = found.length === 1 ? number(found[0]![1]!) : NaN
    return value >= min && value <= max ? value : undefined
  }
  const explicit = text.match(/(20\d\d)[年/-](\d{1,2})[月/-](\d{1,2})日?/)
  const date = explicit && [explicit[1], explicit[2]!.padStart(2, '0'), explicit[3]!.padStart(2, '0')].join('-')
  const startDate = date && dayjs(date).format('YYYY-MM-DD') === date ? date : undefined
  const destination = text.match(/(?:想去|去|到|目的地[是为：: ]*|^)([\u4e00-\u9fff]{2,8}?)(?=游玩|旅行|旅游|玩|[零一二三四五六七八九十两\d]+[天日]|[，,。 ]|$)/)?.[1]
  const people = field(amount + ' *[人位]', 30)
  const budget = /人均|每人/.test(text) ? undefined : field('预算[是为约：: ￥¥]*' + amount + '(?![0-9]|[.,，][0-9])', 99999999, 0)
  const days = field(amount + ' *(?:天|日游)', 14)
  const preferences = [
    ['自然风光', /自然|山水/], ['历史文化', /文化|历史|博物馆/],
    ['美食探索', /美食|小吃/], ['休闲度假', /度假|休闲/],
  ] as const
  const tags = preferences.filter(([, re]) => text.split(/[，。；,]/).some(part =>
    !/不要|避开|不爱|不喜欢|不想/.test(part) && re.test(part))).map(([tag]) => tag)
  return {
    destination: destination && !/去|想|预算|清明|周末|一家|我们|国庆|假期|出发|明天/.test(destination)
      ? destination : text.match(/(?:去|到)([\u4e00-\u9fff]{2,6}?)(?=玩|[零一二三四五六七八九十两\d]+天|[，,。 ])/)?.[1],
    startDate, days, people, budget, preferences: tags,
    pace: /轻松|悠闲|慢游/.test(text) ? '轻松' : /紧凑/.test(text) ? '紧凑' : undefined,
    note: /必去|避开|不去|不想|不早起|步行|拍照|早起|酒店|人均|每人/.test(text)
      ? '还有要求未自动填写。请核对偏好与硬条件，出发时间和拍照需求暂不能保证。' : ''
  }
}
